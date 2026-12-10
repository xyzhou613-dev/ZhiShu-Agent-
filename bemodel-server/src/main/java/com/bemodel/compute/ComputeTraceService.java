package com.bemodel.compute;

import com.bemodel.common.BizException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.util.*;

/** Human audit view. Explicit columns exclude credentials, launch specs and raw receipts. */
@Service
@Profile("compute")
final class ComputeTraceService {
    private final ComputeDatabase.Store store;
    ComputeTraceService(ComputeDatabase.Store store) { this.store = store; }

    Map<String, Object> request(long id) {
        return store.transactions().execute(tx -> {
            var j = store.jdbc();
            var requests = j.queryForList("SELECT id,employee_id,project_id,task_type_id,requested_gpu_count,status,submitted_at FROM compute_request WHERE id=?", id);
            if (requests.isEmpty()) throw new BizException("算力申请不存在");
            var result = new LinkedHashMap<String, Object>();
            result.put("request", requests.getFirst());
            result.put("jobs", j.queryForList("SELECT id,request_id,effective_gpu_count,status,created_at,started_at,ended_at FROM compute_job WHERE request_id=? ORDER BY id", id));
            result.put("decisions", j.queryForList("SELECT d.id,d.kind,d.outcome,d.reason_code,d.as_of,d.rule_set_id,d.snapshot_id,d.previous_decision_id,d.supersedes_decision_id,(c.decision_id IS NOT NULL) AS current FROM decision d LEFT JOIN current_decision c ON c.decision_id=d.id WHERE d.request_id=? ORDER BY d.id", id));
            result.put("checks", j.queryForList("SELECT c.id,c.decision_id,c.result,c.reason_code,c.rule_version_id,c.definition_version,v.rule_code,v.version,v.evaluator_version FROM rule_check c JOIN decision d ON d.id=c.decision_id JOIN rule_version v ON v.id=c.rule_version_id WHERE d.request_id=? ORDER BY c.id", id));
            result.put("evidenceLinks", j.queryForList("SELECT l.rule_check_id,l.evidence_id FROM rule_check_evidence l JOIN rule_check c ON c.id=l.rule_check_id JOIN decision d ON d.id=c.decision_id WHERE d.request_id=? ORDER BY l.rule_check_id,l.evidence_id", id));
            result.put("snapshots", j.queryForList("SELECT id,as_of,rule_set_id,manifest,sealed FROM evidence_snapshot WHERE request_id=? AND sealed=TRUE ORDER BY id", id));
            // Sealed evidence contains only the N-03 field projection, never the raw observation payload.
            result.put("evidence", j.queryForList("SELECT e.id,e.snapshot_id,e.source,e.source_record_ref,e.observation_id,e.observed_at,e.valid_until,e.values_json FROM evidence e JOIN evidence_snapshot s ON s.id=e.snapshot_id WHERE s.request_id=? AND s.sealed=TRUE ORDER BY e.id", id));
            var workflows = j.queryForList("SELECT id,decision_id,job_id,group_id,step,status,desired_state,restore_revision_id,original_deployment_id,original_hold_id,recovery_state,last_closure_decision_id,end_reason FROM workflow_run WHERE request_id=? ORDER BY id", id);
            result.put("workflows", workflows);
            var recoveries = workflows.stream().filter(w -> w.get("original_deployment_id") != null)
                    .map(w -> ComputeRecoveryHistory.read(j, ((Number)w.get("id")).longValue())).toList();
            result.put("recoveries", recoveries);
            result.put("actions", j.queryForList("SELECT a.id,a.workflow_run_id,a.decision_id,a.action_type,a.workflow_step,a.status,a.attempt_count,a.reconcile_count,a.error_code,a.started_at,a.finished_at FROM execution_action a JOIN workflow_run w ON w.id=a.workflow_run_id WHERE w.request_id=? ORDER BY a.id", id));
            result.put("manualRetries", ComputeActionService.retryHistory(j,null,id));
            result.put("events", j.queryForList("SELECT e.id,e.source,e.event_type,e.subject_kind,e.subject_id,e.causing_decision_id,e.action_id,e.occurred_at FROM resource_event e WHERE e.causing_decision_id IN (SELECT id FROM decision WHERE request_id=?) OR e.action_id IN (SELECT a.id FROM execution_action a JOIN workflow_run w ON w.id=a.workflow_run_id WHERE w.request_id=?) ORDER BY e.id", id, id));
            result.put("allocations", j.queryForList("SELECT a.id,a.job_id,a.group_id,a.status,a.reserved_at,a.activated_at,a.closed_at,a.close_reason FROM gpu_allocation a JOIN compute_job b ON b.id=a.job_id WHERE b.request_id=? ORDER BY a.id", id));
            var holdArgs = new ArrayList<Object>(List.of(id,id));
            recoveries.stream().map(r -> r.get("restored_hold_id")).filter(Objects::nonNull).forEach(holdArgs::add);
            String exactRecoveryHolds = holdArgs.size()==2 ? "" : " OR h.id IN (" +
                    String.join(",", Collections.nCopies(holdArgs.size()-2,"?")) + ")";
            result.put("holds", j.queryForList("""
                    SELECT DISTINCT h.id,h.group_id,h.allocation_id,h.deployment_id,h.deployment_revision_id,h.started_at,h.ended_at
                    FROM hold_period h LEFT JOIN gpu_allocation a ON a.id=h.allocation_id LEFT JOIN compute_job b ON b.id=a.job_id
                    WHERE b.request_id=? OR h.id IN (SELECT original_hold_id FROM workflow_run WHERE request_id=?)
                    """ + exactRecoveryHolds + " ORDER BY h.id", holdArgs.toArray()));
            result.put("authorizesExecution", false);
            result.put("runtimeBindings", j.queryForList("SELECT b.id,b.instance_id,b.observation_id,b.job_id,b.project_id,b.replaces_binding_id,b.bound_at,b.ended_at,i.node_key,i.runtime_kind,i.instance_key,i.source_kind FROM compute_runtime_binding b JOIN compute_runtime_instance i ON i.id=b.instance_id JOIN compute_job job ON job.id=b.job_id WHERE job.request_id=? ORDER BY b.id", id));
            result.put("ledgerReplay", false);
            return result;
        });
    }
}
