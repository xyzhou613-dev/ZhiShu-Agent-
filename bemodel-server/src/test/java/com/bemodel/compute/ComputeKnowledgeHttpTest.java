package com.bemodel.compute;

import com.bemodel.auth.*;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("compute")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "COMPUTE_MYSQL_SMOKE", matches = "true")
@EnabledIfEnvironmentVariable(named = "COMPUTE_ONTOLOGY_MYSQL_URL", matches = "jdbc:mysql:.*")
class ComputeKnowledgeHttpTest {
    static ComputeMysqlTestDatabase db;
    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired JwtService jwt;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void database(DynamicPropertyRegistry p) throws Exception {
        db = ComputeMysqlTestDatabase.create();
        p.add("spring.datasource.url", db::platformUrl);
        p.add("spring.datasource.username", ComputeMysqlTestDatabase::username);
        p.add("spring.datasource.password", ComputeMysqlTestDatabase::password);
        p.add("compute.datasource.jdbc-url", db::businessUrl);
        p.add("compute.datasource.username", ComputeMysqlTestDatabase::username);
        p.add("compute.datasource.password", ComputeMysqlTestDatabase::password);
        p.add("spring.flyway.locations", () -> "classpath:db/compute-platform");
        p.add("spring.config.import", () -> "");
        p.add("COMPUTE_ADMIN_PASSWORD", () -> "knowledge-test-admin-password");
        p.add("jwt.secret", () -> "knowledge-test-jwt-secret-at-least-32-bytes");
        p.add("app.secret-key", () -> "knowledge-test-encryption-key");
        p.add("deepseek.api-key", () -> "");
        p.add("knowledge.embedding.base-url", () -> "");
        p.add("compute.workflow.enabled", () -> "false");
        p.add("compute.queue.recheck-enabled", () -> "false");
        p.add("bemodel.inspect.cron", () -> "-");
        p.add("bemodel.reconcile.cron", () -> "-");
        p.add("bemodel.proposal.cron", () -> "-");
    }
    @AfterAll static void cleanup() throws Exception { if (db != null) db.close(); }

    @Test void mcpIsDisabledByDefaultAndExposesNoTools() {
        var user = new PlatformUser(); user.setUsername("knowledge-admin"); user.setRole("ADMIN");
        var headers = new HttpHeaders(); headers.setBearerAuth(jwt.issue(user));
        var response = http.exchange("/api/compute/mcp", HttpMethod.POST,
                new HttpEntity<>(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"), headers), JsonNode.class);
        assertEquals(404, response.getStatusCode().value());
        assertFalse(response.getBody().toString().contains("compute_groups"));
        assertEquals(401, http.getForEntity("/api/compute/mcp", JsonNode.class).getStatusCode().value());
    }

    @Test void allRolesReadVersionedDocumentationButCannotWriteOrReadMedicalKnowledge() throws Exception {
        assertEquals(401, http.getForEntity("/api/compute/knowledge", JsonNode.class).getStatusCode().value());
        assertEquals(401, http.getForEntity("/api/compute/knowledge/R-15", JsonNode.class).getStatusCode().value());
        for (String role : List.of("ADMIN", "EDITOR", "REVIEWER", "VIEWER")) {
            var user = new PlatformUser(); user.setUsername("knowledge-" + role); user.setRole(role);
            var headers = new HttpHeaders(); headers.setBearerAuth(jwt.issue(user));
            var response = http.exchange("/api/compute/knowledge", HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
            assertEquals(200, response.getStatusCode().value());
            var catalog = response.getBody().path("data");
            assertEquals(17, catalog.path("articles").size());
            assertFalse(catalog.path("authorizesExecution").asBoolean(true));
            var article = http.exchange("/api/compute/knowledge/R-15", HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class).getBody().path("data");
            assertEquals("A800-v0.7", article.path("policyVersion").asText());
            assertFalse(article.path("sources").isEmpty());
            var answer = http.exchange("/api/compute/assistant/ask", HttpMethod.POST,
                    new HttpEntity<>(Map.of("question", "R-15 规则说明"), headers), JsonNode.class).getBody().path("data");
            assertEquals("KNOWLEDGE", answer.path("intent").asText());
            assertEquals("RULE", answer.path("llm").asText());
            assertEquals("R-15", answer.path("citations").get(0).path("id").asText());
            assertEquals("1.0.0", answer.path("citations").get(0).path("documentVersion").asText());
            assertFalse(answer.path("authorizesExecution").asBoolean(true));
            assertFalse(answer.path("needsConfirmation").asBoolean(true));
            var write = http.exchange("/api/compute/knowledge", HttpMethod.POST,
                    new HttpEntity<>(Map.of("text", "unreviewed"), headers), JsonNode.class);
            assertNotEquals(0, write.getBody().path("code").asInt());
            assertEquals(404, http.exchange("/api/knowledge/entries", HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class).getStatusCode().value());
        }
        if ("true".equals(System.getenv("COMPUTE_KNOWLEDGE_BROWSER_DEMO"))) {
            var ready = Path.of(System.getProperty("java.io.tmpdir"), "knowledge-browser-ready.txt");
            var done = ready.resolveSibling("knowledge-browser-done.txt");
            Files.deleteIfExists(done); Files.writeString(ready, http.getRootUri());
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(10);
            while (!Files.exists(done) && System.nanoTime() < deadline) Thread.sleep(500);
            assertTrue(Files.exists(done), "浏览器验收未完成"); Files.deleteIfExists(ready);
        }
    }
}
