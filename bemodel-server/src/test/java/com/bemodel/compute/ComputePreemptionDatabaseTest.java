package com.bemodel.compute;
import com.bemodel.common.BizException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="COMPUTE_ONTOLOGY_MYSQL_URL",matches="jdbc:mysql:.*")
@org.junit.jupiter.api.parallel.Execution(org.junit.jupiter.api.parallel.ExecutionMode.CONCURRENT)
class ComputePreemptionDatabaseTest {
 ComputeWorkflowDatabaseTest f;ComputeRecoverySpecService specs;long request;
 @BeforeEach void setup()throws Exception{f=new ComputeWorkflowDatabaseTest();f.setup();var provider=mock(ObjectProvider.class);when(provider.getIfAvailable()).thenReturn(f.sim);f.wf.preemption=new ComputePreemptionWorkflow(f.store,f.actions,f.projection,f.queue,f.json,provider);f.wf.preemption.decisions=f.reservations;f.wf.preemption.observationTtl=120;specs=new ComputeRecoverySpecService(f.store);
 }
 @AfterEach void cleanup()throws Exception{if(f!=null)f.cleanup();}
 long register(long vram){return ((Number)specs.register(2,f.json.createObjectNode().put("revisionId",2).put("vramBytesPerGpu",vram).put("gpuInterconnect","NONE").put("harnessTeamId",1).put("declaration","隔离演示：DEMO 团队承担 harness，资源由部署负责人显式声明")).get("id")).longValue();}
 long create(boolean declare){if(declare)register(1073741824);f.fresh();var b=f.json.createObjectNode().put("employeeId",1).put("projectId",1).put("taskTypeId",1).put("clientRequestKey",UUID.randomUUID().toString()).put("requestedGpuCount",2);b.putObject("requestedResourceSpec").put("memoryBytes",1073741824).put("vramBytesPerGpu",1073741824).put("gpuInterconnect","NONE");b.putObject("launchSpec").put("imageRef","demo/train");request=f.requests.submit(b).id();var proposal=f.json.createObjectNode().put("nodeKey","a800-demo").put("requestId",request);f.queue.enqueue(proposal);var r=f.reservations.reserve(proposal);assertEquals("RESERVED",r.outcome(),r.toString());return ((Number)f.wf.create(r.receipt().id()).get("id")).longValue();}
 Map<String,Object> detail(long id){return f.wf.detail(id);}String step(long id){return f.step(id);}
 void next(long id,String expected){f.wf.advance(id);assertEquals(expected,step(id),detail(id).toString());}
 void reach(long id,String goal){for(int i=0;i<24&&!goal.equals(step(id));i++){String old=step(id);f.wf.advance(id);if(old.equals(step(id)))fail("Unexpected wait: "+detail(id));}assertEquals(goal,step(id),detail(id).toString());}
 void scenario(long id,String mode){var w=detail(id);f.sim.scenario(f.json.createObjectNode().put("operationKey","workflow:"+id+":"+w.get("step")+":"+w.get("row_version")).put("mode",mode));}
 long lastAction(long id,String type){return f.j.queryForObject("SELECT id FROM execution_action WHERE workflow_run_id=? AND action_type=? ORDER BY id DESC LIMIT 1",Long.class,id,type);}
 void restored(long id){reach(id,"DONE");assertEquals("RESTORED",detail(id).get("recovery_state"));assertTrue(f.sim.state("a800-demo").path("deployments").path("2").path("acceptingTraffic").asBoolean());assertEquals(2,f.j.queryForObject("SELECT h.deployment_revision_id FROM gpu_group g JOIN hold_period h ON h.id=g.current_hold_id WHERE g.id=2 AND h.ended_at IS NULL",Long.class));if(detail(id).get("last_closure_decision_id")!=null){long d=((Number)detail(id).get("last_closure_decision_id")).longValue();assertEquals("RESTORE",f.j.queryForObject("SELECT outcome FROM decision WHERE id=?",String.class,d));assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM rule_check c JOIN rule_version v ON v.id=c.rule_version_id WHERE c.decision_id=? AND v.rule_code='R-06'",Integer.class,d));}}
 void requestStop(long id){reach(id,"RUNNING");f.wf.stop(id,false);reach(id,"RESTORE_CHECK");}

 @Test void normalRecoveryPinsActualRevisionAndDeclarationDespiteNewConfiguration(){long id=create(true);long spec=((Number)detail(id).get("restore_spec_id")).longValue();register(90L*1073741824);long newer=ComputeReleaseBridge.insert(f.j,"INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes) VALUES(2,2,'demo/new','[]','[]','{}',1024)");f.j.update("UPDATE deployment SET current_revision_id=? WHERE id=2",newer);
  assertThrows(Exception.class,()->f.j.update("UPDATE deployment_revision SET memory_bytes=1 WHERE id=2"));assertThrows(Exception.class,()->f.j.update("UPDATE deployment_recovery_spec SET vram_bytes_per_gpu=1 WHERE id=?",spec));requestStop(id);restored(id);assertEquals(spec,((Number)detail(id).get("restore_spec_id")).longValue());assertEquals(newer,f.j.queryForObject("SELECT current_revision_id FROM deployment WHERE id=2",Long.class));
  long job=((Number)detail(id).get("job_id")).longValue();assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM gpu_allocation WHERE job_id=?",Integer.class,job));f.wf.advance(id);assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'",Integer.class,id));
 }
 @Test void recoveryHistorySeparatesTrafficAndNotificationAndPinsTheExactHold(){
  long id=create(true);
  long firstRequest=request;
  long newer=ComputeReleaseBridge.insert(f.j,"""
          INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes)
          VALUES(2,2,'demo/new','[]','[]','{}',1024)
          """);
  f.j.update("UPDATE deployment SET current_revision_id=? WHERE id=2",newer);
  requestStop(id);
  reach(id,"RESTORED_NOTICE");
  scenario(id,"TIMEOUT");
  next(id,"RESTORED_NOTICE");

  var trace=new ComputeTraceService(f.store);
  var pending=f.json.valueToTree(trace.request(firstRequest)).path("recoveries").get(0);
  assertEquals("RESTORED_NOTICE",pending.path("step").asText());
  assertEquals("RESTORED",pending.path("recovery_state").asText());
  assertEquals("B",pending.path("group_code").asText());
  assertEquals(2,pending.path("original_deployment_id").asLong());
  assertEquals(2,pending.path("restore_revision_id").asLong());
  assertEquals(2,pending.path("restored_revision_id").asLong());
  for(int i=0;i<4;i++){
   var stage=pending.path("stages").get(i);
   assertEquals("SUCCEEDED",stage.path("status").asText(),pending.toString());
   assertTrue(stage.hasNonNull("occurred_at"),stage.toString());
  }
  assertEquals("UNKNOWN",pending.path("stages").get(4).path("status").asText());
  long exactHold=pending.path("restored_hold_id").asLong();
  assertTrue(exactHold>2);
  long notice=lastAction(id,"NOTIFY");

  restart();
  restored(id);
  f.actions.reconcile(notice);
  f.wf.advance(id);
  var completed=f.json.valueToTree(trace.request(firstRequest)).path("recoveries").get(0);
  assertEquals("SUCCEEDED",completed.path("stages").get(4).path("status").asText());
  assertEquals(exactHold,completed.path("restored_hold_id").asLong());
  assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM resource_event WHERE event_type='WORKFLOW_RESTORE_HOLD_ESTABLISHED'",Integer.class));
  assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM resource_event WHERE event_type='WORKFLOW_DEPLOYMENT_RESTORED'",Integer.class));

  long next=create(true);
  requestStop(next);
  restored(next);
  var history=f.json.valueToTree(trace.request(firstRequest));
  assertEquals(exactHold,history.path("recoveries").get(0).path("restored_hold_id").asLong());
  assertEquals(3,history.path("holds").size(),history.path("holds").toString());
 }

