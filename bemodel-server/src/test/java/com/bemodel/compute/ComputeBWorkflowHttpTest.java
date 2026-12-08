package com.bemodel.compute;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
@ActiveProfiles("compute") @DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named="COMPUTE_MYSQL_SMOKE",matches="true")
@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL",matches="jdbc:mysql:.*")
class ComputeBWorkflowHttpTest {
    static ComputeMysqlTestDatabase db;
    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired com.bemodel.auth.JwtService jwt; @Autowired TestRestTemplate http;@Autowired ComputeReleaseBridge bridge;@Autowired ComputeDatabase.Store store;@Autowired ObjectMapper json;
    @Autowired @Qualifier("platformJdbcTemplate") JdbcTemplate platform;
    @DynamicPropertySource static void database(DynamicPropertyRegistry p)throws Exception{
        db=ComputeMysqlTestDatabase.create();p.add("spring.datasource.url",db::platformUrl);p.add("spring.datasource.username",ComputeMysqlTestDatabase::username);p.add("spring.datasource.password",ComputeMysqlTestDatabase::password);p.add("compute.datasource.jdbc-url",db::businessUrl);p.add("compute.datasource.username",ComputeMysqlTestDatabase::username);p.add("compute.datasource.password",ComputeMysqlTestDatabase::password);p.add("spring.flyway.locations",()->"classpath:db/compute-platform");p.add("spring.config.import",()->"");p.add("COMPUTE_ADMIN_PASSWORD",()->"workflow-test-admin-password");p.add("jwt.secret",()->"workflow-test-jwt-secret-at-least-32-bytes");p.add("app.secret-key",()->"workflow-test-encryption-key");p.add("compute.simulator.enabled",()->"true");p.add("compute.workflow.enabled",()->"false");p.add("compute.workflow.simulated-evidence-ttl-seconds",()->"120");p.add("compute.runtime.mode",()->"SIMULATION");p.add("compute.queue.recheck-enabled",()->"false");p.add("bemodel.inspect.cron",()->"-");p.add("bemodel.reconcile.cron",()->"-");p.add("bemodel.proposal.cron",()->"-");
    }
    @AfterAll static void cleanup()throws Exception{if(db!=null)db.close();}
    JsonNode call(String path,Object body,HttpHeaders h){var response=body==null?http.exchange(path,HttpMethod.GET,new HttpEntity<>(h),JsonNode.class):http.exchange(path,HttpMethod.POST,new HttpEntity<>(body,h),JsonNode.class);assertEquals(200,response.getStatusCode().value());var result=response.getBody();assertEquals(0,result.path("code").asInt(-1),result.toString());return result.path("data");}
    @Test void runsBPreemptionHandoffAndRecoveryThroughAuthenticatedHttp()throws Exception{
        platform.update("UPDATE bm_compute_data_asset SET authoritative_source='A800_SIMULATOR_V1',source_kind='SIMULATED',max_age_seconds=120,version=version+1 WHERE asset_code IN ('GPU_OBSERVATION','NODE_WATERMARK')");
        var rules=ComputeReleaseBridgeTest.rules();for(var rule:rules)if("R-11".equals(rule.getRuleCode())){var expr=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(rule.getExprJson());((com.fasterxml.jackson.databind.node.ObjectNode)expr.path("parameters")).put("maxAgeSeconds",120);rule.setExprJson(expr.toString());}
        var config=bridge.prepare(rules);new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(platform.getDataSource())).executeWithoutResult(tx->{bridge.lockPublication();try{String payload=json.writeValueAsString(Map.of("compute",config));long id=ComputeReleaseBridge.insert(platform,"INSERT INTO bm_release(version_tag,snapshot_json) VALUES('workflow-test',?)",payload);var r=new com.bemodel.modeling.entity.Release();r.setId(id);r.setVersionTag("workflow-test");r.setSnapshotJson(payload);bridge.stage(r);}catch(Exception e){throw new RuntimeException(e);}});
        var login=http.postForObject("/api/auth/login",Map.of("username","admin","password","workflow-test-admin-password"),JsonNode.class);var h=new HttpHeaders();h.setBearerAuth(login.path("data").path("token").asText());store.jdbc().update("UPDATE gpu_group SET pending_allocation_id=NULL WHERE id=2");store.jdbc().update("UPDATE gpu_allocation SET status='CANCELLED',closed_at=UTC_TIMESTAMP(6),close_reason='ISOLATED_BROWSER_FIXTURE' WHERE id=1");
        for(String role:List.of("VIEWER","EDITOR","REVIEWER"))platform.update("INSERT INTO bm_user(username,password_hash,display_name,role) SELECT ?,password_hash,?,? FROM bm_user WHERE username='admin'",role.toLowerCase(),"隔离验收-"+role,role);
        call("/api/compute/deployments/2/recovery-specs",Map.of("revisionId",2,"vramBytesPerGpu",1073741824,"gpuInterconnect","NONE","harnessTeamId",1,"declaration","Explicit isolated fixture: DEMO handles harness"),h);
        call("/api/compute/simulator/nodes/a800-demo/initialize",Map.of(),h);call("/api/compute/simulator/nodes/a800-demo/observations",Map.of("validForSeconds",120),h);
        var body=Map.of("employeeId",1,"projectId",1,"taskTypeId",1,"clientRequestKey",UUID.randomUUID().toString(),"requestedGpuCount",2,"requestedResourceSpec",Map.of("memoryBytes",1024,"vramBytesPerGpu",1073741824,"gpuInterconnect","NONE"),"launchSpec",Map.of("imageRef","demo/train"));long request=call("/api/compute/requests",body,h).path("id").asLong();var selection=Map.of("nodeKey","a800-demo","requestId",request);call("/api/compute/queue",selection,h);var reserved=call("/api/compute/reservations",selection,h);long id=call("/api/compute/workflows",Map.of("reservationReceiptId",reserved.path("receipt").path("id").asLong()),h).path("id").asLong();
        JsonNode state=call("/api/compute/workflows/"+id,null,h);assertEquals(2,state.path("original_deployment_id").asLong());assertFalse(state.has("notification_recipients"));
        for(int i=0;i<16&&!"RUNNING".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+id+"/advance",Map.of(),h);
        assertEquals("RUNNING",state.path("step").asText(),state.toString());
        var nextBody=new HashMap<>(body);
        nextBody.put("clientRequestKey",UUID.randomUUID().toString());
        long nextRequest=call("/api/compute/requests",nextBody,h).path("id").asLong();
        call("/api/compute/queue",Map.of("nodeKey","a800-demo","requestId",nextRequest),h);
        call("/api/compute/workflows/"+id+"/stop",Map.of(),h);
        for(int i=0;i<16&&!"DONE".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+id+"/advance",Map.of(),h);
        assertEquals("DONE",state.path("step").asText(),state.toString());
        assertEquals("TRANSFERRED",state.path("recovery_state").asText());
        assertEquals("HANDOFF",state.path("closure").path("outcome").asText());
        assertEquals(nextRequest,state.path("closure").path("next_request_id").asLong());
        long nextId=state.path("closure").path("next_workflow_id").asLong();
        state=call("/api/compute/workflows/"+nextId,null,h);
        assertEquals(id,state.path("continuation_of_workflow_id").asLong());
        assertEquals("CONTINUE_HANDOVER",state.path("step").asText());
        for(int i=0;i<4&&!"RUNNING".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+nextId+"/advance",Map.of(),h);
        assertEquals("RUNNING",state.path("step").asText(),state.toString());
        call("/api/compute/workflows/"+nextId+"/stop",Map.of(),h);
        for(int i=0;i<16&&!"DONE".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+nextId+"/advance",Map.of(),h);
        assertEquals("DONE",state.path("step").asText(),state.toString());
        assertEquals("RESTORED",state.path("recovery_state").asText());
        assertEquals("RESTORE",state.path("closure").path("outcome").asText());
        var viewer=new com.bemodel.auth.PlatformUser();viewer.setUsername("viewer");viewer.setRole("VIEWER");var vh=new HttpHeaders();vh.setBearerAuth(jwt.issue(viewer));assertEquals(403,http.exchange("/api/compute/deployments",HttpMethod.GET,new HttpEntity<>(vh),JsonNode.class).getStatusCode().value());assertEquals(403,http.exchange("/api/compute/deployments/2/recovery-specs",HttpMethod.POST,new HttpEntity<>(Map.of(),vh),JsonNode.class).getStatusCode().value());
        var viewerFlow=call("/api/compute/workflows/"+id,null,vh);
        assertFalse(viewerFlow.has("notification_recipients"));
        assertEquals(nextId,viewerFlow.path("closure").path("next_workflow_id").asLong());
        assertFalse(viewerFlow.path("closure").has("plan"));
        assertEquals(403,http.exchange("/api/compute/workflows/"+nextId+"/advance",HttpMethod.POST,new HttpEntity<>(Map.of(),vh),JsonNode.class).getStatusCode().value());
        assertEquals(401,http.getForEntity("/api/compute/workflows",JsonNode.class).getStatusCode().value());
        if("true".equals(System.getenv("COMPUTE_BROWSER_DEMO"))){
            var ready=java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),"b-workflow-browser-ready.txt");var done=ready.resolveSibling("b-workflow-browser-done.txt");java.nio.file.Files.deleteIfExists(done);java.nio.file.Files.writeString(ready,http.getRootUri());long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(12);while(!java.nio.file.Files.exists(done)&&System.nanoTime()<deadline)Thread.sleep(500);assertTrue(java.nio.file.Files.exists(done),"浏览器验收未完成");java.nio.file.Files.deleteIfExists(ready);
        }
    }
}
