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
    @Autowired ComputeReleaseBridge bridge;
    @Autowired DeepSeekProperties props; @Autowired JdbcTemplate platform; @Autowired ComputeDatabase.Store store;
    @DynamicPropertySource static void database(DynamicPropertyRegistry p)throws Exception {
        db=ComputeMysqlTestDatabase.create();
        p.add("spring.datasource.url",db::platformUrl);p.add("spring.datasource.username",ComputeMysqlTestDatabase::username);p.add("spring.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("compute.datasource.jdbc-url",db::businessUrl);p.add("compute.datasource.username",ComputeMysqlTestDatabase::username);p.add("compute.datasource.password",ComputeMysqlTestDatabase::password);
        p.add("spring.flyway.locations",()->"classpath:db/compute-platform");p.add("spring.config.import",()->"");p.add("COMPUTE_ADMIN_PASSWORD",()->"assistant-test-admin-password");
        p.add("jwt.secret",()->"assistant-test-jwt-secret-at-least-32-bytes");p.add("app.secret-key",()->"assistant-test-encryption-key");p.add("deepseek.api-key",()->"");
        p.add("compute.runtime.mode",()->"SIMULATION");p.add("compute.simulator.enabled",()->"true");
        p.add("compute.workflow.enabled",()->"false");p.add("compute.queue.recheck-enabled",()->"false");p.add("bemodel.inspect.cron",()->"-");p.add("bemodel.reconcile.cron",()->"-");p.add("bemodel.proposal.cron",()->"-");
    }
    @AfterAll static void cleanup()throws Exception {if(db!=null)db.close();}
    HttpHeaders headers(String role){var user=new PlatformUser();user.setUsername("assistant-"+role);user.setRole(role);var h=new HttpHeaders();h.setBearerAuth(jwt.issue(user));return h;}
    JsonNode ask(String question,String role){var response=http.exchange("/api/compute/assistant/ask",HttpMethod.POST,new HttpEntity<>(Map.of("question",question),headers(role)),JsonNode.class);assertEquals(200,response.getStatusCode().value());assertEquals(0,response.getBody().path("code").asInt(-1),response.getBody().toString());return response.getBody().path("data");}


    @Test void previewsWithoutWritingAndSubmitsOnlyTheConfirmedDraftOnce() throws Exception {
        props.setApiKey("");
        platform.update("""
                UPDATE bm_compute_data_asset SET authoritative_source='A800_SIMULATOR_V1',source_kind='SIMULATED',
                    max_age_seconds=120,version=version+1 WHERE asset_code IN ('GPU_OBSERVATION','NODE_WATERMARK')
                """);
        var config = bridge.prepare(ComputeReleaseBridgeTest.rules());
        new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(platform.getDataSource()))
                .executeWithoutResult(tx -> {
                    bridge.lockPublication();
                    try {
                        String payload = json.writeValueAsString(Map.of("compute", config));
                        long id = ComputeReleaseBridge.insert(platform,
                                "INSERT INTO bm_release(version_tag,snapshot_json) VALUES('assistant-n20-test',?)", payload);
                        var release = new com.bemodel.modeling.entity.Release();
                        release.setId(id);
                        release.setVersionTag("assistant-n20-test");
                        release.setSnapshotJson(payload);
                        bridge.stage(release);
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                });
        post("/api/compute/simulator/nodes/a800-demo/initialize", Map.of(), "ADMIN");
        post("/api/compute/simulator/nodes/a800-demo/observations", Map.of("validForSeconds", 120), "ADMIN");
        Map<String, Long> before = counts();
        String assistant = "/api/compute/assistant";

        var incomplete = ask("我要两张卡跑训练", "ADMIN");
        assertEquals("REQUEST_DRAFT", incomplete.path("intent").asText());
        assertEquals("2", incomplete.path("draft").path("requestedGpuCount").asText());
        assertEquals("1", incomplete.path("draft").path("taskTypeId").asText());
        assertFalse(incomplete.path("needsConfirmation").asBoolean());
        assertEquals("2", ask("我想用2卡", "ADMIN").path("draft").path("requestedGpuCount").asText());
        assertEquals("GROUPS", ask("训练需要几张卡", "ADMIN").path("intent").asText());
        assertEquals(Set.of("employeeId", "projectId", "memoryBytes", "vramBytesPerGpu", "imageRef"),
                new HashSet<>(json.convertValue(incomplete.path("missingFields"), List.class)));
        assertEquals("DENIED", ask("我要两张卡跑训练", "VIEWER").path("intent").asText());
        assertEquals("DISABLED", ask("我需要训练资源，稍后提供卡数", "ADMIN").path("llm").asText());

        var suggested = post(assistant + "/ask", Map.of(
                "question", "员工编号 1，项目 1，32 GiB 内存，单卡显存 16 GiB，镜像 demo/train:v1",
                "draft", incomplete.path("draft")), "ADMIN");
        assertTrue(suggested.path("needsConfirmation").asBoolean(), suggested.toString());
        assertEquals("34359738368", suggested.path("draft").path("memoryBytes").asText());
        assertEquals("17179869184", suggested.path("draft").path("vramBytesPerGpu").asText());
        var draft = (com.fasterxml.jackson.databind.node.ObjectNode) suggested.path("draft").deepCopy();
        draft.put("gpuInterconnect", "NONE");
        var planned = post(assistant + "/plan", Map.of("draft", draft), "ADMIN");
        assertTrue(planned.path("needsConfirmation").asBoolean(), planned.toString());
        assertEquals("B", planned.path("estimate").path("targetGroupCode").asText());
        assertEquals("PREEMPTION_CHECK_REQUIRED", planned.path("estimate").path("selectionStatus").asText());
        assertTrue(planned.path("estimate").path("reasons").toString().contains("GROUP_HELD"), planned.toString());
        assertFalse(planned.path("estimate").path("asOf").asText().isBlank());
        assertFalse(planned.path("references").path("taskTypeName").asText().isBlank());
        assertFalse(planned.path("authorizesExecution").asBoolean(true));
        assertEquals(403, exchange(assistant + "/plan", Map.of("draft", draft), "VIEWER").getStatusCode().value());
        for (String malformed : List.of("1e2", "1,234")) {
            var response = exchange(assistant + "/ask", Map.of("question", "项目 " + malformed, "draft", draft), "ADMIN");
            assertEquals(500, response.getBody().path("code").asInt(), response.getBody().toString());
        }
        for (var invalid : Map.of("employeeId", "899999", "projectId", "899999", "requestedGpuCount", "32768",
                "memoryBytes", "-1", "vramBytesPerGpu", "9223372036854775808", "imageRef", "invalid image").entrySet()) {
            var invalidDraft = draft.deepCopy().put(invalid.getKey(), invalid.getValue());
            assertEquals(500, exchange(assistant + "/plan", Map.of("draft", invalidDraft), "ADMIN").getBody().path("code").asInt(), invalid.getKey());
        }
        var action = (com.fasterxml.jackson.databind.node.ObjectNode) planned.path("action").deepCopy();
        assertEquals("SUBMIT_REQUEST", action.path("intent").asText());
        assertEquals(500, exchange(assistant + "/actions", action, "ADMIN").getBody().path("code").asInt());
        action.put("confirm", true);
        var anonymous = java.net.http.HttpRequest.newBuilder(java.net.URI.create(http.getRootUri() + assistant + "/actions"))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(action.toString())).build();
        assertEquals(401, java.net.http.HttpClient.newHttpClient().send(anonymous,
                java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(403, exchange(assistant + "/actions", action, "REVIEWER").getStatusCode().value());
        assertEquals(500, exchange(assistant + "/actions", action, "EDITOR").getBody().path("code").asInt());
        assertEquals(500, exchange(assistant + "/actions", action.deepCopy().put("confirmationToken", "ENC:forged"), "ADMIN").getBody().path("code").asInt());
        var tampered = action.deepCopy();
        tampered.set("draft", draft.deepCopy().put("requestedGpuCount", 4));
        assertEquals(500, exchange(assistant + "/actions", tampered, "ADMIN").getBody().path("code").asInt());
        assertEquals(before, counts(), "Preview and rejected actions must leave compute tables unchanged");

        long id;
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> post(assistant + "/actions", action, "ADMIN"));
            var second = workers.submit(() -> post(assistant + "/actions", action, "ADMIN"));
            var created = first.get();
            id = created.path("id").asLong();
            assertTrue(id > 0);
            assertEquals("SUBMITTED", created.path("state").path("status").asText());
            assertEquals(id, second.get().path("id").asLong());
            assertEquals(id, post(assistant + "/actions", action, "ADMIN").path("id").asLong());
        }
        var saved = ask("申请 " + id + " 的状态", "ADMIN");
        assertEquals("SUBMITTED", saved.path("facts").path("status").asText());
        assertEquals(2, saved.path("facts").path("requestedGpuCount").asInt());
        assertTrue(saved.path("facts").path("jobs").isEmpty());
        before.compute("compute_request", (key, value) -> value + 1);
        assertEquals(before, counts(), "Confirmation writes just one request");
        var cancelled = post(assistant + "/actions", Map.of("intent", "CANCEL_REQUEST", "id", id, "confirm", true), "ADMIN");
        assertEquals("CANCELLED", cancelled.path("state").path("request").path("status").asText());
        assertEquals("CANCELLED", post(assistant + "/actions", action, "ADMIN").path("state").path("status").asText());

        String browser = System.getenv("COMPUTE_N20_BROWSER_DIR");
        if (browser != null) {
            post("/api/compute/simulator/nodes/a800-demo/observations", Map.of("validForSeconds", 120), "ADMIN");
            var ready = Path.of(browser, "browser-ready.json");
            var done = ready.resolveSibling("browser-done");
            Files.writeString(ready, json.writeValueAsString(Map.of("backend", http.getRootUri())));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(8);
            while (!Files.exists(done) && System.nanoTime() < deadline) Thread.sleep(500);
            assertTrue(Files.exists(done), "浏览器验收未完成");
            before.compute("compute_request", (key, value) -> value + 1);
            assertEquals(before, counts());
        }
    }

    private Map<String, Long> counts() {
        var counts = new LinkedHashMap<String, Long>();
        for (String table : List.of("compute_request", "compute_queue", "gpu_allocation", "hold_period",
                "compute_job", "evidence_snapshot", "capacity_projection_run", "resource_event")) {
            counts.put(table, store.jdbc().queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        }
        return counts;
    }

    private ResponseEntity<JsonNode> exchange(String path, Object body, String role) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers(role)), JsonNode.class);
    }

    private JsonNode post(String path, Object body, String role) {
        var response = exchange(path, body, role);
        assertEquals(200, response.getStatusCode().value());
        assertEquals(0, response.getBody().path("code").asInt(-1), response.getBody().toString());
        return response.getBody().path("data");
    }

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
            var unavailable = ask("我需要训练资源，GPU 数量是两", "ADMIN");
            assertEquals("LLM_FALLBACK", unavailable.path("llm").asText());
            assertEquals("REQUEST_DRAFT", unavailable.path("intent").asText());
            assertTrue(unavailable.path("missingFields").toString().contains("employeeId"));
            assertFalse(unavailable.path("needsConfirmation").asBoolean());
            status.set(200);
            reply.set("{\"requestedGpuCount\":\"两\",\"employeeId\":\"1\"}");
            var injected = ask("我需要训练资源，GPU 数量是两", "ADMIN");
            assertEquals("LLM_FALLBACK", injected.path("llm").asText());
            assertFalse(injected.path("draft").has("employeeId"));
            reply.set("{\"requestedGpuCount\":\"两\"}");
            var extracted = ask("我需要训练资源，GPU 数量是两", "ADMIN");
            assertEquals("LLM", extracted.path("llm").asText());
            assertEquals("2", extracted.path("draft").path("requestedGpuCount").asText());
            assertFalse(extracted.path("needsConfirmation").asBoolean());
            reply.set("{\"intent\":\"GROUPS\",\"id\":null}");assertEquals("LLM",ask("请给我看看现有分组概况","ADMIN").path("llm").asText());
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
