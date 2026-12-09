package com.bemodel.compute;

import com.bemodel.common.BizException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.flywaydb.core.Flyway;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL", matches="jdbc:mysql:.*")
class ComputeReviewDatabaseTest {
    ComputeWorkflowDatabaseTest f;
    ComputeGovernanceService governance;
    ComputeAlertService alerts;
    @BeforeEach void setup() throws Exception {
        f = new ComputeWorkflowDatabaseTest(); f.setup();
        var runner = new ComputeRuleRunner(ComputeReleaseBridgeTest.bridge(f.db), new ComputeRuleService(null, f.json), f.json);
        governance = new ComputeGovernanceService(f.store, new ComputeEvidenceService(f.store, runner, f.json), f.json);
        alerts = new ComputeAlertService(f.store); f.wf.alerts = alerts;
    }
    @AfterEach void cleanup() throws Exception { if (f != null) f.cleanup(); }
    com.fasterxml.jackson.databind.node.ObjectNode scanBody(long workflow) {
        return f.json.createObjectNode().put("nodeKey", "a800-demo").put("requestId", ((Number) f.wf.detail(workflow).get("request_id")).longValue());
    }
    long issue(String reason) { return f.j.queryForObject("SELECT id FROM compute_quality_issue WHERE reason_code=? ORDER BY id LIMIT 1", Long.class, reason); }

    @Test void repeatedProblemsUpdateOriginalAndVerificationRequiresFreshFacts() {
        long w = f.create(); var body = scanBody(w);
        // Append an invalid new observation; existing sealed snapshots are untouched.
        f.j.update("INSERT INTO resource_observation(node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,source,observed_at,valid_until,status,values_json) SELECT node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,source,UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 120 SECOND),'OK',JSON_OBJECT('healthy','wrong','occupied',FALSE) FROM resource_observation WHERE subject_kind='GPU' AND subject_id=8 ORDER BY id DESC LIMIT 1");
        governance.scan(body); long id = issue("INVALID_VALUE:healthy");
        governance.scan(body);
        assertEquals(1, f.j.queryForObject("SELECT COUNT(*) FROM compute_quality_issue WHERE id=?", Integer.class, id));
        assertEquals(2, f.j.queryForObject("SELECT occurrences FROM compute_quality_issue WHERE id=?", Integer.class, id));
        assertEquals(false, governance.verify(id).get("resolved"));
        f.fresh(); assertEquals(true, governance.verify(id).get("resolved"));
        assertEquals("RESOLVED", f.j.queryForObject("SELECT status FROM compute_quality_issue WHERE id=?", String.class, id));
        assertEquals("PENDING", f.allocation(w));
        assertThrows(Exception.class, () -> f.j.update("DELETE FROM resource_event WHERE source='COMPUTE_GOVERNANCE'"));
    }

    @Test void conflictsAndOutOfRangeValuesCannotBeSchedulingEvidence() {
        long w = f.create(); var body = scanBody(w);
        f.j.update("INSERT INTO resource_observation(node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,source,observed_at,valid_until,status,values_json) SELECT node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,'OTHER_SOURCE',UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 120 SECOND),'OK',JSON_OBJECT('healthy',TRUE,'occupied',TRUE) FROM resource_observation WHERE subject_kind='GPU' AND subject_id=8 ORDER BY id DESC LIMIT 1");
        f.j.update("INSERT INTO resource_observation(node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,source,observed_at,valid_until,status,values_json) SELECT node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,source,UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 120 SECOND),'OK',JSON_OBJECT('memoryUsedBytes',9223372036854775807,'temporaryUsedBytes',0,'persistentUsedBytes',0) FROM resource_observation WHERE subject_kind='NODE' ORDER BY id DESC LIMIT 1");
        var scan = governance.scan(body); long snapshot = ((Number) scan.get("snapshotId")).longValue();
        assertEquals(1, f.j.queryForObject("SELECT COUNT(*) FROM compute_quality_issue WHERE reason_code='SOURCE_CONFLICT'", Integer.class));
        assertEquals(1, f.j.queryForObject("SELECT COUNT(*) FROM compute_quality_issue WHERE reason_code='VALUE_OUT_OF_RANGE:memoryUsedBytes'", Integer.class));
        assertFalse(f.json.valueToTree(f.j.queryForObject("SELECT manifest FROM evidence_snapshot WHERE id=?", String.class, snapshot)).isNull());
        assertFalse(read(f.j.queryForObject("SELECT manifest FROM evidence_snapshot WHERE id=?", String.class, snapshot)).path("usable").asBoolean());
        f.wf.advance(w); assertEquals("HANDOVER", f.step(w)); assertEquals("PENDING", f.allocation(w));
    }

