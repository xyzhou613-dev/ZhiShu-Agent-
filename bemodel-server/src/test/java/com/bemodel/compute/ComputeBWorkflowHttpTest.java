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
    @Test void runsBPreemptionAndRecoveryThroughAuthenticatedHttp()throws Exception{
        platform.update("UPDATE bm_compute_data_asset SET authoritative_source='A800_SIMULATOR_V1',source_kind='SIMULATED',max_age_seconds=120,version=version+1 WHERE asset_code IN ('GPU_OBSERVATION','NODE_WATERMARK')");
        var rules=ComputeReleaseBridgeTest.rules();for(var rule:rules)if("R-11".equals(rule.getRuleCode())){var expr=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(rule.getExprJson());((com.fasterxml.jackson.databind.node.ObjectNode)expr.path("parameters")).put("maxAgeSeconds",120);rule.setExprJson(expr.toString());}
        var config=bridge.prepare(rules);new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(platform.getDataSource())).executeWithoutResult(tx->{bridge.lockPublication();try{String payload=json.writeValueAsString(Map.of("compute",config));long id=ComputeReleaseBridge.insert(platform,"INSERT INTO bm_release(version_tag,snapshot_json) VALUES('workflow-test',?)",payload);var r=new com.bemodel.modeling.entity.Release();r.setId(id);r.setVersionTag("workflow-test");r.setSnapshotJson(payload);bridge.stage(r);}catch(Exception e){throw new RuntimeException(e);}});
        var login=http.postForObject("/api/auth/login",Map.of("username","admin","password","workflow-test-admin-password"),JsonNode.class);var h=new HttpHeaders();h.setBearerAuth(login.path("data").path("token").asText());
        for(String role:List.of("VIEWER","EDITOR","REVIEWER"))platform.update("INSERT INTO bm_user(username,password_hash,display_name,role) SELECT ?,password_hash,?,? FROM bm_user WHERE username='admin'",role.toLowerCase(),"隔离验收-"+role,role);
        call("/api/compute/deployments/2/recovery-specs",Map.of("revisionId",2,"vramBytesPerGpu",1073741824,"gpuInterconnect","NONE","harnessTeamId",1,"declaration","Explicit isolated fixture: DEMO handles harness"),h);
        call("/api/compute/simulator/nodes/a800-demo/initialize",Map.of(),h);call("/api/compute/simulator/nodes/a800-demo/observations",Map.of("validForSeconds",120),h);
        var body=Map.of("employeeId",1,"projectId",1,"taskTypeId",1,"clientRequestKey",UUID.randomUUID().toString(),"requestedGpuCount",2,"requestedResourceSpec",Map.of("memoryBytes",1024,"vramBytesPerGpu",1073741824,"gpuInterconnect","NONE"),"launchSpec",Map.of("imageRef","demo/train"));long request=call("/api/compute/requests",body,h).path("id").asLong();var selection=Map.of("nodeKey","a800-demo","requestId",request);call("/api/compute/queue",selection,h);var reserved=call("/api/compute/reservations",selection,h);long id=call("/api/compute/workflows",Map.of("reservationReceiptId",reserved.path("receipt").path("id").asLong()),h).path("id").asLong();
        JsonNode state=call("/api/compute/workflows/"+id,null,h);assertEquals(2,state.path("original_deployment_id").asLong());assertFalse(state.has("notification_recipients"));
        for(int i=0;i<16&&!"RUNNING".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+id+"/advance",Map.of(),h);
        assertEquals("RUNNING",state.path("step").asText(),state.toString());call("/api/compute/workflows/"+id+"/stop",Map.of(),h);
        for(int i=0;i<16&&!"DONE".equals(state.path("step").asText());i++)state=call("/api/compute/workflows/"+id+"/advance",Map.of(),h);
        assertEquals("DONE",state.path("step").asText(),state.toString());assertEquals("RESTORED",state.path("recovery_state").asText());
        var trace=call("/api/compute/trace/requests/"+request,null,h);
        assertEquals(request,trace.path("request").path("id").asLong());
        assertFalse(trace.path("checks").isEmpty());assertFalse(trace.path("evidenceLinks").isEmpty());
        assertTrue(trace.path("workflows").toString().contains("RESTORED"));
        for(String forbidden:List.of("demo/train","notification_recipients","lease_token","input_json","receipt"))assertFalse(trace.toString().contains(forbidden),forbidden);
        call("/api/compute/governance/scan",selection,h);call("/api/compute/governance/issues",null,h);
        call("/api/compute/alerts/refresh",Map.of(),h);call("/api/compute/alerts",null,h);
        for(String role:List.of("VIEWER","REVIEWER","EDITOR")){
            var user=new com.bemodel.auth.PlatformUser();user.setUsername(role.toLowerCase());user.setRole(role);var headers=new HttpHeaders();headers.setBearerAuth(jwt.issue(user));
            int expected="EDITOR".equals(role)?200:403;
            for(String path:List.of("/api/compute/trace/requests/"+request,"/api/compute/governance/issues","/api/compute/alerts","/api/compute/alerts/unread-count"))
                assertEquals(expected,http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),JsonNode.class).getStatusCode().value(),role+path);
            assertEquals(expected,http.exchange("/api/compute/governance/scan",HttpMethod.POST,new HttpEntity<>(selection,headers),JsonNode.class).getStatusCode().value());
            assertEquals(expected,http.exchange("/api/compute/alerts/refresh",HttpMethod.POST,new HttpEntity<>(Map.of(),headers),JsonNode.class).getStatusCode().value());
            if(!"EDITOR".equals(role)){
                assertEquals(403,http.exchange("/api/compute/governance/issues/1/verify",HttpMethod.POST,new HttpEntity<>(Map.of(),headers),JsonNode.class).getStatusCode().value());
                assertEquals(403,http.exchange("/api/compute/alerts/1/read",HttpMethod.POST,new HttpEntity<>(Map.of(),headers),JsonNode.class).getStatusCode().value());
            }
        }
        var asked=call("/api/compute/assistant/ask",Map.of("question","卡组状态"),h);
        assertEquals("GROUPS",asked.path("intent").asText(),asked.toString());assertFalse(asked.path("authorizesExecution").asBoolean(true));
        assertTrue(asked.path("answer").asText().contains("FLEX"),asked.toString());
        var flowAsk=call("/api/compute/assistant/ask",Map.of("question","流程 "+id+" 的进度"),h);
        assertEquals("WORKFLOW",flowAsk.path("intent").asText());assertEquals(id,flowAsk.path("params").path("id").asLong());
        var traceAsk=call("/api/compute/assistant/ask",Map.of("question","追溯申请 "+request),h);
        assertEquals("TRACE",traceAsk.path("intent").asText());assertTrue(traceAsk.path("answer").asText().contains("封存快照"));
        var unknownAsk=call("/api/compute/assistant/ask",Map.of("question","帮我写一首诗"),h);
        assertEquals("UNKNOWN",unknownAsk.path("intent").asText());assertFalse(unknownAsk.path("answer").asText().isBlank());
        var stopAsk=call("/api/compute/assistant/ask",Map.of("question","停止流程 "+id),h);
        assertEquals("STOP_WORKFLOW",stopAsk.path("intent").asText());assertTrue(stopAsk.path("needsConfirmation").asBoolean());
        var noConfirm=http.exchange("/api/compute/assistant/actions",HttpMethod.POST,new HttpEntity<>(Map.of("intent","STOP_WORKFLOW","id",id),h),JsonNode.class);
        assertEquals(200,noConfirm.getStatusCode().value());assertEquals(500,noConfirm.getBody().path("code").asInt());
        var executed=call("/api/compute/assistant/actions",Map.of("intent","STOP_WORKFLOW","id",id,"confirm",true),h);
        assertTrue(executed.path("executed").asBoolean());assertFalse(executed.path("authorizesExecution").asBoolean(true));
        for(String path:List.of("/api/compute/trace/requests/"+request,"/api/compute/governance/issues","/api/compute/alerts"))assertEquals(401,http.getForEntity(path,JsonNode.class).getStatusCode().value());
        assertEquals(401,http.getForEntity("/api/compute/assistant/ask",JsonNode.class).getStatusCode().value());
        var viewer=new com.bemodel.auth.PlatformUser();viewer.setUsername("viewer");viewer.setRole("VIEWER");var vh=new HttpHeaders();vh.setBearerAuth(jwt.issue(viewer));assertEquals(403,http.exchange("/api/compute/deployments",HttpMethod.GET,new HttpEntity<>(vh),JsonNode.class).getStatusCode().value());assertEquals(403,http.exchange("/api/compute/deployments/2/recovery-specs",HttpMethod.POST,new HttpEntity<>(Map.of(),vh),JsonNode.class).getStatusCode().value());assertFalse(call("/api/compute/workflows/"+id,null,vh).has("notification_recipients"));
        var viewerAsk=call("/api/compute/assistant/ask",Map.of("question","申请 "+request),vh);
        assertEquals("DENIED",viewerAsk.path("intent").asText(),viewerAsk.toString());
        assertEquals(403,http.exchange("/api/compute/assistant/actions",HttpMethod.POST,new HttpEntity<>(Map.of("intent","STOP_WORKFLOW","id",id,"confirm",true),vh),JsonNode.class).getStatusCode().value());
        assertEquals(401,http.getForEntity("/api/compute/workflows",JsonNode.class).getStatusCode().value());
        verifyManualRecovery(id, h);
        if("true".equals(System.getenv("COMPUTE_BROWSER_DEMO"))){
            var ready=java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),"b-workflow-browser-ready.txt");var done=ready.resolveSibling("b-workflow-browser-done.txt");java.nio.file.Files.deleteIfExists(done);java.nio.file.Files.writeString(ready,http.getRootUri());long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(12);while(!java.nio.file.Files.exists(done)&&System.nanoTime()<deadline)Thread.sleep(500);assertTrue(java.nio.file.Files.exists(done),"浏览器验收未完成");java.nio.file.Files.deleteIfExists(ready);
        }
    }

    private void verifyManualRecovery(long normalId, HttpHeaders admin) throws Exception {
        var blocked = newRequest(2, admin);
        long id = blocked.id(), requestId = blocked.requestId();
        String workflow = "/api/compute/workflows/" + id;
        reach(workflow, "STOP", admin);
        var state = call(workflow, null, admin);
        String stopKey = operationKey(state);
        put("/api/compute/simulator/scenarios", Map.of("operationKey", stopKey, "mode", "TIMEOUT"), admin);
        state = call(workflow + "/advance", Map.of(), admin);
        assertEquals("STOP", state.path("step").asText());
        var unknown = findAlert(id, "ACTION_UNKNOWN", admin);
        assertEquals("RECONCILE", unknown.path("allowed_operation").asText());
        assertEquals(stopKey, unknown.path("operation_key").asText());
        assertFalse(unknown.path("requires_human").asBoolean(true));
        var stop = call("/api/compute/execution-actions/" + unknown.path("action_id").asLong() + "/reconcile", Map.of(), admin);
        assertEquals("SUCCEEDED", stop.path("status").asText());
        assertEquals(stopKey, stop.path("operationKey").asText());
        reach(workflow, "RUNNING", admin);
        call(workflow + "/stop", Map.of(), admin);
        state = reach(workflow, "RESTORE", admin);

        String key = operationKey(state);
        put("/api/compute/simulator/scenarios", Map.of("operationKey", key, "mode", "FAIL_THEN_SUCCESS", "failAttempts", 2), admin);
        state = call(workflow + "/advance", Map.of(), admin);
        assertProtectedRecovery(state, id);
        var alert = findAlert(id, "ACTION_FAILED", admin);
        assertTrue(alert.path("requires_human").asBoolean());
        assertEquals("RESTORE", alert.path("action_step").asText());
        assertEquals("SIMULATED_FAILURE", alert.path("action_error_code").asText());
        assertEquals(key, alert.path("operation_key").asText());
        assertEquals("RETRY", alert.path("allowed_operation").asText());

        String action = "/api/compute/execution-actions/" + alert.path("action_id").asLong();
        var editor = new com.bemodel.auth.PlatformUser();
        editor.setUsername("editor"); editor.setRole("EDITOR");
        var editorHeaders = new HttpHeaders();
        editorHeaders.setBearerAuth(jwt.issue(editor));
        var retryOnce = Map.of("reason", "已核对原预留，重试模拟恢复", "expectedAttemptCount", 1);
        assertEquals(403, http.exchange(action + "/retry", HttpMethod.POST, new HttpEntity<>(retryOnce, editorHeaders), JsonNode.class).getStatusCode().value());
        for (var invalid : List.of(Map.of("expectedAttemptCount", 1), Map.of("reason", " ", "expectedAttemptCount", 1))) {
            var result = http.exchange(action + "/retry", HttpMethod.POST, new HttpEntity<>(invalid, admin), JsonNode.class).getBody();
            assertEquals(500, result.path("code").asInt(), result.toString());
        }
        assertEquals("FAILED", call(action + "/retry", retryOnce, admin).path("status").asText());
        var repeated = call(action + "/retry", retryOnce, admin);
        assertEquals("FAILED", repeated.path("status").asText());
        assertEquals(2, repeated.path("attemptCount").asInt());
        assertProtectedRecovery(call(workflow, null, admin), id);

        String reason = "隔离验收：已复核恢复预留和原操作";
        String browserDir = System.getenv("COMPUTE_RECOVERY_BROWSER_DIR");
        if (browserDir != null) {
            long waiting = prepareResourceWait(admin);
            var ready = java.nio.file.Path.of(browserDir, "browser-ready.json");
            var done = ready.resolveSibling("browser-done");
            java.nio.file.Files.writeString(ready, json.writeValueAsString(Map.of("backend", http.getRootUri(), "normal", normalId,
                    "waiting", waiting, "manual", id, "request", requestId, "action", alert.path("action_id").asLong(), "reason", reason)));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(12);
            while (!java.nio.file.Files.exists(done) && System.nanoTime() < deadline) Thread.sleep(500);
            assertTrue(java.nio.file.Files.exists(done), "恢复页面验收未完成");
        } else {
            call(action + "/retry", Map.of("reason", reason, "expectedAttemptCount", 2), admin);
        }
        var retried = call(action + "/retry", Map.of("reason", reason, "expectedAttemptCount", 2), admin);
        assertEquals("SUCCEEDED", retried.path("status").asText(), retried.toString());
        assertEquals(key, retried.path("operationKey").asText());
        assertEquals(3, retried.path("attemptCount").asInt());
        var simulator = call("/api/compute/simulator/operations?operationKey=" + key, null, admin);
        assertEquals(3, simulator.path("send_count").asInt());
        assertEquals(1, simulator.path("effect_count").asInt());
        assertProtectedRecovery(call(workflow, null, admin), id);
        String tracePath = "/api/compute/trace/requests/" + requestId;
        var retries = call(tracePath, null, admin).path("manualRetries");
        assertEquals(2, retries.size(), retries.toString());
        assertEquals("FAILED", retries.get(0).path("result").asText());
        var finalRetry = retries.get(1);
        assertEquals("admin", finalRetry.path("actor").asText());
        assertEquals(reason, finalRetry.path("reason").asText());
        assertEquals(key, finalRetry.path("operation_key").asText());
        assertEquals("SUCCEEDED", finalRetry.path("result").asText());
        assertFalse(finalRetry.path("started_at").asText().isBlank());
        assertFalse(finalRetry.path("result_at").asText().isBlank());

        state = reach(workflow, "DONE", admin);
        assertEquals("RESTORED", state.path("recovery_state").asText());
        assertTrue(state.path("recovery").path("restored_hold_id").asLong() > 0);
        assertEquals(0, store.jdbc().queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE workflow_id=?", Integer.class, id));
        call(workflow + "/advance", Map.of(), admin);
        assertEquals(1, store.jdbc().queryForObject("SELECT COUNT(*) FROM hold_period WHERE group_id=2 AND deployment_id=2 AND ended_at IS NULL", Integer.class));
    }

    private long prepareResourceWait(HttpHeaders admin) {
        call("/api/compute/deployments/1/recovery-specs", Map.of("revisionId", 1, "vramBytesPerGpu", 1073741824,
                "gpuInterconnect", "NONE", "harnessTeamId", 1, "declaration", "Isolated A recovery"), admin);
        var flow = newRequest(3, admin);
        String path = "/api/compute/workflows/" + flow.id();
        reach(path, "RUNNING", admin);
        call(path + "/stop", Map.of(), admin);
        reach(path, "RESTORE_CHECK", admin);
        put("/api/compute/simulator/nodes/a800-demo/state", Map.of("gpus", List.of(Map.of("id", 4, "healthy", false))), admin);
        var waiting = call(path + "/advance", Map.of(), admin);
        assertEquals("WAITING", waiting.path("recovery_state").asText());
        var alert = findAlert(flow.id(), "RECOVERY_WAITING", admin);
        assertEquals("WAIT_REEVALUATION", alert.path("allowed_operation").asText());
        assertFalse(alert.path("requires_human").asBoolean(true));
        assertTrue(alert.path("action_id").isNull());
        assertFalse(alert.path("next_run_at").asText().isBlank());
        return flow.id();
    }

    private void assertProtectedRecovery(JsonNode state, long id) {
        assertEquals("RESTORE", state.path("step").asText(), state.toString());
        assertEquals("RESTORING", state.path("recovery_state").asText());
        var group = store.jdbc().queryForMap("SELECT current_hold_id,pending_allocation_id FROM gpu_group WHERE id=2");
        assertNull(group.get("current_hold_id"));
        assertNull(group.get("pending_allocation_id"));
        var reservation = store.jdbc().queryForMap("SELECT group_id,revision_id FROM compute_restore_reservation WHERE workflow_id=?", id);
        assertEquals(2, ((Number)reservation.get("group_id")).intValue());
        assertEquals(2, ((Number)reservation.get("revision_id")).intValue());
    }

    private record Flow(long id, long requestId) {}

    private Flow newRequest(int gpus, HttpHeaders admin) {
        call("/api/compute/simulator/nodes/a800-demo/observations", Map.of("validForSeconds", 120), admin);
        var body = Map.of("employeeId", 1, "projectId", 1, "taskTypeId", 1, "clientRequestKey", UUID.randomUUID().toString(),
                "requestedGpuCount", gpus, "requestedResourceSpec", Map.of("memoryBytes", 1024, "vramBytesPerGpu", 1073741824, "gpuInterconnect", "NONE"),
                "launchSpec", Map.of("imageRef", "demo/train"));
        long request = call("/api/compute/requests", body, admin).path("id").asLong();
        var selection = Map.of("nodeKey", "a800-demo", "requestId", request);
        call("/api/compute/queue", selection, admin);
        var reserved = call("/api/compute/reservations", selection, admin);
        long receipt = reserved.path("receipt").path("id").asLong();
        assertTrue(receipt > 0, reserved.toString());
        return new Flow(call("/api/compute/workflows", Map.of("reservationReceiptId", receipt), admin).path("id").asLong(), request);
    }

    private JsonNode reach(String workflow, String step, HttpHeaders admin) {
        var state = call(workflow, null, admin);
        for (int i = 0; i < 20 && !step.equals(state.path("step").asText()); i++) {
            var next = call(workflow + "/advance", Map.of(), admin);
            assertNotEquals(state.path("step").asText(), next.path("step").asText(), next.toString());
            state = next;
        }
        assertEquals(step, state.path("step").asText(), state.toString());
        return state;
    }

    private String operationKey(JsonNode workflow) {
        return "workflow:" + workflow.path("id").asLong() + ":" + workflow.path("step").asText() + ":" + workflow.path("row_version").asLong();
    }

    private JsonNode findAlert(long id, String code, HttpHeaders admin) {
        var alerts = call("/api/compute/alerts", null, admin);
        for (JsonNode alert : alerts.path("list")) {
            if (alert.path("workflow_id").asLong() == id && code.equals(alert.path("reason_code").asText()) && alert.path("active").asBoolean()) return alert;
        }
        throw new AssertionError(alerts.toString());
    }

    private void put(String path, Object body, HttpHeaders admin) {
        var result = http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, admin), JsonNode.class);
        assertEquals(200, result.getStatusCode().value());
        assertEquals(0, result.getBody().path("code").asInt(-1), result.getBody().toString());
    }
}
