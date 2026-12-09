package com.bemodel.compute;

import com.bemodel.auth.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("compute") @DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named="COMPUTE_MYSQL_SMOKE",matches="true")
@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL",matches="jdbc:mysql:.*")
class ComputeRuntimeIdentityHttpTest {
    static ComputeMysqlTestDatabase db;
    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired JwtService jwt; @Autowired TestRestTemplate http; @Autowired ObjectMapper json; @Autowired ComputeDatabase.Store store;
    @DynamicPropertySource static void database(DynamicPropertyRegistry p)throws Exception {
        db=ComputeMysqlTestDatabase.create();
        p.add("spring.datasource.url",db::platformUrl);p.add("spring.datasource.username",ComputeMysqlTestDatabase::username);p.add("spring.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("compute.datasource.jdbc-url",db::businessUrl);p.add("compute.datasource.username",ComputeMysqlTestDatabase::username);p.add("compute.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("spring.flyway.locations",()->"classpath:db/compute-platform");p.add("spring.config.import",()->"");p.add("COMPUTE_ADMIN_PASSWORD",()->"identity-test-admin-password");
        p.add("jwt.secret",()->"identity-test-jwt-secret-at-least-32-bytes");p.add("app.secret-key",()->"identity-test-encryption-key");p.add("deepseek.api-key",()->"");
        p.add("compute.workflow.enabled",()->"false");p.add("compute.queue.recheck-enabled",()->"false");p.add("bemodel.inspect.cron",()->"-");p.add("bemodel.reconcile.cron",()->"-");p.add("bemodel.proposal.cron",()->"-");
    }
    @AfterAll static void cleanup()throws Exception{if(db!=null)db.close();}
    HttpHeaders headers(String role){var user=new PlatformUser();user.setUsername("identity-"+role);user.setRole(role);var h=new HttpHeaders();h.setBearerAuth(jwt.issue(user));return h;}
    JsonNode call(String path,Object body,HttpHeaders h){var response=http.exchange(path,body==null?HttpMethod.GET:HttpMethod.POST,new HttpEntity<>(body,h),JsonNode.class);assertEquals(200,response.getStatusCode().value());assertEquals(0,response.getBody().path("code").asInt(-1),response.getBody().toString());return response.getBody().path("data");}

    @Test void authenticatedHttpAssociatesKnownSubjectsAndEnforcesAllRoles()throws Exception{
        var fixture=new ComputeRuntimeIdentityDatabaseTest();var payload=fixture.report("http",1,"RUNNING");var admin=headers("ADMIN");
        var report=call("/api/compute/runtime-identities/reports",payload,admin);
        long instance=report.path("instances").get(0).path("instance_id").asLong(),observation=report.path("instances").get(0).path("observation_id").asLong();
        var binding=Map.of("observationId",observation,"deploymentRevisionId",2,"reason","Isolated HTTP ownership verification");
        var bound=call("/api/compute/runtime-identities/"+instance+"/bindings",binding,admin);
        assertFalse(bound.path("authorizesExecution").asBoolean(true));assertEquals(1,bound.path("bindings").size());
        assertEquals(1,bound.path("bindings").get(0).path("project_id").asInt());
        for(String role:List.of("ADMIN","EDITOR","REVIEWER","VIEWER")){
            var h=headers(role);int read=List.of("ADMIN","EDITOR").contains(role)?200:403;
            for(String path:List.of("/api/compute/runtime-identities","/api/compute/runtime-identities/"+instance))assertEquals(read,http.exchange(path,HttpMethod.GET,new HttpEntity<>(h),JsonNode.class).getStatusCode().value());
            if(!"ADMIN".equals(role))for(String path:List.of("/api/compute/runtime-identities/reports","/api/compute/runtime-identities/"+instance+"/bindings","/api/compute/runtime-identities/bindings/1/close"))assertEquals(403,http.exchange(path,HttpMethod.POST,new HttpEntity<>(Map.of(),h),JsonNode.class).getStatusCode().value());
        }
        assertEquals(401,http.getForEntity("/api/compute/runtime-identities",JsonNode.class).getStatusCode().value());
        var page=call("/api/compute/runtime-identities?namePrefix=old-",null,admin);assertEquals(1,page.path("total").asInt());
        assertEquals(0,call("/api/compute/runtime-identities?namePrefix=%25",null,admin).path("total").asInt());
        if("true".equals(System.getenv("COMPUTE_IDENTITY_BROWSER_DEMO"))){
            var ready=Path.of(System.getProperty("java.io.tmpdir"),"identity-browser-ready.json");var done=ready.resolveSibling("identity-browser-done.txt");
            var info=new LinkedHashMap<String,Object>();info.put("api",http.getRootUri());
            String physical=System.getenv("COMPUTE_IDENTITY_REAL_REPORT");
            if(physical!=null&&!physical.isBlank())info.put("realRevisionId",seedPhysicalAcceptanceNode(json.readTree(Files.readString(Path.of(physical)))));
            Files.deleteIfExists(done);Files.writeString(ready,json.writeValueAsString(info));
            try{long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(20);while(!Files.exists(done)&&System.nanoTime()<deadline)Thread.sleep(500);assertTrue(Files.exists(done),"容器归属页面验收未完成");}
            finally{Files.deleteIfExists(ready);}
        }
    }
    private long seedPhysicalAcceptanceNode(JsonNode report){
        var j=store.jdbc();long node=ComputeReleaseBridge.insert(j,"INSERT INTO compute_node(node_key,hostname,memory_capacity_bytes,temporary_capacity_bytes,persistent_capacity_bytes) VALUES('m08-physical-isolated','m08-isolated-inventory',0,0,0)");
        long group=ComputeReleaseBridge.insert(j,"INSERT INTO gpu_group(node_id,group_code) VALUES(?,'IDENTITY_ONLY')",node);
        for(var gpu:report.path("gpus"))j.update("INSERT INTO gpu_device(node_id,group_id,gpu_uuid,gpu_index,model,vram_bytes) VALUES(?,?,?,?,'OBSERVED_A800',0)",node,group,gpu.path("uuid").asText(),gpu.path("index").asInt());
        long deployment=ComputeReleaseBridge.insert(j,"INSERT INTO deployment(group_id,project_id,owner_employee_id,name,preemptible) VALUES(?,1,1,'M08 isolated identity acceptance',FALSE)",group);
        String image=System.getenv("COMPUTE_IDENTITY_REAL_IMAGE");
        if(image==null||image.isBlank())throw new IllegalStateException("实机验收必须提供实际使用的镜像引用");
        return ComputeReleaseBridge.insert(j,"INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes) VALUES(?,1,?,'[\"/bin/sh\",\"-c\",\"sleep 600\"]','[]','{}',67108864)",deployment,image);
    }
}