    @Test void auditWriteFailureRollsBackScanAndIssueUpdates() {
        long w = f.create(); long before = f.j.queryForObject("SELECT COUNT(*) FROM evidence_snapshot", Long.class);
        f.j.execute("CREATE TRIGGER test_review_failure BEFORE INSERT ON resource_event FOR EACH ROW BEGIN IF NEW.source='COMPUTE_GOVERNANCE' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END");
        try { assertThrows(Exception.class, () -> governance.scan(scanBody(w))); }
        finally { f.j.execute("DROP TRIGGER test_review_failure"); }
        assertEquals(before, f.j.queryForObject("SELECT COUNT(*) FROM evidence_snapshot", Long.class));
        assertEquals(0, f.j.queryForObject("SELECT COUNT(*) FROM compute_quality_issue", Integer.class));
    }

    @Test void acknowledgmentDoesNotResolveUnknownActionOrReleaseResourcesAndTraceIsLinked() throws Exception {
        long w = f.create(); f.fresh(); f.wf.advance(w);
        f.sim.scenario(f.json.createObjectNode().put("operationKey", "workflow:" + w + ":START_JOB:1").put("mode", "TIMEOUT"));
        f.wf.advance(w); assertEquals("START_JOB", f.step(w));
        alerts.refresh(); long alert = f.j.queryForObject("SELECT id FROM compute_alert WHERE workflow_id=? AND reason_code='ACTION_UNKNOWN'", Long.class, w);
        alerts.refresh(); assertEquals(1, f.j.queryForObject("SELECT COUNT(*) FROM compute_alert WHERE workflow_id=? AND reason_code='ACTION_UNKNOWN'", Integer.class, w));
        alerts.acknowledge(alert); assertEquals(0, alerts.unread());
        assertEquals("OCCUPIED", f.allocation(w));
        assertEquals("UNKNOWN", f.j.queryForObject("SELECT status FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'", String.class, w));
        long request = ((Number) f.wf.detail(w).get("request_id")).longValue();
        var trace = new ComputeTraceService(f.store).request(request);
        assertFalse(((List<?>) trace.get("checks")).isEmpty()); assertFalse(((List<?>) trace.get("evidenceLinks")).isEmpty());
        String serialized = f.json.writeValueAsString(trace);
        for (String forbidden : List.of("launch_spec", "demo/test", "notification_recipients", "lease_token", "input_json", "receipt")) assertFalse(serialized.contains(forbidden), forbidden);
        f.wf.advance(w); assertEquals("RUNNING", f.step(w));
        assertEquals(false, f.j.queryForMap("SELECT active FROM compute_alert WHERE id=?", alert).get("active"));
        assertThrows(Exception.class, () -> f.j.update("UPDATE resource_event SET event_type='CHANGED' WHERE source='COMPUTE_ALERT'"));
        assertThrows(BizException.class, () -> new ComputeTraceService(f.store).request(999999));
    }

    @Test void upgradePreservesOldWorkflowAndRepeatedMigrationDoesNothing() throws Exception {
        try (var db = ComputeMysqlTestDatabase.create("16")) {
            var before = db.business().queryForMap("SELECT * FROM gpu_group WHERE id=2");
            var flyway = Flyway.configure().dataSource(db.businessUrl(), ComputeMysqlTestDatabase.username(), ComputeMysqlTestDatabase.password()).locations("classpath:db/a800-compute").target("17").load();
            assertEquals(1, flyway.migrate().migrationsExecuted); assertEquals(0, flyway.migrate().migrationsExecuted);
            assertEquals(before, db.business().queryForMap("SELECT * FROM gpu_group WHERE id=2"));
            assertEquals(0, db.business().queryForObject("SELECT COUNT(*) FROM compute_alert", Integer.class));
        }
    }
    private com.fasterxml.jackson.databind.JsonNode read(String value) { try { return f.json.readTree(value); } catch (Exception e) { throw new RuntimeException(e); } }
}