 @Test void missingRequirementsBlockBeforeReservation(){
  f.fresh();
  long candidate=enqueueNext(1024,2);
  var waiting=f.reservations.reserve(queueBody(candidate));
  assertEquals("WAITING",waiting.outcome());
  assertEquals("MISSING_RESTORE_REQUIREMENTS",waiting.reasonCode());
  assertNull(waiting.receipt());
  assertEquals(0,reservations(candidate));
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action",Integer.class));
 }
 @Test void failedNotificationCancelsWithoutDraining(){notifyFailure("FAILURE");}
 @Test void lostNotificationReceiptCancelsWithoutDraining(){notifyFailure("TIMEOUT");}
 void notifyFailure(String mode){long id=create(true);scenario(id,mode);next(id,"DONE");assertEquals("CANCELLED",f.allocation(id));assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='DRAIN'",Integer.class,id));assertTrue(f.sim.state("a800-demo").path("deployments").path("2").path("acceptingTraffic").asBoolean());}
 @Test void inflightWaitAndCancellationResumeTheOriginalDeployment(){long id=create(true);var body=f.json.createObjectNode();body.putArray("deployments").addObject().put("id",2).put("inFlightRequests",3);f.sim.configure("a800-demo",body);reach(id,"WAIT_INFLIGHT");f.wf.advance(id);assertEquals("WAIT_INFLIGHT",step(id));assertTrue(detail(id).get("last_error").toString().contains("WAIT_INFLIGHT"));f.wf.stop(id,true);restored(id);assertEquals("CANCELLED",f.allocation(id));assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='STOP'",Integer.class,id));}
 @Test void unknownStopCannotHandoverAndCancellationStillRestores(){long id=create(true);reach(id,"STOP");scenario(id,"TIMEOUT");next(id,"STOP");assertEquals("PENDING",f.allocation(id));assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM hold_period WHERE id=2 AND ended_at IS NULL",Integer.class));f.wf.stop(id,true);restored(id);assertEquals("CANCELLED",f.allocation(id));assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'",Integer.class,id));}
 @Test void handoverRollbackAndRestartDoNotDoubleActivate(){long id=create(true);reach(id,"HANDOVER");f.j.execute("CREATE TRIGGER test_b_handover BEFORE INSERT ON resource_event FOR EACH ROW BEGIN IF NEW.event_type='WORKFLOW_PREEMPTION_HANDOVER' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END");try{f.wf.advance(id);assertEquals("PENDING",f.allocation(id));assertEquals("HANDOVER",step(id));assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM hold_period WHERE id=2 AND ended_at IS NULL",Integer.class));}finally{f.j.execute("DROP TRIGGER test_b_handover");}
  var previous=f.wf.preemption;f.wf=new ComputeWorkflowService(f.store,f.actions,f.projection,f.json);f.wf.preemption=previous;f.j.update("UPDATE workflow_run SET lease_token='crashed',lease_until='2020-01-01' WHERE id=?",id);requestStop(id);restored(id);
 }
 @Test void failedTrainingStartKeepsResponsibilityThroughCompensation(){long id=create(true);reach(id,"START_JOB");scenario(id,"FAILURE");next(id,"STOP_JOB");assertEquals("OCCUPIED",f.allocation(id));assertEquals("OWED",detail(id).get("recovery_state"));restored(id);assertEquals("FAILED",f.j.queryForObject("SELECT b.status FROM compute_job b JOIN workflow_run w ON w.job_id=b.id WHERE w.id=?",String.class,id));}
 @Test void cancelDuringUnknownTrainingStartResolvesOriginalResult(){long id=create(true);reach(id,"START_JOB");scenario(id,"TIMEOUT");next(id,"START_JOB");f.wf.stop(id,true);assertEquals("OCCUPIED",f.allocation(id));restored(id);assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'",Integer.class,id));}
 @Test void failedTrainingStopDoesNotReleaseAndUsesExistingSafeRetry(){long id=create(true);reach(id,"RUNNING");f.wf.stop(id,false);reach(id,"STOP_JOB");scenario(id,"FAIL_THEN_SUCCESS");next(id,"STOP_JOB");assertEquals("OCCUPIED",f.allocation(id));assertTrue(detail(id).get("last_error")==null||detail(id).get("last_error").toString().contains("STOP"));f.actions.retry(lastAction(id,"STOP_JOB"),"核对模拟STOP_JOB回执后重试",1);restored(id);}
 @Test void restorationWaitsForCapacityAndWholeGroupHealth(){long id=create(true);requestStop(id);long capacity=f.j.queryForObject("SELECT memory_capacity_bytes FROM compute_node WHERE id=1",Long.class);f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",42L*1073741824);next(id,"RESTORE_CHECK");assertEquals("WAITING",detail(id).get("recovery_state"));assertEquals("RELEASED",f.allocation(id));assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='RESTORE'",Integer.class,id));f.j.update("UPDATE compute_node SET memory_capacity_bytes=? WHERE id=1",capacity);var p=f.json.createObjectNode();p.putArray("gpus").addObject().put("id",5).put("healthy",false);f.sim.configure("a800-demo",p);next(id,"RESTORE_CHECK");p.withArray("gpus").removeAll().addObject().put("id",5).put("healthy",true);f.sim.configure("a800-demo",p);restored(id);}
 @Test void restoreFailureKeepsItsCapacityReservationAndCanBeRetried() throws Exception {
  long id=create(true);
  requestStop(id);
  reach(id,"RESTORE");
  scenario(id,"FAIL_THEN_SUCCESS");
  next(id,"RESTORE");
  assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE workflow_id=?",Integer.class,id));
  long actionId=lastAction(id,"RESTORE");
  var runtime=new ComputeRuntimeSettings("SIMULATION","a800-demo","test",false,false);
  var resumedActions=new ComputeActionService(f.store,f.json,List.of(new ComputeSimulatorExecutor(f.sim,runtime)),30);
  String reason="已核对失败回执与预留";
  try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
   var first=pool.submit(()->f.actions.retry(actionId,reason,1));
   var second=pool.submit(()->resumedActions.retry(actionId,reason,1));
   first.get();
   second.get();
  }
  var action=resumedActions.retry(actionId,reason,1);
  assertEquals("SUCCEEDED",action.status());
  assertEquals(2,action.attemptCount());
  var operation=f.sim.operation(action.operationKey());
  assertEquals(2,((Number)operation.get("send_count")).intValue());
  assertEquals(1,((Number)operation.get("effect_count")).intValue());
  assertEquals(1,resumedActions.detail(actionId).manualRetries().size());
  assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE workflow_id=?",Integer.class,id));
  restart();
  restored(id);
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE workflow_id=?",Integer.class,id));
 }
 @Test void unhealthyRestoredDeploymentNeverReceivesTraffic(){long id=create(true);requestStop(id);reach(id,"HEALTH_CHECK");var p=f.json.createObjectNode();p.putArray("deployments").addObject().put("id",2).put("healthy",false);f.sim.configure("a800-demo",p);next(id,"HEALTH_CHECK");assertFalse(f.sim.state("a800-demo").path("deployments").path("2").path("acceptingTraffic").asBoolean());p.withArray("deployments").removeAll().addObject().put("id",2).put("healthy",true);f.sim.configure("a800-demo",p);f.actions.retry(lastAction(id,"HEALTH_CHECK"),"核对模拟HEALTH_CHECK回执后重试",1);restored(id);}
 long enqueueNext(long memory,int gpus){
  return submitQueued(memory,gpus,1073741824);
 }
 long submitQueued(long memory,int gpus,long vram){
  var body=f.json.createObjectNode().put("employeeId",1).put("projectId",1).put("taskTypeId",1)
          .put("clientRequestKey",UUID.randomUUID().toString()).put("requestedGpuCount",gpus);
  body.putObject("requestedResourceSpec").put("memoryBytes",memory).put("vramBytesPerGpu",vram).put("gpuInterconnect","NONE");
  body.putObject("launchSpec").put("imageRef","demo/next");
  long candidate=f.requests.submit(body).id();
  f.queue.enqueue(queueBody(candidate));
  return candidate;
 }
 com.fasterxml.jackson.databind.node.ObjectNode queueBody(long id){
  return f.json.createObjectNode().put("nodeKey","a800-demo").put("requestId",id);
 }
 long successor(long id){
  return f.j.queryForObject("SELECT id FROM workflow_run WHERE continuation_of_workflow_id=?",Long.class,id);
 }
 int reservations(long requestId){
  return f.j.queryForObject("SELECT COUNT(*) FROM compute_reservation_receipt WHERE request_id=?",Integer.class,requestId);
 }
 com.fasterxml.jackson.databind.JsonNode closure(long id){
  return f.json.valueToTree(detail(id).get("closure"));
 }
 void restart(){
  var preemption=f.wf.preemption;
  f.wf=new ComputeWorkflowService(f.store,f.actions,f.projection,f.json);
  f.wf.preemption=preemption;
 }

 @Test void nextTrainingUsesFormalReservationAndRestoresFirstPinnedRevision(){
  long first=create(true);
  reach(first,"RUNNING");
  long candidate=enqueueNext(1024,2);
  assertEquals("GROUP_RECOVERY_OWED",f.reservations.reserve(queueBody(candidate)).reasonCode());
  requestStop(first);
  next(first,"DONE");
  long second=successor(first);
  assertEquals("HANDOFF",closure(first).path("outcome").asText());
  assertEquals("DEFER_RESTORE",closure(first).path("reason_code").asText());
  assertEquals(candidate,closure(first).path("next_request_id").asLong());
  assertEquals(second,closure(first).path("next_workflow_id").asLong());
  assertEquals("TRANSFERRED",detail(first).get("recovery_state"));
  assertEquals("OWED",detail(second).get("recovery_state"));
  assertEquals("PENDING",f.allocation(second));
  for(String key:List.of("original_deployment_id","original_hold_id","restore_revision_id","restore_spec_id"))
   assertEquals(detail(first).get(key),detail(second).get(key));
  long newer=ComputeReleaseBridge.insert(f.j,"INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes) VALUES(2,2,'demo/new','[]','[]','{}',1024)");
  f.j.update("UPDATE deployment SET current_revision_id=? WHERE id=2",newer);
  register(90L*1073741824);
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=?",Integer.class,second));
  assertEquals(second,((Number)f.wf.create(f.reservations.reserve(queueBody(candidate)).receipt().id()).get("id")).longValue());
  restart();
  requestStop(second);
  restored(second);
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type IN ('DRAIN','STOP')",Integer.class,second));
  assertEquals(1,reservations(candidate));
 }
 @ParameterizedTest
 @CsvSource({"3,4", "4,3"})
 void aGroupTransfersBetweenTrainingSizesAndRestoresPinnedRevision(int firstSize,int secondSize){
  f.fresh();
  long firstRequest=enqueueNext(1024,firstSize);
  var waiting=f.reservations.reserve(queueBody(firstRequest));
  assertEquals("MISSING_RESTORE_REQUIREMENTS",waiting.reasonCode());
  assertNull(waiting.receipt());
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action",Integer.class));

  long spec=registerA(1L<<30);
  var reserved=f.reservations.reserve(queueBody(firstRequest));
  assertEquals("RESERVED",reserved.outcome(),reserved.toString());
  long first=((Number)f.wf.create(reserved.receipt().id()).get("id")).longValue();
  assertEquals("A",detail(first).get("group_code"));
  assertEquals("PENDING",f.allocation(first));
  assertEquals(1L,aGroupHold());
  reach(first,"HANDOVER");
  assertEquals(1L,aGroupHold());
  assertFalse(f.sim.state("a800-demo").path("deployments").path("1").path("running").asBoolean());
  reach(first,"RUNNING");
  assertAGroupTraining(first,firstSize);
  assertTrue(f.j.queryForObject("""
          SELECT h.ended_at=a.activated_at
          FROM hold_period h JOIN gpu_allocation a ON a.job_id=(SELECT job_id FROM workflow_run WHERE id=?)
          WHERE h.id=1
          """,Boolean.class,first));

  long candidate=enqueueNext(1024,secondSize);
  assertEquals("GROUP_RECOVERY_OWED",f.reservations.reserve(queueBody(candidate)).reasonCode());
  requestStop(first);
  next(first,"DONE");
  assertEquals("HANDOFF",closure(first).path("outcome").asText());
  long second=successor(first);
  assertEquals(candidate,closure(first).path("next_request_id").asLong());
  assertEquals("TRANSFERRED",detail(first).get("recovery_state"));
  for(String key:List.of("original_deployment_id","original_hold_id","restore_revision_id","restore_spec_id"))
   assertEquals(detail(first).get(key),detail(second).get(key));
  assertEquals(spec,((Number)detail(second).get("restore_spec_id")).longValue());
  assertEquals("PENDING",f.allocation(second));
  assertEquals(1,reservations(candidate));

  long newer=ComputeReleaseBridge.insert(f.j,"""
          INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes)
          VALUES(1,2,'demo/model-a-new','[]','[]','{}',1024)
          """);
  f.j.update("UPDATE deployment SET current_revision_id=? WHERE id=1",newer);
  registerA(90L<<30);
  restart();
  reach(second,"RUNNING");
  assertAGroupTraining(second,secondSize);
  assertEquals(0,f.j.queryForObject("""
          SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type IN ('NOTIFY','DRAIN','STOP')
          """,Integer.class,second));
  requestStop(second);
  reach(second,"HEALTH_CHECK");
  var deployment=f.sim.state("a800-demo").path("deployments").path("1");
  assertEquals(1,deployment.path("revisionId").asLong());
  assertEquals(4,deployment.path("gpuIds").size());
  assertFalse(deployment.path("acceptingTraffic").asBoolean());
  next(second,"RESUME_TRAFFIC");
  assertFalse(f.sim.state("a800-demo").path("deployments").path("1").path("acceptingTraffic").asBoolean());
  reach(second,"DONE");
  assertTrue(f.sim.state("a800-demo").path("deployments").path("1").path("acceptingTraffic").asBoolean());
  assertEquals("RESTORED",detail(second).get("recovery_state"));
  assertEquals("RESTORE",closure(second).path("outcome").asText());
  assertEquals(1L,f.j.queryForObject("SELECT deployment_revision_id FROM hold_period WHERE id=?",Long.class,aGroupHold()));
  assertEquals(newer,f.j.queryForObject("SELECT current_revision_id FROM deployment WHERE id=1",Long.class));
 }

 @Test void aGroupWaitsForCapacityAndTheFourthCardAfterThreeCardTraining(){
  registerA(1L<<30);
  f.fresh();
  long candidate=enqueueNext(1024,3);
  var reserved=f.reservations.reserve(queueBody(candidate));
  assertEquals("RESERVED",reserved.outcome(),reserved.toString());
  long id=((Number)f.wf.create(reserved.receipt().id()).get("id")).longValue();
  requestStop(id);
  long capacity=f.j.queryForObject("SELECT memory_capacity_bytes FROM compute_node WHERE id=1",Long.class);
  f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",40L<<30);
  next(id,"RESTORE_CHECK");
  assertEquals("WAITING",detail(id).get("recovery_state"));
  assertEquals("WAIT_RESOURCE",closure(id).path("outcome").asText());
  assertEquals("RECOVERY_NO_CAPACITY",closure(id).path("reason_code").asText());
  long capacityDecision=closure(id).path("id").asLong();

  f.j.update("UPDATE compute_node SET memory_capacity_bytes=? WHERE id=1",capacity);
  var state=f.json.createObjectNode();
  state.putArray("gpus").addObject().put("id",4).put("healthy",false);
  f.sim.configure("a800-demo",state);
  next(id,"RESTORE_CHECK");
  assertEquals("WAIT_RESOURCE",closure(id).path("outcome").asText());
  assertEquals("RECOVERY_UNHEALTHY",closure(id).path("reason_code").asText());
  assertEquals(capacityDecision,closure(id).path("supersedes_decision_id").asLong());
  assertEquals("RELEASED",f.allocation(id));
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='RESTORE'",Integer.class,id));
  state.withArray("gpus").removeAll().addObject().put("id",4).put("healthy",true);
  f.sim.configure("a800-demo",state);
  reach(id,"DONE");
  assertEquals("RESTORED",detail(id).get("recovery_state"));
 }


 @Test void singleCardWaitsForBReservationAndRunningTrainingThenReturnsToFlex(){
  long flex=startFlexBlocker();
  register(1L<<30);
  long firstRequest=enqueueNext(1024,1);
  assertEquals("B",f.queue.detail(firstRequest).targetGroupCode());
  var reserved=f.reservations.reserve(queueBody(firstRequest));
  assertEquals("RESERVED",reserved.outcome(),reserved.toString());
  assertEquals(2L,reserved.receipt().groupId());
  assertEquals(List.of(5L),allocationCards(reserved.receipt().allocationId()));

  long queued=enqueueNext(1024,1);
  var pendingWait=f.reservations.reserve(queueBody(queued));
  assertEquals("WAITING",pendingWait.outcome());
  assertEquals("QUEUE_CONFLICT",pendingWait.reasonCode());
  assertEquals("B",pendingWait.queue().targetGroupCode());
  assertNull(pendingWait.receipt());

  long first=((Number)f.wf.create(reserved.receipt().id()).get("id")).longValue();
  assertEquals("NOTIFY",step(first));
  assertEquals(2L,f.j.queryForObject("SELECT current_hold_id FROM gpu_group WHERE id=2",Long.class));
  next(first,"DRAIN");
  assertTrue(f.sim.state("a800-demo").path("deployments").path("2").path("acceptingTraffic").asBoolean());
  next(first,"WAIT_INFLIGHT");
  assertFalse(f.sim.state("a800-demo").path("deployments").path("2").path("acceptingTraffic").asBoolean());
  reach(first,"HANDOVER");
  assertEquals(2L,f.j.queryForObject("SELECT current_hold_id FROM gpu_group WHERE id=2",Long.class));
  assertFalse(f.sim.state("a800-demo").path("deployments").path("2").path("running").asBoolean());
  reach(first,"RUNNING");
  assertBTraining(first,List.of(5L));

  var runningWait=f.reservations.reserve(queueBody(queued));
  assertEquals("GROUP_RECOVERY_OWED",runningWait.reasonCode());
  assertEquals("B",runningWait.queue().targetGroupCode());
  assertEquals(0,reservations(queued));

  f.close(flex);
  f.fresh();
  f.queue.reevaluate("a800-demo");
  assertEquals("FLEX",f.queue.detail(queued).targetGroupCode());
  var rerouted=f.reservations.reserve(queueBody(queued));
  assertEquals("RESERVED",rerouted.outcome(),rerouted.toString());
  assertEquals(4L,rerouted.receipt().groupId());
  long flexSuccessor=((Number)f.wf.create(rerouted.receipt().id()).get("id")).longValue();
  assertEquals("HANDOVER",step(flexSuccessor));
  assertNull(detail(flexSuccessor).get("original_deployment_id"));
  assertBTraining(first,List.of(5L));
  requestStop(first);
  restored(first);
  f.close(flexSuccessor);
 }

 @Test void unhealthyFlexFallsBackToBAndSkipsACardWithInsufficientVram(){
  setGpuHealth(8,false);
  f.j.update("UPDATE gpu_device SET vram_bytes=? WHERE id=5",32L<<30);
  long candidate=submitQueued(1024,1,64L<<30);
  var missing=f.reservations.reserve(queueBody(candidate));
  assertEquals("MISSING_RESTORE_REQUIREMENTS",missing.reasonCode());
  assertEquals("B",missing.queue().targetGroupCode());
  assertNull(missing.receipt());
  assertEquals(0,reservations(candidate));
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM compute_job WHERE request_id=?",Integer.class,candidate));

  register(64L<<30);
  var insufficient=f.reservations.reserve(queueBody(candidate));
  assertEquals("RESTORE_VRAM_INSUFFICIENT",insufficient.reasonCode());
  assertNull(insufficient.receipt());
  register(1L<<30);
  var reserved=f.reservations.reserve(queueBody(candidate));
  assertEquals("RESERVED",reserved.outcome(),reserved.toString());
  assertEquals(List.of(6L),allocationCards(reserved.receipt().allocationId()));
  long workflow=((Number)f.wf.create(reserved.receipt().id()).get("id")).longValue();
  reach(workflow,"RUNNING");
  assertBTraining(workflow,List.of(6L));
  requestStop(workflow);
  restored(workflow);
 }

 @ParameterizedTest
 @ValueSource(ints={1,2})
 void singleCardBHandsOffToTheSameGroupAndRestoresBothCards(int nextSize){
  long flex=startFlexBlocker();
  long spec=register(1L<<30);
  long first=createFromReservation(enqueueNext(1024,1));
  reach(first,"RUNNING");
  assertBTraining(first,List.of(5L));
  long candidate=enqueueNext(1024,nextSize);
  assertEquals("B",f.queue.detail(candidate).targetGroupCode());
  assertEquals("GROUP_RECOVERY_OWED",f.reservations.reserve(queueBody(candidate)).reasonCode());

  requestStop(first);
  next(first,"DONE");
  assertEquals("HANDOFF",closure(first).path("outcome").asText());
  assertEquals(candidate,closure(first).path("next_request_id").asLong());
  long second=successor(first);
  assertEquals(first,((Number)detail(second).get("continuation_of_workflow_id")).longValue());
  assertEquals(spec,((Number)detail(second).get("restore_spec_id")).longValue());
  assertEquals(1,reservations(candidate));
  var receipt=f.reservations.reserve(queueBody(candidate)).receipt();
  assertEquals(2L,receipt.restoreRevisionId());
  assertEquals(second,((Number)f.wf.create(receipt.id()).get("id")).longValue());
  var used=nextSize==1?List.of(5L):List.of(5L,6L);
  assertEquals(used,allocationCards(receipt.allocationId()));
  assertEquals("PENDING",f.allocation(second));

  long newer=ComputeReleaseBridge.insert(f.j,"""
          INSERT INTO deployment_revision(deployment_id,version,image_ref,command_args,mounts,health_check,memory_bytes)
          VALUES(2,2,'demo/model-b-new','[]','[]','{}',1024)
          """);
  f.j.update("UPDATE deployment SET current_revision_id=? WHERE id=2",newer);
  restart();
  reach(second,"RUNNING");
  assertBTraining(second,used);
  assertEquals(0,f.j.queryForObject("""
          SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type IN ('NOTIFY','DRAIN','STOP')
          """,Integer.class,second));

  requestStop(second);
  long badCard=nextSize==1?6:5;
  setGpuHealth(badCard,false);
  next(second,"RESTORE_CHECK");
  assertEquals("RECOVERY_UNHEALTHY",closure(second).path("reason_code").asText());
  assertEquals("WAITING",detail(second).get("recovery_state"));
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='RESTORE'",Integer.class,second));

  setGpuHealth(badCard,true);
  reach(second,"HEALTH_CHECK");
  var model=f.sim.state("a800-demo").path("deployments").path("2");
  assertEquals(2L,model.path("revisionId").asLong());
  assertEquals(Set.of(5L,6L),gpuIds(model));
  assertFalse(model.path("acceptingTraffic").asBoolean());
  restored(second);
  assertEquals(newer,f.j.queryForObject("SELECT current_revision_id FROM deployment WHERE id=2",Long.class));
  f.close(flex);
 }

 @Test void closureReevaluatesASingleCardHeadWhenFlexBecomesAvailable(){
  long flex=startFlexBlocker();
  register(1L<<30);
  long first=createFromReservation(enqueueNext(1024,1));
  reach(first,"RUNNING");
  long candidate=enqueueNext(1024,1);
  assertEquals("B",f.queue.detail(candidate).targetGroupCode());
  requestStop(first);
  f.close(flex);
  next(first,"RESTORE");
  assertEquals("RESTORE",closure(first).path("outcome").asText());
  assertEquals("TARGET_CHANGED",closure(first).path("queue_reason_code").asText());
  assertEquals("FLEX",f.queue.detail(candidate).targetGroupCode());
  assertEquals(0,reservations(candidate));
  restored(first);
 }

 private long startFlexBlocker(){
  long flex=f.create();
  assertEquals("FLEX",detail(flex).get("group_code"));
  assertEquals("HANDOVER",step(flex));
  assertNull(detail(flex).get("original_deployment_id"));
  reach(flex,"RUNNING");
  return flex;
 }

 private long createFromReservation(long candidate){
  var reserved=f.reservations.reserve(queueBody(candidate));
  assertEquals("RESERVED",reserved.outcome(),reserved.toString());
  return ((Number)f.wf.create(reserved.receipt().id()).get("id")).longValue();
 }

 private List<Long> allocationCards(long allocation){
  return f.j.queryForList("SELECT gpu_id FROM allocation_gpu WHERE allocation_id=? ORDER BY gpu_id",Long.class,allocation);
 }

 private void assertBTraining(long workflow,List<Long> used){
  long job=((Number)detail(workflow).get("job_id")).longValue();
  assertEquals("OCCUPIED",f.allocation(workflow));
  long allocation=f.j.queryForObject("SELECT id FROM gpu_allocation WHERE job_id=?",Long.class,job);
  assertEquals(used,allocationCards(allocation));
  var group=new ComputeGroupQuery(f.store).groups("a800-demo",java.time.Instant.now()).stream()
          .filter(g->"B".equals(g.code())).findFirst().orElseThrow();
  assertEquals(new ComputeGroupQuery.Holder("ALLOCATION",allocation,null),group.holder());
  assertFalse(group.directlyAllocatable());
  var simulated=f.sim.state("a800-demo");
  assertEquals(new HashSet<>(used),gpuIds(simulated.path("jobs").path(Long.toString(job))));
  if(used.size()==1){
   long retained=used.getFirst()==5?6:5;
   assertEquals(List.of("GPU-DEMO-"+(retained-1)),group.holderUsage().retainedGpuUuids());
   assertTrue(simulated.path("gpus").path(Long.toString(retained)).path("owner").isNull());
  }
 }

 private Set<Long> gpuIds(com.fasterxml.jackson.databind.JsonNode resource){
  var ids=new HashSet<Long>();
  resource.path("gpuIds").forEach(gpu->ids.add(gpu.asLong()));
  return ids;
 }

 private void setGpuHealth(long card,boolean healthy){
  var patch=f.json.createObjectNode();
  patch.putArray("gpus").addObject().put("id",card).put("healthy",healthy);
  f.sim.configure("a800-demo",patch);
  f.fresh();
 }

 private long registerA(long vram){
  var body=f.json.createObjectNode().put("revisionId",1).put("vramBytesPerGpu",vram)
          .put("gpuInterconnect","NONE").put("harnessTeamId",1).put("declaration","Isolated model A recovery fixture");
  return ((Number)specs.register(1,body).get("id")).longValue();
 }

 private Long aGroupHold(){
  return f.j.queryForObject("SELECT current_hold_id FROM gpu_group WHERE id=1",Long.class);
 }

 private void assertAGroupTraining(long workflow,int size){
  long job=((Number)detail(workflow).get("job_id")).longValue();
  assertEquals("OCCUPIED",f.allocation(workflow));
  assertEquals(aGroupHold(),f.j.queryForObject("""
          SELECT h.id FROM hold_period h JOIN gpu_allocation a ON a.id=h.allocation_id
          WHERE a.job_id=? AND h.group_id=1 AND h.ended_at IS NULL
          """,Long.class,job));
  var gpus=f.j.queryForList("""
          SELECT ag.gpu_id FROM allocation_gpu ag JOIN gpu_allocation a ON a.id=ag.allocation_id
          WHERE a.job_id=? ORDER BY ag.gpu_id
          """,Long.class,job);
  assertEquals(List.of(1L,2L,3L,4L).subList(0,size),gpus);
  var runtime=f.sim.state("a800-demo");
  var simulatedGpus=new ArrayList<Long>();
  for(var gpu:runtime.path("jobs").path(Long.toString(job)).path("gpuIds"))simulatedGpus.add(gpu.asLong());
  assertEquals(gpus,simulatedGpus);
  if(size==3)assertTrue(runtime.path("gpus").path("4").path("owner").isNull());
 }

 @Test void infeasibleHeadDoesNotLetLaterBRequestJumpTheQueue(){
  long first=create(true);requestStop(first);
  long head=enqueueNext(1L<<40,2),later=enqueueNext(1024,2);
  next(first,"RESTORE");
  assertEquals("RESTORE",closure(first).path("outcome").asText());
  assertEquals(head,closure(first).path("queue_head_request_id").asLong());
  assertEquals("QUEUE_NO_CAPACITY",closure(first).path("queue_head_reason_code").asText());
  assertEquals(0,reservations(head));
  assertEquals(0,reservations(later));
  assertTrue(f.queue.detail(head).head());
  restored(first);
 }
 @Test void refreshedTargetAndUnknownTargetDoNotDeferRecovery(){
  long first=create(true);requestStop(first);
  long retargeted=enqueueNext(1024,4);
  // Model a stale B target from an earlier selection. Recheck uses the effective four-card spec.
  f.j.update("UPDATE compute_queue SET target_group_id=2 WHERE request_id=?",retargeted);
  long unknown=enqueueNext(1024,5);
  next(first,"RESTORE");
  assertEquals("TARGET_CHANGED",closure(first).path("queue_reason_code").asText());
  assertEquals("A",f.queue.detail(retargeted).targetGroupCode());
  assertNull(f.queue.detail(unknown).targetGroupId());
  assertEquals(0,reservations(retargeted));
  assertEquals(0,reservations(unknown));
  restored(first);
 }
 @Test void cancelledQueueHeadIsRemovedBeforeChoosingNext(){
  long first=create(true);requestStop(first);
  long cancelled=enqueueNext(1024,2),candidate=enqueueNext(1024,2);
  assertTrue(f.queue.detail(cancelled).head());
  f.requests.cancel(cancelled);
  next(first,"DONE");
  assertEquals(candidate,closure(first).path("next_request_id").asLong());
  assertEquals(0,reservations(cancelled));
  restoredAfterCancellation(successor(first));
 }
 void restoredAfterCancellation(long successor){
  f.wf.stop(successor,true);
  next(successor,"RESTORE_CHECK");
  assertEquals("CANCELLED",f.allocation(successor));
  assertEquals("OWED",detail(successor).get("recovery_state"));
  assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=?",Integer.class,successor));
  restored(successor);
 }
 @Test void handoffWriteFailureRollsBackAndConcurrentAdvancesCreateOneSuccessor()throws Exception{
  long first=create(true);requestStop(first);
  long candidate=enqueueNext(1024,2),later=enqueueNext(1024,2);
  f.j.execute("CREATE TRIGGER test_closure BEFORE INSERT ON resource_event FOR EACH ROW BEGIN IF NEW.event_type='WORKFLOW_CLOSURE_CHECK' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END");
  try{
   next(first,"RESTORE_CHECK");
   assertEquals(0,reservations(candidate));
   assertNull(detail(first).get("last_closure_decision_id"));
   assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM workflow_run WHERE continuation_of_workflow_id=?",Integer.class,first));
   assertNull(f.j.queryForObject("SELECT pending_allocation_id FROM gpu_group WHERE id=2",Long.class));
  }finally{f.j.execute("DROP TRIGGER test_closure");}
  restart();
  try(var threads=java.util.concurrent.Executors.newFixedThreadPool(3)){
   var a=threads.submit(()->f.wf.advance(first));
   var b=threads.submit(()->f.wf.advance(first));
   var c=threads.submit(()->f.reservations.reserve(queueBody(later)));
   a.get();b.get();assertEquals("WAITING",c.get().outcome());
  }
  assertEquals("DONE",step(first));
  assertEquals(1,reservations(candidate));
  assertEquals(0,reservations(later));
  long second=successor(first);
  assertEquals("PENDING",f.allocation(second));
  f.wf.advance(first);
  assertEquals(1,reservations(candidate));
  f.requests.cancel(later);
  restoredAfterCancellation(second);
 }
 @Test void failedContinuationStartAndUnknownStopKeepRecoveryOwed(){
  long first=create(true);requestStop(first);enqueueNext(1024,2);next(first,"DONE");
  long second=successor(first);
  reach(second,"START_JOB");
  scenario(second,"FAILURE");next(second,"STOP_JOB");
  scenario(second,"TIMEOUT");next(second,"STOP_JOB");
  assertEquals("OCCUPIED",f.allocation(second));
  assertEquals("OWED",detail(second).get("recovery_state"));
  restart();
  restored(second);
  assertEquals("RELEASED",f.allocation(second));
  assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'",Integer.class,second));
 }
 @Test void resourceWaitCanChooseAnEligibleHeadOnReevaluation(){
  long first=create(true);requestStop(first);
  long capacity=f.j.queryForObject("SELECT memory_capacity_bytes FROM compute_node WHERE id=1",Long.class);
  f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",42L<<30);
  long candidate=enqueueNext(70L<<30,2);
  next(first,"RESTORE_CHECK");
  assertEquals("WAIT_RESOURCE",closure(first).path("outcome").asText());
  assertEquals("RECOVERY_NO_CAPACITY",closure(first).path("reason_code").asText());
  assertEquals("QUEUE_NO_CAPACITY",closure(first).path("queue_head_reason_code").asText());
  long waitingDecision=closure(first).path("id").asLong();
  f.j.update("UPDATE compute_node SET memory_capacity_bytes=? WHERE id=1",capacity);
  next(first,"DONE");
  assertEquals(waitingDecision,closure(first).path("supersedes_decision_id").asLong());
  assertEquals(candidate,closure(first).path("next_request_id").asLong());
  restoredAfterCancellation(successor(first));
 }
 @ParameterizedTest
 @ValueSource(booleans={true,false})
 void schedulerReevaluatesWaitingRecoveryAtItsDueTime(boolean canHandoff) throws Exception {
  long first=create(true);
  reach(first,"RUNNING");
  long candidate=enqueueNext(70L<<30,2);
  requestStop(first);
  long capacity=f.j.queryForObject("SELECT memory_capacity_bytes FROM compute_node WHERE id=1",Long.class);
  f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",42L<<30);

  next(first,"RESTORE_CHECK");
  var waiting=detail(first);
  assertEquals("WAITING",waiting.get("recovery_state"));
  assertEquals("RELEASED",f.allocation(first));
  assertTrue(waiting.get("last_error").toString().contains("RECOVERY_NO_CAPACITY"));
  assertTrue(((LocalDateTime)waiting.get("next_run_at")).isAfter(LocalDateTime.now(ZoneOffset.UTC)));
  assertEquals("WAIT_RESOURCE",closure(first).path("outcome").asText());
  assertEquals("QUEUE_NO_CAPACITY",closure(first).path("queue_head_reason_code").asText());
  long waitingDecision=closure(first).path("id").asLong();

  restart();
  var scheduler=new ComputeWorkflowScheduler(f.store,f.wf,true);
  if(canHandoff){
   f.j.update("UPDATE compute_node SET memory_capacity_bytes=? WHERE id=1",capacity);
  }else{
   // Enough memory for model B, but still below what the queued training needs.
   f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",64L<<30);
  }
  scheduler.poll();
  assertEquals(waitingDecision,closure(first).path("id").asLong(),"Future next_run_at must defer the decision");
  String expected=canHandoff?"DONE":"RESTORE";
  try(var timer=Executors.newSingleThreadScheduledExecutor()){
   var task=timer.scheduleWithFixedDelay(scheduler::poll,0,50,TimeUnit.MILLISECONDS);
   long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(18);
   while(!expected.equals(step(first)) && System.nanoTime()<deadline)Thread.sleep(50);
   task.cancel(false);
   assertEquals(expected,step(first),detail(first).toString());
  }
  assertEquals(waitingDecision,closure(first).path("supersedes_decision_id").asLong());
  if(canHandoff){
   assertEquals("HANDOFF",closure(first).path("outcome").asText());
   assertEquals("TRANSFERRED",detail(first).get("recovery_state"));
   assertEquals(candidate,closure(first).path("next_request_id").asLong());
   assertEquals(1,reservations(candidate));
   assertEquals("PENDING",f.allocation(successor(first)));
  }else{
   assertEquals("RESTORE",closure(first).path("outcome").asText());
   assertEquals("QUEUE_NO_CAPACITY",closure(first).path("queue_head_reason_code").asText());
   assertEquals(0,reservations(candidate));
   restored(first);
  }
 }

 @Test void concurrentAdvanceAndDuplicateReceiptDoNotRepeatHandoverOrStart()throws Exception{long id=create(true);reach(id,"HANDOVER");try(var threads=java.util.concurrent.Executors.newFixedThreadPool(2)){var a=threads.submit(()->f.wf.advance(id));var b=threads.submit(()->f.wf.advance(id));a.get();b.get();}reach(id,"RUNNING");long start=lastAction(id,"START_JOB");f.actions.reconcile(start);f.actions.reconcile(start);assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM hold_period h JOIN gpu_allocation a ON a.id=h.allocation_id JOIN workflow_run w ON w.job_id=a.job_id WHERE w.id=?",Integer.class,id));assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='START_JOB'",Integer.class,id));requestStop(id);restored(id);}
 @Test void restorationCapacityReservationIsCountedByOtherGroupRequests(){long id=create(true);requestStop(id);reach(id,"RESTORE");var body=f.json.createObjectNode().put("employeeId",1).put("projectId",1).put("taskTypeId",1).put("clientRequestKey",UUID.randomUUID().toString()).put("requestedGpuCount",1);body.putObject("requestedResourceSpec").put("memoryBytes",70L*1073741824).put("vramBytesPerGpu",1073741824).put("gpuInterconnect","NONE");body.putObject("launchSpec").put("imageRef","demo/cross-group");long candidate=f.requests.submit(body).id();f.sim.observe("a800-demo",f.json.createObjectNode().put("validForSeconds",120));var proposal=f.json.createObjectNode().put("nodeKey","a800-demo").put("requestId",candidate);f.queue.enqueue(proposal);var r=f.reservations.reserve(proposal);assertEquals("WAITING",r.outcome(),r.toString());assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE workflow_id=?",Integer.class,id));restored(id);}
 @Test void newHealthOrCapacityFailureAfterRestoreReservationPreventsDispatch(){long id=create(true);requestStop(id);reach(id,"RESTORE");long capacity=f.j.queryForObject("SELECT memory_capacity_bytes FROM compute_node WHERE id=1",Long.class);f.j.update("UPDATE compute_node SET memory_capacity_bytes=memory_reserved_bytes+? WHERE id=1",42L*1073741824);next(id,"RESTORE");assertTrue(detail(id).get("last_error").toString().contains("WAIT_RESTORE_RESOURCES"));f.j.update("UPDATE compute_node SET memory_capacity_bytes=? WHERE id=1",capacity);var p=f.json.createObjectNode();p.putArray("gpus").addObject().put("id",5).put("healthy",false);f.sim.configure("a800-demo",p);next(id,"RESTORE");assertEquals(0,f.j.queryForObject("SELECT COUNT(*) FROM execution_action WHERE workflow_run_id=? AND action_type='RESTORE'",Integer.class,id));p.withArray("gpus").removeAll().addObject().put("id",5).put("healthy",true);f.sim.configure("a800-demo",p);restored(id);}
 @Test void originalStopFailureKeepsActualHoldUntilSafeRetry(){long id=create(true);reach(id,"STOP");scenario(id,"FAIL_THEN_SUCCESS");next(id,"STOP");assertEquals("PENDING",f.allocation(id));assertEquals(1,f.j.queryForObject("SELECT COUNT(*) FROM hold_period WHERE id=2 AND ended_at IS NULL",Integer.class));assertTrue(detail(id).get("last_error").toString().contains("STOP_FAILED"));f.actions.retry(lastAction(id,"STOP"),"核对模拟STOP回执后重试",1);requestStop(id);restored(id);}
}
