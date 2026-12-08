package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** B-group steps in the existing workflow, lease and N-12 action journal; not another scheduler. */
@Service @Profile("compute")
final class ComputePreemptionWorkflow {
 @org.springframework.beans.factory.annotation.Autowired ComputeReservationService decisions;
 @org.springframework.beans.factory.annotation.Value("${compute.workflow.simulated-evidence-ttl-seconds:30}") long observationTtl=30;
 private final ComputeDatabase.Store store;private final ComputeActionService actions;private final ComputeCapacityProjectionService projections;
 private final ComputeQueueService queue;private final ObjectMapper json;private final ObjectProvider<ComputeSimulatorService> simulator;
 ComputePreemptionWorkflow(ComputeDatabase.Store store,ComputeActionService actions,ComputeCapacityProjectionService projections,ComputeQueueService queue,ObjectMapper json,ObjectProvider<ComputeSimulatorService> simulator){this.store=store;this.actions=actions;this.projections=projections;this.queue=queue;this.json=json;this.simulator=simulator;}
 Map<String,Object> pin(Map<String,Object> receipt,Map<String,Object> allocation){var j=store.jdbc();
  if(!"B".equals(allocation.get("group_code"))||n(allocation,"effective_gpu_count")!=2||receipt.get("restore_revision_id")==null)throw new BizException("仅支持空闲 FLEX 单卡或 B 组两卡抢占");
  var holds=j.queryForList("SELECT h.*,d.preemptible,t.type_code FROM hold_period h JOIN deployment d ON d.id=h.deployment_id JOIN compute_job b ON b.id=? JOIN task_type t ON t.id=b.task_type_id WHERE h.id=? AND h.group_id=? AND h.ended_at IS NULL FOR UPDATE",receipt.get("job_id"),allocation.get("current_hold_id"),receipt.get("group_id"));
  if(holds.size()!=1)throw new BizException("B 组实际部署持有不存在");var hold=holds.getFirst();
  if(!bool(hold.get("preemptible"))||!"TRAINING".equals(hold.get("type_code"))||!Objects.equals(hold.get("deployment_revision_id"),receipt.get("restore_revision_id")))throw new BizException("抢占配置或实际持有修订与正式预留不一致");
  var specs=j.queryForList("SELECT * FROM deployment_recovery_spec WHERE revision_id=? ORDER BY id DESC LIMIT 1 FOR UPDATE",receipt.get("restore_revision_id"));if(specs.isEmpty())throw new BizException("MISSING_RESTORE_REQUIREMENTS：请先显式登记实际修订的恢复需求及 harness 团队");
  var spec=specs.getFirst();if(!"NONE".equals(spec.get("gpu_interconnect")))throw new BizException("UNKNOWN_INTERCONNECT：未登记真实组互联能力，不能批准恢复");
  long min=j.queryForObject("SELECT MIN(vram_bytes) FROM gpu_device WHERE group_id=?",Long.class,receipt.get("group_id"));if(n(spec,"vram_bytes_per_gpu")>min)throw new BizException("恢复显存需求不满足");
  var recipients=j.queryForList("SELECT e.employee_code,t.team_code FROM deployment d JOIN employee e ON e.id=d.owner_employee_id JOIN team t ON t.id=e.team_id WHERE d.id=?",hold.get("deployment_id"));if(recipients.size()!=1)throw new BizException("部署通知责任人或团队缺失");
  var codes=new LinkedHashSet<String>();codes.add("employee:"+recipients.getFirst().get("employee_code"));codes.add("team:"+recipients.getFirst().get("team_code"));
  for(String code:j.queryForList("SELECT t.team_code FROM deployment d JOIN project_team p ON p.project_id=d.project_id JOIN team t ON t.id=p.team_id WHERE d.id=?",String.class,hold.get("deployment_id")))codes.add("team:"+code);
  codes.add("team:"+j.queryForObject("SELECT team_code FROM team WHERE id=?",String.class,spec.get("harness_team_id")));
  var result=new HashMap<String,Object>();result.put("deployment",hold.get("deployment_id"));result.put("hold",hold.get("id"));result.put("spec",spec.get("id"));result.put("recipients",json.valueToTree(codes).toString());return result;
 }
 void advance(ComputeWorkflowService wf,Map<String,Object>w,String token){long id=n(w,"id");String step=w.get("step").toString();
  if(Set.of("NOTIFY","DRAIN","WAIT_INFLIGHT","STOP","HANDOVER","CONTINUE_HANDOVER","RESTORE_CHECK","RESTORE","ABORT_HEALTH","HEALTH_CHECK","RESUME_TRAFFIC","ABORT_RESUME").contains(step))collect(w);
  switch(step){
   case "START_JOB","STOP_JOB" -> wf.act(w,token);
   case "RUNNING" -> {if(aborting(w))wf.transition(id,token,"STOP_JOB",null);}
   case "NOTIFY" -> {if(aborting(w)){cancelUnchanged(wf,w,token,"CANCELLED");return;}var p=plan(wf,w,token);guard(w,"NOTIFY",p,false);var a=action(w,"NOTIFY",false);if("SUCCEEDED".equals(a.status())){requireNotification(w,a,"PREEMPTION");wf.transition(id,token,"DRAIN",null);}else if(List.of("FAILED","UNKNOWN","RUNNING").contains(a.status()))cancelUnchanged(wf,w,token,"NOTIFY_FAILED");}
   case "DRAIN" -> {if(aborting(w)&&(existing(w)==null||"PENDING".equals(existing(w).status()))){wf.transition(id,token,"ABORT_HEALTH","CANCELLED");return;}var p=plan(wf,w,token);guard(w,"DRAIN",p,false);var a=action(w,"DRAIN",false);if("SUCCEEDED".equals(a.status())){if(a.receipt().path("acceptingTraffic").asBoolean(true))throw new BizException("摘流未确认");wf.transition(id,token,aborting(w)?"ABORT_HEALTH":"WAIT_INFLIGHT",null);}else if("FAILED".equals(a.status())){wf.transition(id,token,"ABORT_HEALTH","DRAIN_FAILED");}}
   case "WAIT_INFLIGHT" -> {if(aborting(w)){wf.transition(id,token,"ABORT_HEALTH","CANCELLED");return;}var p=plan(wf,w,token);var runtime=runtime(p,w);if(runtime.path("acceptingTraffic").asBoolean())throw new BizException("摘流现场不一致");if(runtime.path("inFlightRequests").asLong()!=0)throw new BizException("WAIT_INFLIGHT：仍有在途请求，等待重新检查");wf.transition(id,token,"STOP",null);}
   case "STOP" -> {if(aborting(w)&&(existing(w)==null||"PENDING".equals(existing(w).status()))){wf.transition(id,token,"ABORT_HEALTH","CANCELLED");return;}var p=plan(wf,w,token);guard(w,"STOP",p,false);var a=action(w,"STOP",false);if("SUCCEEDED".equals(a.status())){confirmedStopped(a);wf.transition(id,token,aborting(w)?"ABORT_STOPPED":"HANDOVER",null);}else if("FAILED".equals(a.status()))throw new BizException("STOP_FAILED：保留原持有和恢复责任，须人工安全重试");}
   case "HANDOVER" -> {if(aborting(w)){wf.transition(id,token,"ABORT_STOPPED","CANCELLED");return;}handover(wf,w,token);}
   case "CONTINUE_HANDOVER" -> continueHandover(wf,w,token);
   case "ABORT_STOPPED" -> abortStopped(wf,w,token);
   case "RELEASE" -> release(wf,w,token);
   case "RESTORE_CHECK" -> reserveRestore(wf,w,token);
   case "RESTORE" -> {var previous=existing(w);if(previous==null||"PENDING".equals(previous.status()))beforeRestore(wf,w,token);var a=action(w,"RESTORE",false);if("SUCCEEDED".equals(a.status())){if(!a.receipt().path("running").asBoolean()||a.receipt().path("restoreRevisionId").asLong()!=n(w,"restore_revision_id"))throw new BizException("恢复回执版本不一致");activateRestore(wf,w,token);}else if("FAILED".equals(a.status()))throw new BizException("RESTORE_FAILED：恢复预留和责任保留，须人工核对或安全重试");}
   case "HEALTH_CHECK","ABORT_HEALTH" -> {var a=action(w,"HEALTH_CHECK",false);if("SUCCEEDED".equals(a.status())&&a.receipt().path("healthy").asBoolean())wf.transition(id,token,"ABORT_HEALTH".equals(step)?"ABORT_RESUME":"RESUME_TRAFFIC",null);else if("FAILED".equals(a.status()))throw new BizException("RESTORE_HEALTH_FAILED：禁止接回流量，恢复责任保留");}
   case "RESUME_TRAFFIC","ABORT_RESUME" -> {var a=action(w,"RESUME_TRAFFIC",false);if("SUCCEEDED".equals(a.status())&&a.receipt().path("acceptingTraffic").asBoolean()){if("ABORT_RESUME".equals(step))cancelUnchanged(wf,w,token,w.get("end_reason")==null?"CANCELLED":w.get("end_reason").toString());else store.transactions().executeWithoutResult(tx->{wf.owned(id,token);store.jdbc().update("UPDATE deployment SET status='RUNNING' WHERE id=?",w.get("original_deployment_id"));store.jdbc().update("UPDATE workflow_run SET recovery_state='RESTORED' WHERE id=?",id);wf.move(id,"RESTORED_NOTICE",null);});}else if("FAILED".equals(a.status()))throw new BizException("RESUME_FAILED：未确认接流量，保留进度");}
   case "RESTORED_NOTICE" -> {var a=action(w,"NOTIFY",true);if("SUCCEEDED".equals(a.status())){requireNotification(w,a,"RESTORED");store.transactions().executeWithoutResult(tx->{var current=wf.owned(id,token);done(current);wf.event(current,"WORKFLOW_DEPLOYMENT_RESTORED");});}else throw new BizException("RESTORED_NOTIFY_PENDING：部署已恢复，通知仍需核对或安全重试");}
   default -> throw new BizException("未知 B 组流程步骤");
  }
 }
 private ComputeActionService.Action existing(Map<String,Object>w){var rows=store.jdbc().queryForList("SELECT id FROM execution_action WHERE idempotency_key=?",key(w));return rows.isEmpty()?null:actions.get(n(rows.getFirst(),"id"));}
 private String key(Map<String,Object>w){return "workflow:"+w.get("id")+":"+w.get("step")+":"+w.get("row_version");}
 private ComputeActionService.Action action(Map<String,Object>w,String type,boolean restored){var a=existing(w);if(a==null){var input=json.createObjectNode();if("NOTIFY".equals(type)){input.set("recipients",read(w.get("notification_recipients")));input.put("event",restored?"RESTORED":"PREEMPTION");}a=actions.prepare(new ComputeActionService.Intent(n(w,"id"),type,"DEPLOYMENT",n(w,"original_deployment_id"),key(w),input));}
  if("PENDING".equals(a.status()))return actions.dispatch(a.id());if(List.of("UNKNOWN","RUNNING").contains(a.status()))return actions.reconcile(a.id());return a;}
 private void collect(Map<String,Object>w){var sim=simulator.getIfAvailable();if(sim!=null)sim.observe(node(w),json.createObjectNode().put("includeDeployments",true).put("validForSeconds",observationTtl));}
 private ObjectNode proposal(Map<String,Object>w,boolean restore){var body=json.createObjectNode().put("nodeKey",node(w)).put("requestId",n(w,"request_id")).put("deploymentRuntimeId",n(w,"original_deployment_id"));if(restore)body.put("mode","RESTORE").put("restoreRevisionId",n(w,"restore_revision_id")).put("restoreSpecId",n(w,"restore_spec_id"));else body.put("mode","PLAN").put("pausedDeploymentId",n(w,"original_deployment_id"));return body;}
 private String node(Map<String,Object>w){return store.jdbc().queryForObject("SELECT n.node_key FROM compute_node n JOIN gpu_group g ON g.node_id=n.id WHERE g.id=?",String.class,w.get("group_id"));}
 private ComputeCapacityProjectionService.Detail plan(ComputeWorkflowService wf,Map<String,Object>w,String token){return wf.resourceTransactions().execute(tx->{var current=wf.resourceLocked(n(w,"id"),token);originalHeld(current);var p=projections.project(proposal(current,false));var receipt=store.jdbc().queryForMap("SELECT * FROM compute_reservation_receipt WHERE job_id=?",current.get("job_id"));if(p.run().ruleSetId()!=n(receipt,"rule_set_id")||!"FEASIBLE".equals(p.run().feasibility()))throw new BizException("PREEMPTION_RECHECK_FAILED：原批准、健康、容量或观测不再满足");fresh(p);runtime(p,current);return p;});}
 private JsonNode runtime(ComputeCapacityProjectionService.Detail p,Map<String,Object>w){var e=p.evidenceSnapshot().evidence().stream().filter(x->"DEPLOYMENT".equals(x.values().path("subjectKind").asText())).findFirst().orElseThrow(()->new BizException("MISSING_DEPLOYMENT_RUNTIME"));if(!e.values().path("usable").asBoolean()||e.values().path("revisionId").asLong()!=n(w,"restore_revision_id"))throw new BizException("部署现场版本或时效不一致");return e.values();}
 private void guard(Map<String,Object>w,String step,ComputeCapacityProjectionService.Detail p,boolean handover){var f=json.createObjectNode().put("step",step).put("reservationValid",true).put("notificationStatus",status(w,"NOTIFY")).put("drainStatus",status(w,"DRAIN")).put("inFlightRequests",runtime(p,w).path("inFlightRequests").asLong()).put("stopStatus",status(w,"STOP")).put("gpuReleased",handover).put("handoverCommitted",false);check(w,p.run().ruleSetId(),"R-05",f);}
 private void requireNotification(Map<String,Object>w,ComputeActionService.Action a,String event){var f=json.createObjectNode().put("event",event).put("deliveryStatus",a.status());f.set("recipients",read(w.get("notification_recipients")));long set=store.jdbc().queryForObject("SELECT rule_set_id FROM compute_reservation_receipt WHERE job_id=?",Long.class,w.get("job_id"));check(w,set,"R-08",f);if(!a.receipt().path("delivered").asBoolean())throw new BizException("通知回执未确认送达");}
 private void check(Map<String,Object>w,long set,String code,JsonNode facts){var row=store.jdbc().queryForMap("SELECT v.id,v.version,v.definition FROM rule_set_member m JOIN rule_version v ON v.id=m.rule_version_id WHERE m.rule_set_id=? AND v.rule_code=?",set,code);var result=new ComputeRuleEvaluator().evaluateSnapshot(code,((Number)row.get("version")).intValue(),read(row.get("definition")),facts);var trace=json.createObjectNode().put("workflowId",n(w,"id")).put("ruleCode",code).put("ruleVersionId",n(row,"id")).put("ruleSetId",set).put("ruleVersion",((Number)row.get("version")).intValue()).put("result",result.result().name()).put("reasonCode",result.reasonCode()).put("inputSource","SERVER_WORKFLOW_AND_ACTION_JOURNAL");trace.set("facts",facts);trace.set("output",json.valueToTree(result.output()));store.jdbc().update("INSERT INTO resource_event(source,event_type,subject_kind,subject_id,causing_decision_id,occurred_at,impact_scope,payload) VALUES('COMPUTE_WORKFLOW','WORKFLOW_RULE_CHECK','JOB',?,?,?,'{}',?)",w.get("job_id"),w.get("decision_id"),utc(),trace.toString());if(result.result()!=ComputeRuleEvaluator.Status.PASS&&result.result()!=ComputeRuleEvaluator.Status.NOT_APPLICABLE)throw new BizException(result.reasonCode());}
 private String status(Map<String,Object>w,String type){var rows=store.jdbc().queryForList("SELECT status FROM execution_action WHERE workflow_run_id=? AND action_type=? ORDER BY id LIMIT 1",String.class,w.get("id"),type);return rows.isEmpty()?"PENDING":rows.getFirst();}
 private void originalHeld(Map<String,Object>w){var j=store.jdbc();if(j.queryForObject("SELECT COUNT(*) FROM hold_period h JOIN gpu_group g ON g.current_hold_id=h.id JOIN gpu_allocation a ON a.id=g.pending_allocation_id WHERE h.id=? AND h.deployment_id=? AND h.deployment_revision_id=? AND h.ended_at IS NULL AND a.job_id=? AND a.status='PENDING'",Integer.class,w.get("original_hold_id"),w.get("original_deployment_id"),w.get("restore_revision_id"),w.get("job_id"))!=1)throw new BizException("原持有或训练预留归属已变化");}
 private void handover(ComputeWorkflowService wf,Map<String,Object>w,String token){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);originalHeld(current);var p=projections.project(proposal(current,false));long set=store.jdbc().queryForObject("SELECT rule_set_id FROM compute_reservation_receipt WHERE job_id=?",Long.class,current.get("job_id"));if(p.run().ruleSetId()!=set||!"FEASIBLE".equals(p.run().feasibility()))throw new BizException("HANDOVER_RECHECK_FAILED");fresh(p);guard(current,"HANDOVER",p,true);
  var stopped=store.jdbc().queryForList("SELECT id FROM execution_action WHERE workflow_run_id=? AND action_type='STOP' AND status='SUCCEEDED'",Long.class,current.get("id"));if(stopped.size()!=1)throw new BizException("缺少唯一原部署停服确认");confirmedStopped(actions.get(stopped.getFirst()));if(runtime(p,current).path("running").asBoolean(true))throw new BizException("原部署现场仍在运行");
  var cards=store.jdbc().queryForList("SELECT ag.gpu_id FROM allocation_gpu ag JOIN gpu_allocation a ON a.id=ag.allocation_id WHERE a.job_id=?",Long.class,current.get("job_id"));if(cards.size()!=2)throw new BizException("两卡成员不完整");free(p,cards);
  var j=store.jdbc();var at=utc();j.update("UPDATE hold_period SET ended_at=? WHERE id=?",at,current.get("original_hold_id"));j.update("UPDATE deployment SET status='STOPPED' WHERE id=?",current.get("original_deployment_id"));activateTraining(wf,current,wf.allocation(current),"WORKFLOW_PREEMPTION_HANDOVER");fresh(p);
 });}
 private void cancelUnchanged(ComputeWorkflowService wf,Map<String,Object>w,String token,String reason){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);originalHeld(current);cancelAllocation(wf,current,reason);store.jdbc().update("UPDATE workflow_run SET recovery_state=?,end_reason=? WHERE id=?","NOTIFY".equals(current.get("step"))?"NOT_REQUIRED":"RESTORED",reason,current.get("id"));current.put("end_reason",reason);done(current);wf.event(current,"WORKFLOW_PREEMPTION_CANCELLED");});}
 private void abortStopped(ComputeWorkflowService wf,Map<String,Object>w,String token){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);originalHeld(current);var rows=store.jdbc().queryForList("SELECT id FROM execution_action WHERE workflow_run_id=? AND action_type='STOP' AND status='SUCCEEDED'",Long.class,current.get("id"));if(rows.size()!=1)throw new BizException("原停服尚未确认");confirmedStopped(actions.get(rows.getFirst()));cancelAllocation(wf,current,"CANCELLED");var at=utc();store.jdbc().update("UPDATE hold_period SET ended_at=? WHERE id=?",at,current.get("original_hold_id"));store.jdbc().update("UPDATE gpu_group SET current_hold_id=NULL WHERE id=? AND current_hold_id=?",current.get("group_id"),current.get("original_hold_id"));store.jdbc().update("UPDATE deployment SET status='STOPPED' WHERE id=?",current.get("original_deployment_id"));wf.move(n(current,"id"),"RESTORE_CHECK","CANCELLED");});}
 private void cancelAllocation(ComputeWorkflowService wf,Map<String,Object>w,String reason){var a=wf.allocation(w);if(!"PENDING".equals(a.get("status")))throw new BizException("不能撤销已交接分配");store.jdbc().update("UPDATE gpu_allocation SET status='CANCELLED',closed_at=?,close_reason=? WHERE id=?",utc(),reason,a.get("id"));store.jdbc().update("UPDATE gpu_group SET pending_allocation_id=NULL WHERE id=? AND pending_allocation_id=?",w.get("group_id"),a.get("id"));archive(w,"CANCELLED");}
 private void release(ComputeWorkflowService wf,Map<String,Object>w,String token){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);var stops=store.jdbc().queryForList("SELECT id FROM execution_action WHERE workflow_run_id=? AND action_type='STOP_JOB' AND status='SUCCEEDED'",Long.class,current.get("id"));if(stops.size()!=1)throw new BizException("缺少训练停止确认");confirmedStopped(actions.get(stops.getFirst()));var a=wf.allocation(current);var hold=store.jdbc().queryForMap("SELECT h.id FROM hold_period h JOIN gpu_group g ON g.current_hold_id=h.id WHERE h.allocation_id=? AND h.ended_at IS NULL FOR UPDATE",a.get("id"));var at=utc();store.jdbc().update("UPDATE hold_period SET ended_at=? WHERE id=?",at,hold.get("id"));store.jdbc().update("UPDATE gpu_group SET current_hold_id=NULL WHERE id=? AND current_hold_id=?",current.get("group_id"),hold.get("id"));store.jdbc().update("UPDATE gpu_allocation SET status='RELEASED',closed_at=?,close_reason=? WHERE id=?",at,Objects.toString(current.get("end_reason"),current.get("desired_state").toString()),a.get("id"));archive(current,"START_FAILED".equals(current.get("end_reason"))?"FAILED":aborting(current)&&"CANCELLED".equals(current.get("desired_state"))?"CANCELLED":"STOPPED");wf.move(n(current,"id"),"RESTORE_CHECK",null);wf.event(current,"WORKFLOW_TRAINING_RELEASED_RECOVERY_OWED");});}
 private void archive(Map<String,Object>w,String job){var j=store.jdbc();j.update("UPDATE compute_job SET status=?,ended_at=COALESCE(ended_at,?) WHERE id=?",job,utc(),w.get("job_id"));j.update("DELETE FROM active_job WHERE request_id=? AND job_id=?",w.get("request_id"),w.get("job_id"));j.update("UPDATE compute_request SET status=? WHERE id=?","FAILED".equals(job)?"APPROVED":"CANCELLED".equals(job)?"CANCELLED":"COMPLETED",w.get("request_id"));j.update("UPDATE compute_queue SET status='CANCELLED',reason_code=?,next_evaluate_at=NULL WHERE request_id=?",job,w.get("request_id"));}
 private void reserveRestore(ComputeWorkflowService wf,Map<String,Object>w,String token){
  wf.resourceTransactions().executeWithoutResult(tx->{
   var current=wf.resourceLocked(n(w,"id"),token);
   long id=n(current,"id"),groupId=n(current,"group_id");
   var j=store.jdbc();
   var group=j.queryForMap("SELECT * FROM gpu_group WHERE id=? FOR UPDATE",groupId);
   assertIdle(group,false);
   long nodeId=n(group,"node_id");
   String nodeKey=node(current);
   var rules=projections.runner.pinActive();
   var asOf=ComputeEvidenceService.now();
   Long previousHead=queue.headId(nodeId,groupId);
   // All candidate requests are locked by resourceLocked. Refresh can change B membership,
   // but only one candidate is evaluated for reservation after the new order is known.
   var refreshed=queue.refreshLocked(nodeKey,nodeId,rules,asOf);
   Long headId=queue.headId(nodeId,groupId);

   var plan=json.createObjectNode().put("workflowId",id).put("targetGroupId",groupId)
           .put("restoreRevisionId",n(current,"restore_revision_id")).put("restoreSpecId",n(current,"restore_spec_id"));
   var exits=j.queryForList("SELECT id FROM execution_action WHERE workflow_run_id=? AND status='SUCCEEDED' AND action_type IN ('STOP','STOP_JOB') ORDER BY id DESC LIMIT 1",Long.class,id);
   if(!exits.isEmpty())plan.put("exitActionId",exits.getFirst());
   if(previousHead!=null&&!previousHead.equals(headId)){
    var old=refreshed.stream().filter(entry->entry.requestId()==previousHead).findFirst().orElseThrow();
    var changed=plan.putObject("previousQueueHead").put("requestId",previousHead)
            .put("reasonCode",!"WAITING".equals(old.status())?old.reasonCode():old.targetGroupId()==null?"QUEUE_NO_TARGET":"TARGET_CHANGED");
    if(old.lastSelectionId()!=null)changed.put("selectionId",old.lastSelectionId());
    if(old.targetGroupId()!=null)changed.put("targetGroupId",old.targetGroupId());
   }
   var facts=json.createObjectNode().put("jobExitConfirmed",true);
   facts.putNull("handoffCandidate");
   if(headId!=null){
    var entry=queue.detail(headId);
    var queueFacts=decisions.headFacts(nodeId,groupId,headId);
    var nextProposal=json.createObjectNode().put("nodeKey",nodeKey).put("requestId",headId);
    var next=decisions.reserveHandoffLocked(nextProposal,entry,rules,asOf,queueFacts,
            new ComputeReservationService.Handoff(n(current,"original_deployment_id"),n(current,"restore_revision_id")));
    var head=plan.putObject("queueHead").put("requestId",headId).put("selectionId",entry.lastSelectionId())
            .put("reasonCode",next.reasonCode());
    if(next.projectionRunId()!=null)head.put("projectionRunId",next.projectionRunId());
    if("RESERVED".equals(next.outcome())){
     var p=projections.detail(next.projectionRunId());
     var candidate=facts.putObject("handoffCandidate").put("targetStillMatches",true);
     candidate.set("queueFacts",queueFacts);
     candidate.set("capacityFacts",p.check("R-02").facts());
     candidate.set("resourceFacts",p.check("R-03").facts());
     candidate.set("healthFacts",p.check("R-14").facts());
     var closure=decisions.evaluate(rules,"R-06",facts);
     if(!"HANDOFF".equals(closure.output().path("outcome").asText()))throw new BizException("HANDOFF_RULE_MISMATCH");
     transferRecovery(current,next.receipt(),plan,p,rules,closure,queueFacts);
     wf.owned(id,token);
     return;
    }
   }else{
    plan.put("queueReasonCode",plan.has("previousQueueHead")?plan.path("previousQueueHead").path("reasonCode").asText():"NO_B_QUEUE_HEAD");
   }

   var p=projections.projectLocked(proposal(current,true),rules,asOf);
   if(!Objects.equals(p.run().targetGroupId(),groupId))throw new BizException("固定恢复卡组与当前配置冲突，保留恢复责任");
   var restoreCheck=p.check("R-15");
   facts.set("restoreFacts",restoreCheck.facts());
   var closure=decisions.evaluate(rules,"R-06",facts);
   if(closure.result()!=ComputeRuleEvaluator.Status.PASS)throw new BizException(closure.reasonCode());
   String failure="PASS".equals(restoreCheck.result())
           ?p.checks().stream().filter(c->!"PASS".equals(c.result())).map(ComputeCapacityProjectionService.Check::reasonCode).findFirst().orElse(null)
           :restoreCheck.reasonCode();
   if(failure==null&&!p.deploymentStopped(n(current,"restore_revision_id")))failure="ORIGINAL_DEPLOYMENT_NOT_STOPPED";
   if(failure==null&&occupied(p,groupCards(groupId)))failure="GPU_STILL_OCCUPIED";
   boolean restore=failure==null&&"RESTORE".equals(closure.output().path("outcome").asText());
   writeClosure(current,plan,p,rules,closure,null,restore?"RESTORE":"WAIT_RESOURCE",restore?"RESTORE":Objects.requireNonNullElse(failure,"WAIT_RESOURCE"));
   if(!restore){
    j.update("UPDATE workflow_run SET recovery_state='WAITING',last_error=? WHERE id=?","WAIT_RESTORE_RESOURCES："+Objects.requireNonNullElse(failure,"WAIT_RESOURCE"),id);
    return;
   }
   var revision=j.queryForMap("SELECT * FROM deployment_revision WHERE id=?",current.get("restore_revision_id"));
   j.update("INSERT INTO compute_restore_reservation(workflow_id,node_id,group_id,revision_id,memory_bytes,temporary_bytes,persistent_bytes) VALUES(?,?,?,?,?,?,?)",
           id,nodeId,groupId,current.get("restore_revision_id"),revision.get("memory_bytes"),revision.get("temporary_bytes"),revision.get("persistent_bytes"));
   j.update("UPDATE workflow_run SET recovery_state='RESTORING' WHERE id=?",id);
   wf.move(id,"RESTORE",null);
   wf.event(current,"WORKFLOW_RESTORE_RESERVED");
   fresh(p);
   wf.owned(id,token);
  });
 }

 private void transferRecovery(Map<String,Object> current,ComputeReservationService.Receipt receipt,ObjectNode plan,
                               ComputeCapacityProjectionService.Detail p,ComputeRuleRunner.Snapshot rules,
                               ComputeCapacityProjector.Check closure,JsonNode queueFacts){
  var j=store.jdbc();
  long id=n(current,"id");
  long successor=ComputeReleaseBridge.insert(j,"""
          INSERT INTO workflow_run(request_id,decision_id,group_id,job_id,step,managed,next_run_at,
            original_deployment_id,original_hold_id,restore_revision_id,restore_spec_id,notification_recipients,
            recovery_state,continuation_of_workflow_id)
          VALUES(?,?,?,?,'CONTINUE_HANDOVER',TRUE,?,?,?,?,?,?,'OWED',?)
          """,receipt.requestId(),receipt.submissionDecisionId(),receipt.groupId(),receipt.jobId(),utc(),
          current.get("original_deployment_id"),current.get("original_hold_id"),current.get("restore_revision_id"),
          current.get("restore_spec_id"),current.get("notification_recipients"),id);
  plan.put("nextRequestId",receipt.requestId()).put("nextWorkflowId",successor).put("nextReceiptId",receipt.id())
          .put("nextSubmissionDecisionId",receipt.submissionDecisionId()).put("nextAllocationId",receipt.allocationId());
  writeClosure(current,plan,p,rules,closure,decisions.evaluate(rules,"R-12",queueFacts),"HANDOFF","DEFER_RESTORE");
  j.update("UPDATE workflow_run SET recovery_state='TRANSFERRED' WHERE id=?",id);
  done(current);
  fresh(p);
 }

 private void writeClosure(Map<String,Object> current,ObjectNode plan,ComputeCapacityProjectionService.Detail p,
                           ComputeRuleRunner.Snapshot rules,ComputeCapacityProjector.Check closure,
                           ComputeCapacityProjector.Check head,String branch,String reason){
  plan.put("outcome",branch).put("projectionRunId",p.run().id());
  var checks=new ArrayList<ComputeCapacityProjector.Check>();
  for(var c:p.checks()){
   var rule=rules.rules().stream().filter(r->r.ruleVersionId()==c.ruleVersionId()).findFirst().orElseThrow();
   checks.add(new ComputeCapacityProjector.Check(rule,ComputeRuleEvaluator.Status.valueOf(c.result()),c.reasonCode(),c.facts(),c.output()));
  }
  if(head!=null)checks.add(head);
  checks.add(closure);
  checks.add(decisions.audit(rules,checks,p.evidenceSnapshot()));
  long decision=decisions.decision(n(current,"request_id"),"CLOSURE",n(current,"decision_id"),plan,checks,p.evidenceSnapshot(),rules,branch,reason);
  var j=store.jdbc();
  j.update("UPDATE workflow_run SET last_closure_decision_id=? WHERE id=?",decision,current.get("id"));
  var trace=plan.deepCopy().put("decisionId",decision).put("ruleCode","R-06").put("reasonCode",reason)
          .put("ruleSetId",rules.ruleSetId()).put("ruleVersion",closure.rule().ruleVersion()).put("snapshotId",p.run().snapshotId()).put("branch",branch);
  trace.set("ruleOutput",closure.output());
  j.update("INSERT INTO resource_event(source,event_type,subject_kind,subject_id,causing_decision_id,occurred_at,impact_scope,payload) VALUES('COMPUTE_WORKFLOW','WORKFLOW_CLOSURE_CHECK','JOB',?,?,?,'{}',?)",
          current.get("job_id"),decision,utc(),trace.toString());
 }

 private void continueHandover(ComputeWorkflowService wf,Map<String,Object>w,String token){
  wf.resourceTransactions().executeWithoutResult(tx->{
   long id=n(w,"id");
   var current=wf.resourceLocked(id,token);
   var j=store.jdbc();
   var a=wf.allocation(current);
   var group=j.queryForMap("SELECT * FROM gpu_group WHERE id=? FOR UPDATE",current.get("group_id"));
   assertIdle(group,true);
   if(!"PENDING".equals(a.get("status"))||!Objects.equals(group.get("pending_allocation_id"),a.get("id")))
    throw new BizException("接续预留已变化");
   if(aborting(current)){
    cancelAllocation(wf,current,"CANCELLED");
    wf.move(id,"RESTORE_CHECK","CANCELLED");
    return;
   }
   var body=json.createObjectNode().put("nodeKey",node(current)).put("requestId",n(current,"request_id"))
           .put("mode","PLAN").put("deploymentRuntimeId",n(current,"original_deployment_id"));
   var p=projections.project(body);
   if(!Objects.equals(p.run().targetGroupId(),n(current,"group_id"))||!"FEASIBLE".equals(p.run().feasibility())
           ||!p.deploymentStopped(n(current,"restore_revision_id")))throw new BizException("CONTINUATION_RECHECK_FAILED");
   var cards=j.queryForList("SELECT gpu_id FROM allocation_gpu WHERE allocation_id=?",Long.class,a.get("id"));
   if(cards.size()!=2)throw new BizException("接续训练的两卡成员不完整");
   fresh(p);
   free(p,cards);
   activateTraining(wf,current,a,"WORKFLOW_CONTINUATION_HANDOVER");
   fresh(p);
   wf.owned(id,token);
  });
 }

 private void assertIdle(Map<String,Object> group,boolean allowPending){
  long id=n(group,"id");
  var j=store.jdbc();
  if(group.get("current_hold_id")!=null||!allowPending&&group.get("pending_allocation_id")!=null
          ||j.queryForObject("SELECT COUNT(*) FROM hold_period WHERE group_id=? AND ended_at IS NULL",Integer.class,id)>0
          ||j.queryForObject("SELECT COUNT(*) FROM gpu_allocation WHERE group_id=? AND (status='OCCUPIED' OR (status='PENDING' AND NOT ?))",Integer.class,id,allowPending)>0
          ||j.queryForObject("SELECT COUNT(*) FROM compute_restore_reservation WHERE group_id=?",Integer.class,id)>0)
   throw new BizException("RESTORE_GROUP_BUSY");
 }
 private List<Long> groupCards(long groupId){
  return store.jdbc().queryForList("SELECT id FROM gpu_device WHERE group_id=?",Long.class,groupId);
 }
 private boolean occupied(ComputeCapacityProjectionService.Detail p,List<Long> cards){
  return p.evidenceSnapshot().evidence().stream().map(ComputeEvidenceService.Evidence::values).anyMatch(v->
          "GPU".equals(v.path("subjectKind").asText())&&cards.contains(v.path("subjectId").asLong())&&v.path("occupied").asBoolean());
 }
 private void activateTraining(ComputeWorkflowService wf,Map<String,Object> current,Map<String,Object> a,String event){
  var j=store.jdbc();
  var at=utc();
  if(j.update("UPDATE gpu_allocation SET status='OCCUPIED',activated_at=? WHERE id=? AND status='PENDING'",at,a.get("id"))!=1)
   throw new BizException("训练预留已变化");
  long hold=ComputeReleaseBridge.insert(j,"INSERT INTO hold_period(group_id,allocation_id,started_at) VALUES(?,?,?)",current.get("group_id"),a.get("id"),at);
  j.update("UPDATE gpu_group SET current_hold_id=?,pending_allocation_id=NULL WHERE id=?",hold,current.get("group_id"));
  wf.event(current,event);
  wf.move(n(current,"id"),"START_JOB",null);
 }
 private void activateRestore(ComputeWorkflowService wf,Map<String,Object>w,String token){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);var r=store.jdbc().queryForMap("SELECT * FROM compute_restore_reservation WHERE workflow_id=? FOR UPDATE",current.get("id"));var group=store.jdbc().queryForMap("SELECT * FROM gpu_group WHERE id=? FOR UPDATE",r.get("group_id"));if(group.get("current_hold_id")!=null||group.get("pending_allocation_id")!=null)throw new BizException("恢复持有指针冲突");long hold=ComputeReleaseBridge.insert(store.jdbc(),"INSERT INTO hold_period(group_id,deployment_id,deployment_revision_id,started_at) VALUES(?,?,?,?)",current.get("group_id"),current.get("original_deployment_id"),current.get("restore_revision_id"),utc());store.jdbc().update("UPDATE gpu_group SET current_hold_id=? WHERE id=?",hold,current.get("group_id"));store.jdbc().update("DELETE FROM compute_restore_reservation WHERE workflow_id=?",current.get("id"));store.jdbc().update("UPDATE deployment SET status='RESTORING' WHERE id=?",current.get("original_deployment_id"));store.jdbc().update("UPDATE workflow_run SET recovery_state='CHECKING' WHERE id=?",current.get("id"));wf.move(n(current,"id"),"HEALTH_CHECK",null);wf.event(current,"WORKFLOW_RESTORE_HOLD_ESTABLISHED");});}
 private void done(Map<String,Object>w){store.jdbc().update("UPDATE workflow_run SET step='DONE',status=?,end_reason=COALESCE(end_reason,CASE WHEN desired_state='CANCELLED' THEN 'CANCELLED' WHEN desired_state='STOPPED' THEN 'STOPPED' ELSE 'RESTORED' END),row_version=row_version+1,updated_at=?,next_run_at=NULL WHERE id=?", "RUNNING".equals(w.get("desired_state"))&&w.get("end_reason")==null?"COMPLETED":"CANCELLED".equals(w.get("desired_state"))||Set.of("NOTIFY_FAILED","DRAIN_FAILED").contains(Objects.toString(w.get("end_reason"),""))?"CANCELLED":"COMPLETED",utc(),w.get("id"));}
 private void beforeRestore(ComputeWorkflowService wf,Map<String,Object>w,String token){wf.resourceTransactions().executeWithoutResult(tx->{var current=wf.resourceLocked(n(w,"id"),token);var reservation=store.jdbc().queryForMap("SELECT * FROM compute_restore_reservation WHERE workflow_id=? FOR UPDATE",current.get("id"));if(!Objects.equals(reservation.get("group_id"),current.get("group_id"))||!Objects.equals(reservation.get("revision_id"),current.get("restore_revision_id")))throw new BizException("恢复资源保护不一致");var p=projections.project(proposal(current,true));if(!Objects.equals(p.run().targetGroupId(),n(current,"group_id"))||!"FEASIBLE".equals(p.run().feasibility()))throw new BizException("WAIT_RESTORE_RESOURCES：恢复发送前整组健康或容量复核未通过，保留恢复资源");fresh(p);free(p,store.jdbc().queryForList("SELECT id FROM gpu_device WHERE group_id=?",Long.class,current.get("group_id")));});}
 private void confirmedStopped(ComputeActionService.Action a){if(!"SUCCEEDED".equals(a.status())||a.receipt().path("running").asBoolean(true)||!a.receipt().path("gpuReleased").asBoolean())throw new BizException("未确认退出与 GPU 释放");}
 private void fresh(ComputeCapacityProjectionService.Detail p){for(var e:p.evidenceSnapshot().evidence())if(e.observationId()!=null&&(!e.values().path("usable").asBoolean()||!ComputeResourceMath.evidenceValid(e.observedAt(),e.validUntil(),Instant.now(),e.values().path("maxAgeSeconds").asLong())))throw new BizException("流程证据已过期");}
 private void free(ComputeCapacityProjectionService.Detail p,List<Long> cards){for(long id:cards){var e=p.evidenceSnapshot().evidence().stream().filter(x->"GPU".equals(x.values().path("subjectKind").asText())&&x.values().path("subjectId").asLong()==id).findFirst().orElseThrow(()->new BizException("GPU 观测缺失"));if(e.values().path("occupied").asBoolean())throw new BizException("GPU 仍被物理占用");}}
 private boolean aborting(Map<String,Object>w){return !"RUNNING".equals(w.get("desired_state"));}
 private JsonNode read(Object value){try{return json.readTree(value.toString());}catch(Exception e){throw new BizException("固定配置损坏");}}
 private static boolean bool(Object v){return v instanceof Boolean b?b:((Number)v).intValue()!=0;}
 private static long n(Map<String,Object>r,String k){return ((Number)r.get(k)).longValue();}
 private static LocalDateTime utc(){return LocalDateTime.now(Clock.systemUTC());}
}
