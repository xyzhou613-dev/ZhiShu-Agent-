package com.bemodel.compute;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "COMPUTE_ONTOLOGY_MYSQL_URL", matches = "jdbc:mysql:.*")
class ComputeLegacyDemoReservationMigrationTest {
    @Test
    void releasesOnlyTheUnstartedLegacyReservationAndKeepsTheActualHolder() throws Exception {
        try (var db = ComputeMysqlTestDatabase.create("17")) {
            var jdbc = db.business();
            var originalHold = jdbc.queryForMap("SELECT * FROM hold_period WHERE id=2");
            jdbc.update("""
                    INSERT INTO compute_queue(request_id,target_group_id,node_id,priority,submitted_at,reason_code)
                    SELECT id,2,1,2,submitted_at,'TEST_WAIT' FROM compute_request WHERE id=1
                    """);
            jdbc.update("""
                    INSERT INTO compute_request(employee_id,project_id,task_type_id,client_request_key,
                        request_fingerprint,requested_gpu_count,requested_resource_spec,launch_spec,status)
                    VALUES(1,1,1,'another-request',SHA2('another-request',256),1,
                        '{"memoryBytes":1024}','{"imageRef":"demo/train"}','APPROVED')
                    """);
            jdbc.update("""
                    INSERT INTO compute_job(request_id,task_type_id,effective_gpu_count,effective_resource_spec)
                    SELECT id,task_type_id,1,'{"memoryBytes":1024}' FROM compute_request WHERE client_request_key='another-request'
                    """);
            jdbc.update("""
                    INSERT INTO gpu_allocation(job_id,group_id,memory_bytes)
                    SELECT j.id,4,1024 FROM compute_job j JOIN compute_request r ON r.id=j.request_id
                    WHERE r.client_request_key='another-request'
                    """);
            long otherAllocation = jdbc.queryForObject("SELECT id FROM gpu_allocation WHERE group_id=4", Long.class);
            jdbc.update("UPDATE gpu_group SET pending_allocation_id=? WHERE group_code='FLEX'", otherAllocation);

            var migration = latest(db);
            assertEquals(3, migration.migrate().migrationsExecuted);
            assertEquals("20", migration.info().current().getVersion().getVersion());
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM compute_request WHERE id=1", String.class));
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM compute_job WHERE id=1", String.class));
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM compute_queue WHERE request_id=1", String.class));
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM gpu_allocation WHERE id=1", String.class));
            assertEquals("LEGACY_DEMO_RESERVATION_RETIRED", jdbc.queryForObject("SELECT close_reason FROM gpu_allocation WHERE id=1", String.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM active_job WHERE request_id=1", Integer.class));
            assertNull(jdbc.queryForObject("SELECT pending_allocation_id FROM gpu_group WHERE group_code='B'", Long.class));
            assertEquals(2L, jdbc.queryForObject("SELECT current_hold_id FROM gpu_group WHERE group_code='B'", Long.class));
            assertEquals(originalHold, jdbc.queryForMap("SELECT * FROM hold_period WHERE id=2"));
            assertEquals("RUNNING", jdbc.queryForObject("SELECT status FROM deployment WHERE id=2", String.class));
            assertEquals(otherAllocation, jdbc.queryForObject("SELECT pending_allocation_id FROM gpu_group WHERE group_code='FLEX'", Long.class));
            assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM gpu_allocation WHERE id=?", String.class, otherAllocation));
            assertEquals(0, migration.migrate().migrationsExecuted);
        }
    }

    @Test
    void preservesTheSampleIfItAlreadyBelongsToAWorkflow() throws Exception {
        try (var db = ComputeMysqlTestDatabase.create("19")) {
            var jdbc = db.business();
            long snapshot = ComputeReleaseBridge.insert(jdbc, "INSERT INTO evidence_snapshot(as_of) VALUES(UTC_TIMESTAMP(6))");
            long decision = ComputeReleaseBridge.insert(jdbc, """
                    INSERT INTO decision(request_id,kind,outcome,as_of,snapshot_id)
                    SELECT 1,'SUBMISSION','APPROVED',as_of,id FROM evidence_snapshot WHERE id=?
                    """, snapshot);
            jdbc.update("INSERT INTO workflow_run(request_id,decision_id,group_id,job_id) VALUES(1,?,2,1)", decision);

            assertEquals(1, latest(db).migrate().migrationsExecuted);
            assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM gpu_allocation WHERE id=1", String.class));
            assertEquals(1L, jdbc.queryForObject("SELECT pending_allocation_id FROM gpu_group WHERE group_code='B'", Long.class));
        }
    }

    @Test
    void preservesTheSampleAndItsRuntimeBinding() throws Exception {
        try (var db = ComputeMysqlTestDatabase.create("19")) {
            var jdbc = db.business();
            var json = new ObjectMapper().findAndRegisterModules();
            var identities = new ComputeRuntimeIdentityService(new ComputeDatabase.Store(jdbc, null), json);
            String instanceKey = "a".repeat(64);
            var report = json.createObjectNode().put("nodeKey", "isolated-runtime-node")
                    .put("runtime", "DOCKER").put("sourceKind", "SIMULATED").put("source", "V20_TEST")
                    .put("reportKey", "sample-job").put("observedAt", Instant.now().minusSeconds(1).toString());
            var gpus = report.putArray("gpus");
            for (int i = 0; i < 8; i++) gpus.addObject().put("uuid", "GPU-DEMO-" + i).put("index", i);
            // The sample allocation has no recorded GPU membership. Bind a CPU-only container.
            report.putArray("instances").addObject().put("key", instanceKey).put("name", "sample-job-container")
                    .put("state", "RUNNING").put("gpuIdentityComplete", true).putArray("gpuUuids");
            identities.record(report);
            long instance = jdbc.queryForObject("SELECT id FROM compute_runtime_instance WHERE instance_key=?", Long.class, instanceKey);
            long observation = jdbc.queryForObject("SELECT id FROM compute_runtime_observation WHERE instance_id=?", Long.class, instance);
            identities.bind(instance, json.createObjectNode().put("observationId", observation).put("jobId", 1)
                    .put("reason", "Isolated test runtime ownership review"));
            var binding = jdbc.queryForMap("SELECT * FROM compute_runtime_binding WHERE job_id=1");

            assertEquals(1, latest(db).migrate().migrationsExecuted);
            assertEquals(binding, jdbc.queryForMap("SELECT * FROM compute_runtime_binding WHERE job_id=1"));
            assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM compute_request WHERE id=1", String.class));
            assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM gpu_allocation WHERE id=1", String.class));
            assertEquals(1L, jdbc.queryForObject("SELECT pending_allocation_id FROM gpu_group WHERE group_code='B'", Long.class));
        }
    }

    private static Flyway latest(ComputeMysqlTestDatabase db) {
        return Flyway.configure().dataSource(db.businessUrl(), ComputeMysqlTestDatabase.username(),
                ComputeMysqlTestDatabase.password()).locations("classpath:db/a800-compute").load();
    }
}
