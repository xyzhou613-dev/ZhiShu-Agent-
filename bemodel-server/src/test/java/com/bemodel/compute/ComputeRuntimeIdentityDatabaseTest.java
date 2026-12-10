package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL",matches="jdbc:mysql:.*")
class ComputeRuntimeIdentityDatabaseTest {
    ComputeMysqlTestDatabase db;
    ComputeRuntimeIdentityService service;
    ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    static final String OLD="a".repeat(64),NEW="b".repeat(64);
    final Instant base=Instant.now().minusSeconds(60);
    @BeforeEach void prepare() throws Exception { db=ComputeMysqlTestDatabase.create();service=new ComputeRuntimeIdentityService(new ComputeDatabase.Store(db.business(),null),json); }
    @AfterEach void close() throws Exception { if(db!=null)db.close(); }

    ObjectNode report(String key,int second,String...states) {
        var body=json.createObjectNode().put("nodeKey","isolated-runtime-node").put("runtime","DOCKER").put("sourceKind","SIMULATED")
                .put("source","M08_ISOLATED_TEST").put("reportKey",key).put("observedAt",base.plusSeconds(second).toString());
        var gpus=body.putArray("gpus");for(int i=0;i<8;i++)gpus.addObject().put("uuid","GPU-DEMO-"+i).put("index",i);
        var instances=body.putArray("instances");
        for(int i=0;i<states.length;i++) {var instance=instances.addObject().put("key",i==0?OLD:NEW).put("name",i==0?"old-container":"new-container").put("state",states[i]).put("gpuIdentityComplete",true);instance.putArray("gpuUuids").add("GPU-DEMO-4");}
        return body;
    }
    long instance(String key) { return db.business().queryForObject("SELECT id FROM compute_runtime_instance WHERE instance_key=?",Long.class,key); }
    long observation(long id) { return ((Number)((List<Map<String,Object>>)service.detail(id).get("observations")).getFirst().get("id")).longValue(); }
    ObjectNode bindBody(long id) { return json.createObjectNode().put("observationId",observation(id)).put("deploymentRevisionId",2).put("reason","Explicit isolated ownership review"); }

