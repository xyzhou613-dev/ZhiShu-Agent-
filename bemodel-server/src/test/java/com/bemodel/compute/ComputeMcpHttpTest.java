package com.bemodel.compute;

import com.bemodel.auth.*;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.ServletContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("compute")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "COMPUTE_MYSQL_SMOKE", matches = "true")
@EnabledIfEnvironmentVariable(named = "COMPUTE_ONTOLOGY_MYSQL_URL", matches = "jdbc:mysql:.*")
class ComputeMcpHttpTest {
    static ComputeMysqlTestDatabase db;
    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired JwtService jwt;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired ServletContext servletContext;
    @Autowired ComputeDatabase.Store store;
    @Autowired @Qualifier("platformJdbcTemplate") JdbcTemplate platform;

    @DynamicPropertySource static void database(DynamicPropertyRegistry p) throws Exception {
        db = ComputeMysqlTestDatabase.create();
        p.add("spring.datasource.url", db::platformUrl); p.add("spring.datasource.username", ComputeMysqlTestDatabase::username); p.add("spring.datasource.password", ComputeMysqlTestDatabase::password);
        p.add("compute.datasource.jdbc-url", db::businessUrl); p.add("compute.datasource.username", ComputeMysqlTestDatabase::username); p.add("compute.datasource.password", ComputeMysqlTestDatabase::password);
        p.add("spring.flyway.locations", () -> "classpath:db/compute-platform"); p.add("spring.config.import", () -> "");
        p.add("COMPUTE_ADMIN_PASSWORD", () -> "mcp-test-admin-password"); p.add("jwt.secret", () -> "mcp-test-jwt-secret-at-least-32-bytes"); p.add("app.secret-key", () -> "mcp-test-encryption-key");
        p.add("deepseek.api-key", () -> ""); p.add("knowledge.embedding.base-url", () -> "");
        p.add("compute.mcp.enabled", () -> "true"); p.add("compute.mcp.allowed-origins", () -> "http://localhost:5175");
        p.add("compute.workflow.enabled", () -> "false"); p.add("compute.queue.recheck-enabled", () -> "false");
        p.add("bemodel.inspect.cron", () -> "-"); p.add("bemodel.reconcile.cron", () -> "-"); p.add("bemodel.proposal.cron", () -> "-");
    }
    @AfterAll static void cleanup() throws Exception { if (db != null) db.close(); }

