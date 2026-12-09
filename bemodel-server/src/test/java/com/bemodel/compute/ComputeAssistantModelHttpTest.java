package com.bemodel.compute;

import com.bemodel.auth.*;
import com.bemodel.llm.DeepSeekProperties;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP through the shared model gateway, using a loopback provider by default. */
@ActiveProfiles("compute") @DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named="COMPUTE_MYSQL_SMOKE",matches="true")
@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL",matches="jdbc:mysql:.*")
class ComputeAssistantModelHttpTest {
    static ComputeMysqlTestDatabase db;
    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired JwtService jwt; @Autowired TestRestTemplate http; @Autowired ObjectMapper json;
    @Autowired DeepSeekProperties props; @Autowired JdbcTemplate platform; @Autowired ComputeDatabase.Store store;
    @DynamicPropertySource static void database(DynamicPropertyRegistry p)throws Exception {
        db=ComputeMysqlTestDatabase.create();
        p.add("spring.datasource.url",db::platformUrl);p.add("spring.datasource.username",ComputeMysqlTestDatabase::username);p.add("spring.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("compute.datasource.jdbc-url",db::businessUrl);p.add("compute.datasource.username",ComputeMysqlTestDatabase::username);p.add("compute.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("spring.flyway.locations",()->"classpath:db/compute-platform");p.add("spring.config.import",()->"");p.add("COMPUTE_ADMIN_PASSWORD",()->"assistant-test-admin-password");
        p.add("jwt.secret",()->"assistant-test-jwt-secret-at-least-32-bytes");p.add("app.secret-key",()->"assistant-test-encryption-key");p.add("deepseek.api-key",()->"");
        p.add("compute.workflow.enabled",()->"false");p.add("compute.queue.recheck-enabled",()->"false");p.add("bemodel.inspect.cron",()->"-");p.add("bemodel.reconcile.cron",()->"-");p.add("bemodel.proposal.cron",()->"-");
    }
    @AfterAll static void cleanup()throws Exception {if(db!=null)db.close();}
    HttpHeaders headers(String role){var user=new PlatformUser();user.setUsername("assistant-"+role);user.setRole(role);var h=new HttpHeaders();h.setBearerAuth(jwt.issue(user));return h;}
    JsonNode ask(String question,String role){var response=http.exchange("/api/compute/assistant/ask",HttpMethod.POST,new HttpEntity<>(Map.of("question",question),headers(role)),JsonNode.class);assertEquals(200,response.getStatusCode().value());assertEquals(0,response.getBody().path("code").asInt(-1),response.getBody().toString());return response.getBody().path("data");}

    @Test void modelClassifiesOnlyWhitelistedReadIntentsAndAuditsTransportWithoutSecrets()throws Exception {
        var provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var requests=new AtomicInteger();var reply=new java.util.concurrent.atomic.AtomicReference<>("{\"intent\":\"GROUPS\",\"id\":null}");
        var status=new AtomicInteger(200);var delay=new AtomicInteger();
        provider.createContext("/chat/completions",exchange->{
            try {
                requests.incrementAndGet();var body=json.readTree(exchange.getRequestBody());
                assertEquals("assistant-fake-provider-key",exchange.getRequestHeaders().getFirst("Authorization").substring(7));
                assertEquals("intent-test-model",body.path("model").asText());assertEquals(256,body.path("max_tokens").asInt());
                assertEquals(2,body.path("messages").size());assertFalse(body.toString().contains("employee_id"));
                if(delay.get()>0)Thread.sleep(delay.get());
                byte[] data=(status.get()==200?json.writeValueAsString(Map.of("choices",List.of(Map.of("message",Map.of("content",reply.get()),"finish_reason","stop")))):reply.get()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status.get(),data.length);exchange.getResponseBody().write(data);
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{exchange.close();}
        });provider.start();
        props.setApiKey("assistant-fake-provider-key");props.setBaseUrl("http://127.0.0.1:"+provider.getAddress().getPort());props.setModel("intent-test-model");props.getCallTimeouts().put("COMPUTE_INTENT",2);props.getCallMaxTokens().put("COMPUTE_INTENT",256);
        try {
            var groups=ask("请给我看看现有分组概况","ADMIN");assertEquals("LLM",groups.path("llm").asText());assertEquals("GROUPS",groups.path("intent").asText());assertEquals(4,groups.path("facts").path("groups").size());assertFalse(groups.path("authorizesExecution").asBoolean(true));
            int before=requests.get();assertEquals("RULE",ask("GPU状态","ADMIN").path("llm").asText());assertEquals(before,requests.get());
            for(String text:List.of("申请99999999999999999999999","停止作业2","取消流程3")){assertEquals("UNKNOWN",ask(text,"ADMIN").path("intent").asText());assertEquals(before,requests.get());}
            for(String content:List.of("{\"intent\":\"REQUEST\",\"id\":1}","{\"intent\":\"REQUEST\",\"id\":18446744073709551617}","{\"intent\":\"SQL\",\"id\":null}","{\"intent\":\"GROUPS\",\"id\":null,\"answer\":\"已批准\"}","{\"intent\":\"CANCEL_REQUEST\",\"id\":1}","not json")){
                reply.set(content);var fallback=ask("请查第2号提交单","ADMIN");assertEquals("LLM_FALLBACK",fallback.path("llm").asText(),content);assertEquals("UNKNOWN",fallback.path("intent").asText());assertFalse(fallback.path("needsConfirmation").asBoolean());
            }
            reply.set("{\"intent\":\"REQUEST\",\"id\":1}");assertEquals("DENIED",ask("请查第1号提交单","VIEWER").path("intent").asText());
            long id=ComputeReleaseBridge.insert(store.jdbc(),"INSERT INTO compute_request(employee_id,project_id,task_type_id,client_request_key,request_fingerprint,requested_gpu_count,requested_resource_spec,launch_spec,status,submitted_at) VALUES(1,1,1,'m12-model-http',REPEAT('a',64),1,'{}','{}','SUBMITTED',UTC_TIMESTAMP(6))");
            reply.set("{\"intent\":\"REQUEST\",\"id\":"+id+"}");var request=ask("请查第"+id+"号提交单","ADMIN");assertEquals("REQUEST",request.path("intent").asText());assertEquals(id,request.path("params").path("id").asLong());assertEquals("SUBMITTED",request.path("facts").path("status").asText());
            var trace=ask("追溯申请"+id,"ADMIN");assertFalse(trace.path("facts").path("request").has("employee_id"));
            for(Object invalid:List.of("1",1.5,json.readTree("18446744073709551617"))){var response=http.exchange("/api/compute/assistant/actions",HttpMethod.POST,new HttpEntity<>(Map.of("intent","CANCEL_REQUEST","id",invalid,"confirm",true),headers("ADMIN")),JsonNode.class);assertNotEquals(0,response.getBody().path("code").asInt());}
            assertEquals("SUBMITTED",store.jdbc().queryForObject("SELECT status FROM compute_request WHERE id=?",String.class,id));
            status.set(503);reply.set("assistant-fake-provider-key raw-user-private-question");assertEquals("LLM_FALLBACK",ask("请给我看看现有分组概况","ADMIN").path("llm").asText());
            status.set(200);reply.set("{\"intent\":\"GROUPS\",\"id\":null}");assertEquals("LLM",ask("请给我看看现有分组概况","ADMIN").path("llm").asText());
            delay.set(3000);long start=System.nanoTime();assertEquals("LLM_FALLBACK",ask("请给我看看现有分组概况","ADMIN").path("llm").asText());assertTrue(java.time.Duration.ofNanos(System.nanoTime()-start).toSeconds()<5);
            var logs=platform.queryForList("SELECT call_type,model,provider,success,err_msg,prompt_digest FROM bm_llm_log WHERE call_type='COMPUTE_INTENT'");assertTrue(logs.size()>=10);
            assertTrue(logs.stream().anyMatch(l->Integer.valueOf(0).equals(l.get("success"))));assertTrue(logs.stream().anyMatch(l->Integer.valueOf(1).equals(l.get("success"))));assertFalse(logs.toString().contains("assistant-fake-provider-key"));assertFalse(logs.toString().contains("raw-user-private-question"));
        } finally {provider.stop(0);props.setApiKey("");}
        if("true".equals(System.getenv("COMPUTE_ASSISTANT_MODEL_DEMO"))) liveModelDemo();
    }

    private void liveModelDemo()throws Exception {
        var local=new Properties();try(var reader=Files.newBufferedReader(Path.of(System.getenv("COMPUTE_ASSISTANT_MODEL_CONFIG")),StandardCharsets.UTF_8)){local.load(reader);}
        String key=local.getProperty("DEEPSEEK_API_KEY","");assertFalse(key.isBlank(),"实机模型验收缺少本机配置");
        props.setApiKey(key);props.setBaseUrl(local.getProperty("DEEPSEEK_BASE_URL","https://api.deepseek.com"));props.setModel(local.getProperty("DEEPSEEK_MODEL","deepseek-flash"));props.getCallTimeouts().put("COMPUTE_INTENT",8);
        var ready=Path.of(System.getProperty("java.io.tmpdir"),"assistant-model-ready.json");var done=ready.resolveSibling("assistant-model-done.txt");
        Files.deleteIfExists(done);Files.writeString(ready,json.writeValueAsString(Map.of("api",http.getRootUri(),"model",props.getModel())));
        try {long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(20);while(!Files.exists(done)&&System.nanoTime()<deadline)Thread.sleep(500);assertTrue(Files.exists(done),"真实模型验收未完成");assertTrue(platform.queryForObject("SELECT COUNT(*) FROM bm_llm_log WHERE call_type='COMPUTE_INTENT' AND model=? AND success=1",Long.class,props.getModel())>0);}
        finally {Files.deleteIfExists(ready);props.setApiKey("");}
    }
}