    @Test void upgradesV17PreservesFactsAndRepeatedMigrationIsEmpty() throws Exception {
        try(var legacy=ComputeMysqlTestDatabase.create("17")) {
            var before=legacy.business().queryForList("SELECT * FROM gpu_group ORDER BY id");
            var migration=Flyway.configure().dataSource(legacy.businessUrl(),ComputeMysqlTestDatabase.username(),ComputeMysqlTestDatabase.password()).locations("classpath:db/a800-compute").target("18").load();
            assertEquals(1,migration.migrate().migrationsExecuted);assertEquals(0,migration.migrate().migrationsExecuted);
            assertEquals(before,legacy.business().queryForList("SELECT * FROM gpu_group ORDER BY id"));
            assertEquals(0,legacy.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_binding",Integer.class));
        }
        assertEquals(52,db.business().queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name<>'flyway_schema_history'",Integer.class));
    }

    @Test void preservesReportsDeduplicatesAndOrdersLateObservationsByCaptureTime() {
        var body=report("first",10,"RUNNING");var first=service.record(body);
        assertFalse((boolean)first.get("repeated"));assertTrue((boolean)service.record(body).get("repeated"));
        var changed=body.deepCopy();((ObjectNode)changed.path("instances").get(0)).put("name","changed");assertThrows(BizException.class,()->service.record(changed));
        service.record(report("late",1,"EXITED"));
        assertEquals("RUNNING",service.list(null,1,20).getList().getFirst().get("runtime_state"));
        assertEquals(2,((List<?>)service.detail(instance(OLD)).get("observations")).size());
        assertEquals("UNATTRIBUTED",service.list(null,1,20).getList().getFirst().get("ownership"));
        assertEquals(0,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_binding",Integer.class));
        assertThrows(Exception.class,()->db.business().update("UPDATE compute_runtime_report SET source='changed'"));
        assertThrows(Exception.class,()->db.business().update("DELETE FROM compute_runtime_observation"));
        assertThrows(Exception.class,()->db.business().update("UPDATE compute_runtime_instance SET instance_key=?",NEW));
    }

    @Test void rebuildKeepsOriginalRevisionProjectAndOwnerWithoutChangingResourceLedgers() {
        var ledger=db.business().queryForList("SELECT * FROM gpu_group ORDER BY id");
        service.record(report("before",1,"RUNNING"));long old=instance(OLD);var oldBody=bindBody(old);service.bind(old,oldBody);
        assertFalse((boolean)service.detail(old).get("authorizesExecution"));
        service.bind(old,oldBody);assertEquals(1,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_binding",Integer.class));
        long binding=db.business().queryForObject("SELECT id FROM compute_runtime_binding WHERE instance_id=?",Long.class,old);
        service.record(report("rebuild-pending",2,"RUNNING","RUNNING"));long replacement=instance(NEW);
        var next=bindBody(replacement).put("replacesBindingId",binding);
        assertThrows(BizException.class,()->service.bind(replacement,next));
        service.record(report("rebuild-confirmed",3,"EXITED","RUNNING"));next.put("observationId",observation(replacement));
        service.bind(replacement,next);
        var rows=db.business().queryForList("SELECT * FROM compute_runtime_binding ORDER BY id");
        assertEquals(2,rows.size());assertNotNull(rows.get(0).get("ended_at"));assertNull(rows.get(1).get("ended_at"));
        assertEquals(binding,((Number)rows.get(1).get("replaces_binding_id")).longValue());
        assertEquals(rows.get(0).get("deployment_revision_id"),rows.get(1).get("deployment_revision_id"));
        assertEquals(rows.get(0).get("project_id"),rows.get(1).get("project_id"));assertEquals(rows.get(0).get("owner_employee_id"),rows.get(1).get("owner_employee_id"));
        assertEquals(ledger,db.business().queryForList("SELECT * FROM gpu_group ORDER BY id"));
        assertThrows(Exception.class,()->db.business().update("UPDATE compute_runtime_binding SET reason='rewritten' WHERE id=?",binding));
        assertThrows(Exception.class,()->db.business().update("UPDATE compute_runtime_binding SET ended_at=NULL WHERE id=?",binding));
        assertThrows(Exception.class,()->db.business().update("DELETE FROM compute_runtime_binding"));
        assertThrows(Exception.class,()->db.business().update("DELETE FROM resource_event WHERE source='COMPUTE_RUNTIME_IDENTITY'"));
    }

    @Test void refusesStaleUnknownAndForeignGpuAssociations() {
        service.record(report("running",1,"RUNNING"));long id=instance(OLD);var stale=bindBody(id);
        service.record(report("new",2,"RUNNING"));assertThrows(BizException.class,()->service.bind(id,stale));
        var foreign=report("foreign",3,"RUNNING");((ArrayNode)foreign.path("instances").get(0).path("gpuUuids")).removeAll().add("GPU-DEMO-7");service.record(foreign);
        assertThrows(BizException.class,()->service.bind(id,bindBody(id)));
        var unresolved=report("unknown",4,"RUNNING");((ObjectNode)unresolved.path("instances").get(0)).put("gpuIdentityComplete",false);service.record(unresolved);
        assertThrows(BizException.class,()->service.bind(id,bindBody(id)));
        var real=report("real-unregistered",5,"RUNNING").put("sourceKind","REAL");((ObjectNode)real.path("gpus").get(0)).put("uuid","GPU-REAL-UNREGISTERED");service.record(real);
        long realId=db.business().queryForObject("SELECT id FROM compute_runtime_instance WHERE source_kind='REAL'",Long.class);
        assertThrows(BizException.class,()->service.bind(realId,bindBody(realId)));
        assertEquals(0,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_binding",Integer.class));
        assertThrows(BizException.class,()->service.record(report("bad",6,"RUNNING").put("password","never-store")));
    }

    @Test void concurrentRepeatedReportCreatesOneInstanceObservationAndAudit() throws Exception {
        var command=report("concurrent",1,"RUNNING");var executor=Executors.newFixedThreadPool(2);
        try {var start=new CountDownLatch(1);var calls=new ArrayList<Future<Map<String,Object>>>();for(int i=0;i<2;i++)calls.add(executor.submit(()->{start.await();return service.record(command);}));start.countDown();for(var call:calls)call.get(20,TimeUnit.SECONDS);}
        finally {executor.shutdownNow();}
        assertEquals(1,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_report",Integer.class));
        assertEquals(1,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_observation",Integer.class));
        assertEquals(1,db.business().queryForObject("SELECT COUNT(*) FROM resource_event WHERE source='COMPUTE_RUNTIME_IDENTITY'",Integer.class));
    }

    @Test void reportAndBindingAuditFailuresRollBackAllWrites() {
        db.business().execute("CREATE TRIGGER runtime_test_audit_fail BEFORE INSERT ON resource_event FOR EACH ROW BEGIN IF NEW.source='COMPUTE_RUNTIME_IDENTITY' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test audit failure'; END IF; END");
        try {assertThrows(Exception.class,()->service.record(report("failed",1,"RUNNING")));}
        finally {db.business().execute("DROP TRIGGER runtime_test_audit_fail");}
        assertEquals(0,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_instance",Integer.class));
        service.record(report("ok",1,"RUNNING"));long id=instance(OLD);
        db.business().execute("CREATE TRIGGER runtime_test_binding_fail BEFORE INSERT ON resource_event FOR EACH ROW BEGIN IF NEW.event_type='RUNTIME_INSTANCE_BOUND' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test binding audit failure'; END IF; END");
        try {assertThrows(Exception.class,()->service.bind(id,bindBody(id)));}
        finally {db.business().execute("DROP TRIGGER runtime_test_binding_fail");}
        assertEquals(0,db.business().queryForObject("SELECT COUNT(*) FROM compute_runtime_binding",Integer.class));
    }

    @Test void confirmedExitClosesAssociationOnceAndNeverReleasesResources() {
        // V20 会按设计取消旧样例预留；这里固定关闭关联前后的账本快照，验证关闭动作本身不释放资源。
        var allocationBefore=db.business().queryForMap("SELECT status,closed_at,close_reason,activated_at FROM gpu_allocation WHERE id=1");
        var jobBefore=db.business().queryForMap("SELECT status,ended_at FROM compute_job WHERE id=1");
        service.record(report("before",1,"RUNNING"));long id=instance(OLD);service.bind(id,bindBody(id));
        long binding=db.business().queryForObject("SELECT id FROM compute_runtime_binding",Long.class);
        assertThrows(BizException.class,()->service.close(binding,json.createObjectNode().put("observationId",observation(id))));
        service.record(report("exit",2,"EXITED"));var body=json.createObjectNode().put("observationId",observation(id));service.close(binding,body);service.close(binding,body);
        assertNotNull(db.business().queryForMap("SELECT ended_at FROM compute_runtime_binding WHERE id=?",binding).get("ended_at"));
        assertEquals(allocationBefore,db.business().queryForMap("SELECT status,closed_at,close_reason,activated_at FROM gpu_allocation WHERE id=1"));
        assertEquals(jobBefore,db.business().queryForMap("SELECT status,ended_at FROM compute_job WHERE id=1"));
        assertEquals(3,db.business().queryForObject("SELECT COUNT(*) FROM hold_period WHERE ended_at IS NULL",Integer.class));
    }

    @Test void jobTraceIncludesOnlyStableRuntimeReferencesAndDatabaseRejectsForgedOwners() throws Exception {
        var payload=report("job",1,"RUNNING");((ArrayNode)payload.path("instances").get(0).path("gpuUuids")).removeAll();
        service.record(payload);long instance=instance(OLD);
        service.bind(instance,json.createObjectNode().put("observationId",observation(instance)).put("jobId",1).put("reason","Private operator verification note"));
        var trace=new ComputeTraceService(new ComputeDatabase.Store(db.business(),null)).request(1);
        String runtime=json.writeValueAsString(trace.get("runtimeBindings"));
        assertTrue(runtime.contains(OLD));assertFalse(runtime.contains("Private operator"));assertFalse(runtime.contains("old-container"));assertFalse(runtime.contains("owner_employee_id"));
        long project=ComputeReleaseBridge.insert(db.business(),"INSERT INTO project(project_code,name,owner_employee_id) VALUES('M08_OTHER','Other isolated project',1)");
        service.record(report("second",2,"RUNNING","RUNNING"));long second=instance(NEW);
        assertThrows(Exception.class,()->db.business().update("INSERT INTO compute_runtime_binding(instance_id,observation_id,node_id,job_id,project_id,owner_employee_id,actor,reason) VALUES(?,?,1,1,?,1,'test','forged')",second,observation(second),project));
    }
}
