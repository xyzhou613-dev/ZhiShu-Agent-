package com.bemodel.compute;

import com.bemodel.auth.JwtService;
import com.bemodel.auth.PlatformUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("compute")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "COMPUTE_MYSQL_SMOKE", matches = "true")
@EnabledIfEnvironmentVariable(named = "COMPUTE_ONTOLOGY_MYSQL_URL", matches = "jdbc:mysql:.*")
class ComputeNodeObservationHttpTest {
    private static final String SOURCE = "N16_ISOLATED_COLLECTOR";
    private static final String PASSWORD = "n16-isolated-test-admin";
    private static ComputeMysqlTestDatabase db;

    @MockBean ComputeDatasourceBootstrap bootstrap;
    @Autowired TestRestTemplate http;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    private ComputeReleaseBridge publisher;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        db = ComputeMysqlTestDatabase.create();
        properties.add("spring.datasource.url", db::platformUrl);
        properties.add("spring.datasource.username", ComputeMysqlTestDatabase::username);
        properties.add("spring.datasource.password", ComputeMysqlTestDatabase::password);
        properties.add("compute.datasource.jdbc-url", db::businessUrl);
        properties.add("compute.datasource.username", ComputeMysqlTestDatabase::username);
        properties.add("compute.datasource.password", ComputeMysqlTestDatabase::password);
        properties.add("spring.flyway.locations", () -> "classpath:db/compute-platform");
        properties.add("spring.config.import", () -> "");
        properties.add("COMPUTE_ADMIN_PASSWORD", () -> PASSWORD);
        properties.add("jwt.secret", () -> "n16-test-jwt-secret-at-least-32-bytes");
        properties.add("app.secret-key", () -> "n16-isolated-test-encryption-key");
        properties.add("compute.runtime.mode", () -> "SIMULATION");
        properties.add("compute.simulator.enabled", () -> "false");
        properties.add("compute.workflow.enabled", () -> "false");
        properties.add("compute.queue.recheck-enabled", () -> "false");
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (db != null) db.close();
    }

    @Test
    void requiresJwtAndAdministratorRole() throws Exception {
        ObjectNode body = gpu(0, ComputeEvidenceService.now().minusSeconds(1));
        var request = HttpRequest.newBuilder(URI.create(http.getRootUri() + ComputeNodeObservationController.PATH))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(401, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        for (String role : List.of("VIEWER", "REVIEWER", "EDITOR")) {
            String username = "ingest-" + role.toLowerCase(java.util.Locale.ROOT);
            db.platform().update("""
                    INSERT INTO bm_user(username,password_hash,display_name,role)
                    SELECT ?,password_hash,?,? FROM bm_user WHERE username='admin'
                    """, username, username, role);
            var user = new PlatformUser();
            user.setUsername(username);
            user.setRole(role);
            var headers = new HttpHeaders();
            headers.setBearerAuth(jwt.issue(user));
            assertEquals(403, send(ComputeNodeObservationController.PATH, body, headers).getStatusCode().value(), role);
        }
    }

    @Test
    void validatesPersistsAndUsesOnlyEligibleLatestObservations() throws Exception {
        var headers = login();
        Instant at = ComputeEvidenceService.now().minusSeconds(5);
        var sample = gpu(0, at);
        reject(headers, sample, "SOURCE_POLICY_UNAVAILABLE");
        publisher = ComputeReleaseBridgeTest.bridge(db);
        publish("SIMULATED", SOURCE, "n16-simulation");

        for (String key : List.of("subjectId", "resourceId", "eventType", "timestamp", "value", "source", "localIndex")) {
            var incomplete = sample.deepCopy();
            incomplete.remove(key);
            reject(headers, incomplete, "MISSING_FIELD：" + key);
        }
        reject(headers, sample.deepCopy().put("subjectId", 9999), "UNKNOWN_NODE");
        db.business().update("""
                INSERT INTO compute_node(id,node_key,hostname,memory_capacity_bytes,temporary_capacity_bytes,persistent_capacity_bytes)
                VALUES(2,'other-node','other-node',0,0,0)
                """);
        reject(headers, sample.deepCopy().put("subjectId", 2), "GPU_NODE_MISMATCH");
        reject(headers, sample.deepCopy().put("localIndex", 1), "GPU_INDEX_MISMATCH");
        reject(headers, sample.deepCopy().put("resourceId", "GPU-UNKNOWN"), "UNKNOWN_GPU");
        reject(headers, sample.deepCopy().put("timestamp", "2026-11-06T10:00:00"), "INVALID_TIMESTAMP");
        reject(headers, sample.deepCopy().put("timestamp", Instant.now().plusSeconds(30).toString()), "TIMESTAMP_OUT_OF_RANGE");
        reject(headers, sample.deepCopy().put("source", "WRONG_SOURCE"), "SOURCE_MISMATCH");
        reject(headers, sample.deepCopy().put("source", ComputeSimulatorService.SOURCE), "SOURCE_MISMATCH");
        reject(headers, sample.deepCopy().put("testOnly", false), "SOURCE_KIND_MISMATCH");
        var invalidGpu = sample.deepCopy();
        ((ObjectNode)invalidGpu.get("value")).put("utilizationPercent", 101);
        reject(headers, invalidGpu, "VALUE_OUT_OF_RANGE：utilizationPercent");
        ((ObjectNode)invalidGpu.get("value")).put("utilizationPercent", 1).put("vramUsedBytes", 85899345921L);
        reject(headers, invalidGpu, "VALUE_OUT_OF_RANGE：vramUsedBytes");
        var invalidNode = watermark(at);
        ((ObjectNode)invalidNode.get("value")).put("memoryUsedBytes", Long.MAX_VALUE);
        reject(headers, invalidNode, "VALUE_OUT_OF_RANGE：memoryUsedBytes");
        reject(headers, sample.deepCopy().put("status", "ERROR"), "INVALID_VALUE");
        assertEquals(0, ingestedCount());
        var audit = db.platform().queryForList("""
                SELECT detail FROM bm_compute_operation_audit WHERE operation='NODE_OBSERVATION_REJECTED'
                """, String.class);
        assertTrue(audit.stream().anyMatch(row -> row.contains("WRONG_SOURCE") && row.contains("SOURCE_MISMATCH")));
        assertTrue(audit.stream().noneMatch(row -> row.contains("vramUsedBytes\":") || row.contains("occupied")));

        JsonNode expired = accepted(headers, gpu(0, at.minusSeconds(240)));
        var expiredEvidence = gpuEvidence(snapshot(headers), 1);
        assertEquals(expired.path("observationId"), expiredEvidence.path("observationId"));
        assertUnusable(expiredEvidence, "STALE_EVIDENCE");

        var timestampWithOffset = sample.deepCopy().put("timestamp", at.atOffset(ZoneOffset.ofHours(8)).toString());
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> accepted(headers, timestampWithOffset));
            var two = threads.submit(() -> accepted(headers, sample));
            assertEquals(one.get(), two.get());
        }
        JsonNode receipt = accepted(headers, sample);
        long gpuObservation = receipt.path("observationId").asLong();
        assertEquals(at, Instant.parse(receipt.path("observedAt").asText()));
        assertEquals(at.plusSeconds(120), Instant.parse(receipt.path("validUntil").asText()));
        assertEquals("SIMULATED", receipt.path("sourceKind").asText());
        assertEquals(2, ingestedCount());

        var conflict = sample.deepCopy();
        ((ObjectNode)conflict.get("value")).put("healthy", false);
        reject(headers, conflict, "OBSERVATION_CONFLICT");
        var older = conflict.deepCopy().put("timestamp", at.minusSeconds(1).toString());
        accepted(headers, older);
        for (int i = 1; i < 8; i++) accepted(headers, gpu(i, at));
        accepted(headers, watermark(at));
        var heartbeat = report("HEARTBEAT", "a800-demo", at);
        heartbeat.putObject("value").put("alive", true);
        var container = report("CONTAINER", "container-test-17", at);
        container.putObject("value").put("running", true);
        accepted(headers, heartbeat);
        long containerObservation = accepted(headers, container).path("observationId").asLong();
        var containerRow = db.business().queryForMap("""
                SELECT source_subject_kind,source_subject_key,subject_kind,subject_id FROM resource_observation WHERE id=?
                """, containerObservation);
        assertEquals("CONTAINER", containerRow.get("source_subject_kind"));
        assertEquals("container-test-17", containerRow.get("source_subject_key"));
        assertNull(containerRow.get("subject_kind"));
        assertNull(containerRow.get("subject_id"));
        var healthySnapshot = snapshot(headers);
        assertTrue(healthySnapshot.path("snapshot").path("manifest").path("usable").asBoolean(), healthySnapshot.toString());
        assertEquals(10, healthySnapshot.path("evidence").size());
        assertEquals(gpuObservation, gpuEvidence(healthySnapshot, 1).path("observationId").asLong());

        var failure = gpu(0, at.plusSeconds(2)).put("status", "ERROR").put("errorCode", "DCGM_TIMEOUT").putNull("value");
        long failedObservation = accepted(headers, failure).path("observationId").asLong();
        var failed = db.business().queryForMap("SELECT status,values_json,error_detail FROM resource_observation WHERE id=?", failedObservation);
        assertEquals("ERROR", failed.get("status"));
        assertNull(failed.get("values_json"));
        assertEquals("DCGM_TIMEOUT", failed.get("error_detail"));
        accepted(headers, gpu(0, at.plusSeconds(1)));
        var failedEvidence = gpuEvidence(snapshot(headers), 1);
        assertEquals(failedObservation, failedEvidence.path("observationId").asLong());
        assertUnusable(failedEvidence, "OBSERVATION_ERROR");
        assertFalse(failedEvidence.path("values").has("healthy"));
        assertEquals("DCGM_TIMEOUT", failedEvidence.path("values").path("errorCode").asText());

        db.platform().update("""
                UPDATE bm_compute_data_asset SET source_kind='CONNECTED',version=version+1 WHERE asset_code='GPU_OBSERVATION'
                """);
        reject(headers, gpu(0, at.plusSeconds(3)).put("testOnly", false), "SOURCE_KIND_MISMATCH");
        publish("CONNECTED", SOURCE, "n16-connected");
        assertUnusable(gpuEvidence(snapshot(headers), 1), "SOURCE_KIND_MISMATCH");
        var live = gpu(0, at.plusSeconds(3)).put("testOnly", false);
        assertEquals("CONNECTED", accepted(headers, live).path("sourceKind").asText());
        assertTrue(gpuEvidence(snapshot(headers), 1).path("values").path("usable").asBoolean());

        publish("CONNECTED", "N16_REPLACEMENT_COLLECTOR", "n16-source-replaced");
        assertUnusable(gpuEvidence(snapshot(headers), 1), "SOURCE_MISMATCH");
        assertEquals(healthySnapshot, getSnapshot(headers, healthySnapshot.path("snapshot").path("id").asLong()));
    }

    private void publish(String kind, String source, String tag) throws Exception {
        db.platform().update("""
                UPDATE bm_compute_data_asset SET source_kind=?,authoritative_source=?,max_age_seconds=120,version=version+1
                WHERE asset_code IN ('GPU_OBSERVATION','NODE_WATERMARK','RESOURCE_USAGE_LOG')
                """, kind, source);
        var rules = ComputeReleaseBridgeTest.rules();
        for (var rule : rules) {
            if ("R-11".equals(rule.getRuleCode())) {
                var definition = (ObjectNode)json.readTree(rule.getExprJson());
                ((ObjectNode)definition.path("parameters")).put("maxAgeSeconds", 600);
                rule.setExprJson(definition.toString());
            }
        }
        long id = ComputeReleaseBridgeTest.publish(db, publisher, publisher.prepare(rules), tag);
        assertEquals(id, ((Number)publisher.active().get("source_release_id")).longValue());
    }

    private HttpHeaders login() {
        var response = http.postForObject("/api/auth/login", Map.of("username", "admin", "password", PASSWORD), JsonNode.class);
        assertNotNull(response);
        assertEquals(0, response.path("code").asInt(-1), response.toString());
        var headers = new HttpHeaders();
        headers.setBearerAuth(response.path("data").path("token").asText());
        return headers;
    }

    private ObjectNode report(String eventType, String resource, Instant timestamp) {
        return json.createObjectNode().put("subjectId", 1).put("resourceId", resource).put("eventType", eventType)
                .put("timestamp", timestamp.toString()).put("source", SOURCE).put("testOnly", true);
    }

    private ObjectNode gpu(int index, Instant timestamp) {
        var report = report("GPU", "GPU-DEMO-" + index, timestamp).put("localIndex", index);
        report.putObject("value").put("healthy", true).put("occupied", index < 7)
                .put("utilizationPercent", 8).put("vramUsedBytes", 4096);
        return report;
    }

    private ObjectNode watermark(Instant timestamp) {
        var report = report("NODE_WATERMARK", "a800-demo", timestamp);
        report.putObject("value").put("memoryUsedBytes", 1024)
                .put("temporaryUsedBytes", 2048).put("persistentUsedBytes", 4096);
        return report;
    }

    private ResponseEntity<JsonNode> send(String path, Object body, HttpHeaders headers) {
        var requestHeaders = new HttpHeaders();
        requestHeaders.putAll(headers);
        requestHeaders.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, requestHeaders), JsonNode.class);
    }

    private JsonNode accepted(HttpHeaders headers, JsonNode report) {
        return ok(send(ComputeNodeObservationController.PATH, report, headers));
    }

    private void reject(HttpHeaders headers, JsonNode report, String reason) {
        var response = send(ComputeNodeObservationController.PATH, report, headers);
        assertEquals(200, response.getStatusCode().value());
        var result = response.getBody();
        assertNotNull(result);
        assertEquals(500, result.path("code").asInt(-1), result.toString());
        assertTrue(result.path("msg").asText().startsWith(reason), result.toString());
    }

    private JsonNode snapshot(HttpHeaders headers) {
        return ok(send("/api/compute/evidence-snapshots", Map.of("nodeKey", "a800-demo", "requestId", 1), headers));
    }

    private JsonNode getSnapshot(HttpHeaders headers, long id) {
        return ok(http.exchange("/api/compute/evidence-snapshots/" + id, org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class));
    }

    private JsonNode gpuEvidence(JsonNode snapshot, long id) {
        for (JsonNode evidence : snapshot.path("evidence")) {
            JsonNode values = evidence.path("values");
            if ("GPU".equals(values.path("subjectKind").asText()) && values.path("subjectId").asLong() == id) return evidence;
        }
        return fail("Missing GPU evidence " + id);
    }

    private void assertUnusable(JsonNode evidence, String why) {
        assertFalse(evidence.path("values").path("usable").asBoolean(true), evidence.toString());
        assertTrue(evidence.path("values").path("issues").toString().contains(why), evidence.toString());
    }

    private long ingestedCount() {
        return db.business().queryForObject("SELECT COUNT(*) FROM resource_observation WHERE ingest_key IS NOT NULL", Long.class);
    }

    private JsonNode ok(ResponseEntity<JsonNode> response) {
        assertEquals(200, response.getStatusCode().value());
        var result = response.getBody();
        assertNotNull(result);
        assertEquals(0, result.path("code").asInt(-1), result.toString());
        return result.path("data");
    }
}