    @BeforeEach void useClientThatCanReadPostAuthenticationErrors() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory(
                java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()));
    }

    HttpHeaders headers(String role) {
        var user = new PlatformUser(); user.setUsername("mcp-" + role); user.setRole(role);
        var headers = new HttpHeaders(); headers.setBearerAuth(jwt.issue(user));
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        return headers;
    }
    ResponseEntity<JsonNode> rpc(String method, Object params, HttpHeaders headers) {
        return http.exchange("/api/compute/mcp", HttpMethod.POST,
                new HttpEntity<>(Map.of("jsonrpc", "2.0", "id", UUID.randomUUID().toString(), "method", method, "params", params), headers), JsonNode.class);
    }
    JsonNode tool(String name, Object arguments, HttpHeaders headers) {
        var response = rpc("tools/call", Map.of("name", name, "arguments", arguments), headers);
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        return response.getBody();
    }

    @Test void negotiatesProtocolListsOnlyReadToolsAndKeepsRoleIdentityAcrossHandlers() throws Exception {
        var before = store.jdbc().queryForMap("SELECT (SELECT COUNT(*) FROM compute_request) requests,(SELECT COUNT(*) FROM workflow_run) workflows,(SELECT COUNT(*) FROM execution_action) actions");
        for (String role : List.of("ADMIN", "EDITOR", "REVIEWER", "VIEWER")) {
            var headers = headers(role);
            var initialize = rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo", Map.of("name", "compute-test", "version", "1")), headers);
            assertEquals(200, initialize.getStatusCode().value(), String.valueOf(initialize.getBody()));
            assertEquals("zhishu-compute-mcp", initialize.getBody().path("result").path("serverInfo").path("name").asText());
            String protocol = initialize.getBody().path("result").path("protocolVersion").asText();
            assertFalse(protocol.isBlank()); headers.set("MCP-Protocol-Version", protocol);
            var listed = rpc("tools/list", Map.of(), headers).getBody().path("result").path("tools");
            var names = new HashSet<String>(); listed.forEach(t -> { names.add(t.path("name").asText()); assertTrue(t.path("annotations").path("readOnlyHint").asBoolean()); });
            assertEquals(Set.of("compute_groups", "compute_request_status", "compute_workflow_status", "compute_knowledge"), names);
            var groups = tool("compute_groups", Map.of(), headers);
            assertFalse(groups.path("result").path("isError").asBoolean(true), groups.toString());
            var facts = json.readTree(groups.path("result").path("content").get(0).path("text").asText());
            assertFalse(facts.path("authorizesExecution").asBoolean(true)); assertEquals(4, facts.path("facts").path("groups").size());
            var request = tool("compute_request_status", Map.of("id", 1), headers);
            boolean denied = !List.of("ADMIN", "EDITOR").contains(role);
            assertEquals(denied, request.path("result").path("isError").asBoolean(), request.toString());
            String requestText = request.path("result").path("content").get(0).path("text").asText();
            if (denied) assertFalse(requestText.contains("requestedGpuCount"));
            else {
                var detail = json.readTree(requestText);
                assertEquals(1, detail.path("facts").path("requestId").asLong());
                for (String field : List.of("launchSpec", "employeeId", "clientRequestKey", "notification_recipients", "lease_token")) assertFalse(requestText.contains(field));
            }
            var knowledge = tool("compute_knowledge", Map.of("q", "R-15 规则说明", "category", "RULE"), headers);
            assertFalse(knowledge.path("result").path("isError").asBoolean(true), knowledge.toString());
            assertTrue(knowledge.toString().contains("A800-v0.7"));
            assertTrue(platform.queryForObject("SELECT COUNT(*) FROM bm_compute_operation_audit WHERE actor=? AND operation='MCP_TOOL_RESULT'", Integer.class, "mcp-" + role) >= 3);
        }
        assertEquals(before, store.jdbc().queryForMap("SELECT (SELECT COUNT(*) FROM compute_request) requests,(SELECT COUNT(*) FROM workflow_run) workflows,(SELECT COUNT(*) FROM execution_action) actions"));
        var registrations = servletContext.getServletRegistrations();
        assertEquals(Set.of("/api/compute/mcp"), new HashSet<>(registrations.get("computeMcpServlet").getMappings()));
        assertTrue(registrations.values().stream().noneMatch(r -> r.getClassName().equals("io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport")));
    }

    @Test void rejectsAnonymousForeignOriginsUnknownWriteToolsAndInjectedArguments() throws Exception {
        var anonymous = new HttpHeaders(); anonymous.setContentType(MediaType.APPLICATION_JSON);
        assertEquals(401, rpc("tools/list", Map.of(), anonymous).getStatusCode().value());
        anonymous.setBearerAuth("invalid-token"); assertEquals(401, rpc("tools/list", Map.of(), anonymous).getStatusCode().value());
        var headers = headers("ADMIN"); headers.setOrigin("https://foreign.invalid");
        assertEquals(403, rpc("tools/list", Map.of(), headers).getStatusCode().value());
        headers.setOrigin("http://localhost:5175");
        assertEquals(200, rpc("tools/list", Map.of(), headers).getStatusCode().value());
        headers.remove("Origin");
        for (String name : List.of("compute_submit_request", "compute_stop_workflow", "ask_data_question", "exec", "shell")) {
            var rejected = tool(name, Map.of(), headers);
            assertTrue(rejected.has("error") || rejected.path("result").path("isError").asBoolean(), rejected.toString());
        }
        for (Object args : List.of(Map.of("id", "1; DROP TABLE compute_request"), Map.of("id", 1.5), Map.of("id", 1000000000), Map.of("id", 1, "command", "untrusted"))) {
            var rejected = tool("compute_request_status", args, headers);
            assertTrue(rejected.has("error") || rejected.path("result").path("isError").asBoolean(), rejected.toString());
        }
        assertEquals(404, http.getForEntity("/mcp", String.class).getStatusCode().value());
        assertFalse(platform.queryForObject("SELECT CAST(JSON_ARRAYAGG(detail) AS CHAR) FROM bm_compute_operation_audit WHERE operation LIKE 'MCP_%'", String.class).contains("DROP TABLE"));
    }

    @Test void auditFailureClosesTheGatewayBeforeReturningBusinessData() {
        platform.execute("CREATE TRIGGER mcp_audit_failure BEFORE INSERT ON bm_compute_operation_audit FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test audit failure'");
        try {
            var response = rpc("tools/list", Map.of(), headers("ADMIN"));
            assertEquals(503, response.getStatusCode().value());
            assertFalse(response.getBody().toString().contains("compute_groups"));
        } finally { platform.execute("DROP TRIGGER mcp_audit_failure"); }
    }

    @Test void concurrentRolesDoNotInheritAnotherCallersPrivileges() {
        var calls = new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        for (int i = 0; i < 12; i++) {
            String role = i % 2 == 0 ? "ADMIN" : "VIEWER";
            calls.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                var result = tool("compute_request_status", Map.of("id", 1), headers(role));
                assertEquals("VIEWER".equals(role), result.path("result").path("isError").asBoolean(), result.toString());
            }));
        }
        java.util.concurrent.CompletableFuture.allOf(calls.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
    }

    @Test void resultAuditFailureDiscardsQueriedFacts() {
        platform.execute("CREATE TRIGGER mcp_result_audit_failure BEFORE INSERT ON bm_compute_operation_audit FOR EACH ROW BEGIN IF NEW.operation='MCP_TOOL_RESULT' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test result audit failure'; END IF; END");
        try {
            var response = tool("compute_groups", Map.of(), headers("ADMIN"));
            assertTrue(response.path("result").path("isError").asBoolean());
            assertFalse(response.toString().contains("directlyAllocatable"));
            assertFalse(response.toString().contains("a800-demo"));
        } finally { platform.execute("DROP TRIGGER mcp_result_audit_failure"); }
    }
}
