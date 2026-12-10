package com.bemodel.compute;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Safe projection of the existing recovery journal for the workbench and request trace. */
final class ComputeRecoveryHistory {
    private static final List<String> STEPS = List.of("RESTORE", "HEALTH_CHECK", "RESUME_TRAFFIC", "RESTORED_NOTICE");

    private ComputeRecoveryHistory() {}

    static Map<String, Object> read(JdbcTemplate jdbc, long workflowId) {
        var recovery = jdbc.queryForMap("""
                SELECT w.id AS workflow_id,w.step,w.status,w.last_error,w.next_run_at,w.recovery_state,w.group_id,
                       g.group_code,w.original_deployment_id,w.original_hold_id,w.restore_revision_id,
                       r.version AS restore_revision_version,w.restore_spec_id,c.as_of AS closure_at,
                       booked.occurred_at AS reserved_at,booking.workflow_id AS restore_reservation_workflow_id,
                       h.id AS restored_hold_id,h.deployment_revision_id AS restored_revision_id,h.started_at AS hold_started_at
                FROM workflow_run w
                JOIN gpu_group g ON g.id=w.group_id
                JOIN deployment_revision r ON r.id=w.restore_revision_id
                LEFT JOIN decision c ON c.id=w.last_closure_decision_id
                LEFT JOIN compute_restore_reservation booking ON booking.workflow_id=w.id
                LEFT JOIN resource_event booked ON booked.id=(
                    SELECT MAX(e.id) FROM resource_event e WHERE e.source='COMPUTE_WORKFLOW'
                      AND e.event_type='WORKFLOW_RESTORE_RESERVED' AND e.subject_kind='JOB'
                      AND e.subject_id=w.job_id AND e.causing_decision_id=w.decision_id)
                LEFT JOIN resource_event applied ON applied.id=(
                    SELECT MAX(e.id) FROM resource_event e WHERE e.source='COMPUTE_WORKFLOW'
                      AND e.event_type='WORKFLOW_RESTORE_HOLD_ESTABLISHED' AND e.subject_kind='JOB'
                      AND e.subject_id=w.job_id AND e.causing_decision_id=w.decision_id)
                LEFT JOIN hold_period h ON h.id=COALESCE(
                    CAST(JSON_UNQUOTE(JSON_EXTRACT(applied.payload,'$.restoredHoldId')) AS UNSIGNED),
                    (SELECT hp.id FROM hold_period hp WHERE hp.group_id=w.group_id
                      AND hp.deployment_id=w.original_deployment_id AND hp.deployment_revision_id=w.restore_revision_id
                      AND hp.started_at<=applied.occurred_at AND (hp.ended_at IS NULL OR hp.ended_at>applied.occurred_at)
                      ORDER BY hp.started_at DESC,hp.id DESC LIMIT 1))
                WHERE w.id=?
                """, workflowId);
        var actions = jdbc.queryForList("""
                SELECT a.id AS action_id,
                       CASE a.workflow_step WHEN 'ABORT_HEALTH' THEN 'HEALTH_CHECK'
                                            WHEN 'ABORT_RESUME' THEN 'RESUME_TRAFFIC'
                                            ELSE a.workflow_step END AS step,
                       a.status,a.error_code,a.started_at,a.finished_at,a.updated_at AS occurred_at,
                       CASE a.workflow_step
                         WHEN 'RESTORE' THEN JSON_EXTRACT(a.receipt,'$.running')=CAST('true' AS JSON)
                           AND JSON_EXTRACT(a.receipt,'$.restoreRevisionId')=w.restore_revision_id
                         WHEN 'HEALTH_CHECK' THEN JSON_EXTRACT(a.receipt,'$.healthy')=CAST('true' AS JSON)
                         WHEN 'ABORT_HEALTH' THEN JSON_EXTRACT(a.receipt,'$.healthy')=CAST('true' AS JSON)
                         WHEN 'RESUME_TRAFFIC' THEN JSON_EXTRACT(a.receipt,'$.acceptingTraffic')=CAST('true' AS JSON)
                         WHEN 'ABORT_RESUME' THEN JSON_EXTRACT(a.receipt,'$.acceptingTraffic')=CAST('true' AS JSON)
                         WHEN 'RESTORED_NOTICE' THEN JSON_EXTRACT(a.receipt,'$.delivered')=CAST('true' AS JSON)
                       END AS confirmed
                FROM execution_action a JOIN workflow_run w ON w.id=a.workflow_run_id
                WHERE w.id=? AND a.target_kind='DEPLOYMENT' AND a.target_id=w.original_deployment_id
                  AND a.workflow_step IN ('RESTORE','HEALTH_CHECK','ABORT_HEALTH','RESUME_TRAFFIC','ABORT_RESUME','RESTORED_NOTICE')
                ORDER BY a.id DESC
                """, workflowId);
        var stages = new ArrayList<Map<String, Object>>();
        boolean waiting = "WAITING".equals(recovery.get("recovery_state"));
        boolean finished = List.of("COMPLETED", "CANCELLED").contains(recovery.get("status"));
        var reservation = new LinkedHashMap<String, Object>();
        reservation.put("step", "RESTORE_RESERVATION");
        boolean reserved = recovery.get("reserved_at") != null;
        reservation.put("status", reserved ? "SUCCEEDED" : waiting ? "WAIT_RESOURCE" : finished ? "NOT_APPLICABLE" : "PENDING");
        reservation.put("occurred_at", reserved ? recovery.get("reserved_at") : waiting ? recovery.get("closure_at") : null);
        stages.add(reservation);
        for (String step : STEPS) {
            var action = actions.stream().filter(row -> step.equals(row.get("step"))).findFirst();
            if (action.isEmpty()) {
                stages.add(Map.of("step", step, "status", finished ? "NOT_APPLICABLE" : "PENDING"));
                continue;
            }
            var stage = action.get();
            Object confirmation = stage.remove("confirmed");
            if ("SUCCEEDED".equals(stage.get("status"))
                    && !Boolean.TRUE.equals(confirmation) && !(confirmation instanceof Number n && n.intValue() == 1)) {
                stage.put("status", "UNCONFIRMED");
            }
            stages.add(stage);
        }
        recovery.remove("closure_at");
        recovery.put("stages", stages);
        return recovery;
    }
}
