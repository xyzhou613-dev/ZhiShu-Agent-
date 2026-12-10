package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.util.*;

/** Durable operational alerts; acknowledgment never changes workflow or delivery state. */
@Service @Profile("compute")
final class ComputeAlertService {
    private final ComputeDatabase.Store store;
    ComputeAlertService(ComputeDatabase.Store store) { this.store = store; }

    void refreshWorkflow(long id) {
        store.transactions().executeWithoutResult(tx -> {
            var j = store.jdbc();
            var rows = j.queryForList("SELECT * FROM workflow_run WHERE id=? AND managed=TRUE FOR UPDATE", id);
            if (rows.isEmpty()) return;
            var w = rows.getFirst();
            var active = new HashSet<String>();
            boolean waiting = "WAITING".equals(w.get("recovery_state"))
                    || Objects.toString(w.get("last_error"),"").startsWith("WAIT_RESTORE_RESOURCES");
            boolean currentActionProblem = false;
            for (var a : j.queryForList("""
                    SELECT id,action_type,status,workflow_step,workflow_version FROM execution_action
                    WHERE workflow_run_id=? AND status IN ('FAILED','UNKNOWN')
                    """, id)) {
                String type = a.get("action_type").toString();
                String code = ("NOTIFY".equals(type) ? "NOTIFICATION_" : "ACTION_") + a.get("status");
                String key = "action:" + a.get("id") + ":" + code;
                boolean current = Objects.equals(w.get("step"),a.get("workflow_step"))
                        && Objects.equals(w.get("row_version"),a.get("workflow_version"))
                        && List.of("READY","RUNNING").contains(w.get("status"));
                currentActionProblem |= current;
                active.add(key);
                upsert(w,key,((Number)a.get("id")).longValue(),code,current && "FAILED".equals(a.get("status")));
            }
            if (waiting) {
                active.add("recovery:WAITING");
                upsert(w,"recovery:WAITING",null,"RECOVERY_WAITING",false);
            } else if (w.get("last_error") != null && !currentActionProblem) {
                String key = "step:" + w.get("step") + ":ERROR";
                active.add(key);
                upsert(w,key,null,"WORKFLOW_STEP_BLOCKED",true);
            }
            for (var old : j.queryForList("SELECT id,alert_key FROM compute_alert WHERE workflow_id=? AND active=TRUE", id)) {
                if (!active.contains(old.get("alert_key"))) {
                    j.update("UPDATE compute_alert SET active=FALSE,resolved_at=UTC_TIMESTAMP(6) WHERE id=?", old.get("id"));
                    event(w, "ALERT_CLEARED", ((Number) old.get("id")).longValue());
                }
            }
        });
    }

    private void upsert(Map<String, Object> w, String key, Long action, String code, boolean human) {
        var j = store.jdbc();
        var old = j.queryForList("SELECT id,active FROM compute_alert WHERE workflow_id=? AND alert_key=?", w.get("id"), key);
        j.update("""
                INSERT INTO compute_alert(workflow_id,alert_key,request_id,group_id,action_id,reason_code,requires_human)
                VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE occurrences=occurrences+1,last_seen=UTC_TIMESTAMP(6),
                acknowledged_at=IF(active=FALSE,NULL,acknowledged_at),acknowledged_by=IF(active=FALSE,NULL,acknowledged_by),
                requires_human=VALUES(requires_human),active=TRUE,resolved_at=NULL
                """, w.get("id"), key, w.get("request_id"), w.get("group_id"), action, code, human);
        if (old.isEmpty() || Boolean.FALSE.equals(old.getFirst().get("active"))) {
            long alert = j.queryForObject("SELECT id FROM compute_alert WHERE workflow_id=? AND alert_key=?", Long.class, w.get("id"), key);
            event(w, "ALERT_RAISED", alert);
        }
    }

    Map<String, Object> refresh() {
        // Refresh all managed workflows, including terminal failed-notification cancellations.
        // Existing alerts are also revisited after a manual retry repairs a past action.
        var ids = store.jdbc().queryForList("SELECT DISTINCT w.id FROM workflow_run w LEFT JOIN compute_alert a ON a.workflow_id=w.id WHERE w.managed=TRUE AND (w.status NOT IN ('COMPLETED','CANCELLED') OR a.active=TRUE OR EXISTS(SELECT 1 FROM execution_action e WHERE e.workflow_run_id=w.id AND e.status IN ('FAILED','UNKNOWN'))) ORDER BY w.id", Long.class);
        ids.forEach(this::refreshWorkflow);
        return Map.of("workflowsChecked", ids.size(), "unread", unread());
    }
    long unread() { return store.jdbc().queryForObject("SELECT COUNT(*) FROM compute_alert WHERE active=TRUE AND acknowledged_at IS NULL", Long.class); }
    PageResult<Map<String, Object>> list(int page, int size) {
        var j = store.jdbc();
        return PageResult.of(j.queryForList("""
                SELECT a.*,g.group_code,w.step,w.status AS workflow_status,w.recovery_state,w.last_error,w.next_run_at,
                       e.workflow_step AS action_step,e.status AS action_status,e.error_code AS action_error_code,e.idempotency_key AS operation_key,
                       CASE
                         WHEN a.active=FALSE THEN 'NONE'
                         WHEN a.reason_code='RECOVERY_WAITING' THEN 'WAIT_REEVALUATION'
                         WHEN e.status='UNKNOWN' THEN 'RECONCILE'
                         WHEN e.status='FAILED' AND e.retry_allowed=TRUE AND e.workflow_step=w.step
                           AND e.workflow_version=w.row_version AND e.decision_id=w.decision_id
                           AND w.status IN ('READY','RUNNING') THEN 'RETRY'
                         ELSE 'NONE'
                       END AS allowed_operation
                FROM compute_alert a JOIN gpu_group g ON g.id=a.group_id JOIN workflow_run w ON w.id=a.workflow_id
                LEFT JOIN execution_action e ON e.id=a.action_id
                ORDER BY a.active DESC,(a.acknowledged_at IS NULL) DESC,a.last_seen DESC,a.id DESC LIMIT ? OFFSET ?
                """, size, (page - 1L) * size),
                j.queryForObject("SELECT COUNT(*) FROM compute_alert", Long.class), page, size);
    }
    void acknowledge(long id) {
        store.transactions().executeWithoutResult(tx -> {
            var j = store.jdbc();
            var hint = j.queryForList("SELECT workflow_id FROM compute_alert WHERE id=?", id);
            if (hint.isEmpty()) throw new BizException("算力告警不存在");
            // Same lock order as refreshWorkflow.
            var w = j.queryForMap("SELECT * FROM workflow_run WHERE id=? FOR UPDATE", hint.getFirst().get("workflow_id"));
            int changed = j.update("UPDATE compute_alert SET acknowledged_at=UTC_TIMESTAMP(6),acknowledged_by=? WHERE id=? AND acknowledged_at IS NULL", Objects.requireNonNullElse(CurrentUser.username(), "system"), id);
            if (changed == 1) event(w, "ALERT_ACKNOWLEDGED", id);
        });
    }
    private void event(Map<String, Object> w, String type, long id) {
        String actor = Objects.requireNonNullElse(CurrentUser.username(), "system");
        store.jdbc().update("INSERT INTO resource_event(source,event_type,subject_kind,subject_id,causing_decision_id,occurred_at,impact_scope,payload) VALUES('COMPUTE_ALERT',?,'JOB',?,?,UTC_TIMESTAMP(6),'{}',JSON_OBJECT('alertId',?,'actor',?))", type, w.get("job_id"), w.get("decision_id"), id, actor);
    }
}
