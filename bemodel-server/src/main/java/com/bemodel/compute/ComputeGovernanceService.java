package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@Profile("compute")
final class ComputeGovernanceService {
    private final ComputeDatabase.Store store;
    private final ComputeEvidenceService evidence;
    private final ObjectMapper json;
    ComputeGovernanceService(ComputeDatabase.Store store, ComputeEvidenceService evidence, ObjectMapper json) {
        this.store = store; this.evidence = evidence; this.json = json;
    }

    Map<String, Object> scan(JsonNode body) { return store.transactions().execute(tx -> scanInTransaction(body)); }

    private Map<String, Object> scanInTransaction(JsonNode body) {
        ComputeEvidenceService.validateRequest(body);
        store.jdbc().queryForMap("SELECT id FROM compute_node WHERE node_key=? FOR UPDATE", body.path("nodeKey").asText());
        var detail = evidence.capture(body);
        long node = detail.snapshot().nodeId();
        // Serialize issue upserts per node; a failed scan leaves neither half a snapshot nor half a review.
        var j = store.jdbc();
        j.update("UPDATE compute_quality_issue SET present=FALSE WHERE node_id=?", node);
        var settings = read(j.queryForObject("SELECT settings FROM rule_set WHERE id=?", String.class, detail.snapshot().ruleSetId()));
        var problems = new LinkedHashMap<String, String>();
        detail.snapshot().manifest().path("issues").forEach(v -> problems.put(v.asText(), v.asText()));
        for (var row : j.queryForList("""
                SELECT d.id,h.deployment_revision_id FROM deployment d JOIN gpu_group g ON g.id=d.group_id
                JOIN hold_period h ON h.id=g.current_hold_id AND h.deployment_id=d.id
                WHERE g.node_id=? AND d.preemptible=TRUE AND NOT EXISTS
                (SELECT 1 FROM deployment_recovery_spec s WHERE s.revision_id=h.deployment_revision_id)
                """, node)) {
            String reason = "DEPLOYMENT:" + row.get("id") + ":RESTORE_CONFIG_MISSING";
            problems.put(reason, reason);
        }
        for (String problem : problems.keySet()) {
            String[] parts = problem.split(":", 3);
            String subject = parts.length >= 3 ? parts[0] + ":" + parts[1] : "NODE:" + node;
            String reason = parts.length >= 3 ? parts[2] : problem;
            String asset = subject.startsWith("GPU:") ? "GPU_OBSERVATION" : subject.startsWith("DEPLOYMENT:") ? "DEPLOYMENT_CONFIG" : "NODE_WATERMARK";
            JsonNode policy = json.createObjectNode();
            for (var candidate : settings.path("dataAssets")) if (asset.equals(candidate.path("asset_code").asText())) policy = candidate;
            String source = policy.path("authoritative_source").asText("PLATFORM_LEDGER");
            String owner = policy.path("owner").asText("平台维护人");
            j.update("""
                    INSERT INTO compute_quality_issue(node_id,subject_key,reason_code,asset_code,owner,source,request_id,snapshot_id)
                    VALUES(?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE
                    owner=VALUES(owner),source=VALUES(source),request_id=VALUES(request_id),snapshot_id=VALUES(snapshot_id),
                    status='OPEN',present=TRUE,occurrences=occurrences+1,last_seen=UTC_TIMESTAMP(6),verified_at=NULL,verified_by=NULL
                    """, node, subject, reason, asset, owner, source, detail.snapshot().requestId(), detail.snapshot().id());
        }
        reviewEvent("QUALITY_SCAN", node, Map.of("snapshotId", detail.snapshot().id(), "issueCount", problems.size()));
        return Map.of("snapshotId", detail.snapshot().id(), "issuesFound", problems.size(), "authorizesExecution", false);
    }

    PageResult<Map<String, Object>> list(int page, int size) {
        var j = store.jdbc();
        return PageResult.of(j.queryForList("SELECT * FROM compute_quality_issue ORDER BY (status='OPEN') DESC,last_seen DESC,id DESC LIMIT ? OFFSET ?", size, (page - 1L) * size),
                j.queryForObject("SELECT COUNT(*) FROM compute_quality_issue", Long.class), page, size);
    }

    Map<String, Object> verify(long id) {
        return store.transactions().execute(tx -> {
            var j = store.jdbc();
            var rows = j.queryForList("SELECT q.*,n.node_key FROM compute_quality_issue q JOIN compute_node n ON n.id=q.node_id WHERE q.id=?", id);
            if (rows.isEmpty()) throw new BizException("治理问题不存在");
            var old = rows.getFirst();
            scanInTransaction(json.createObjectNode().put("nodeKey", old.get("node_key").toString()).put("requestId", ((Number) old.get("request_id")).longValue()));
            var current = j.queryForMap("SELECT * FROM compute_quality_issue WHERE id=? FOR UPDATE", id);
            if (Boolean.TRUE.equals(current.get("present")) || current.get("present") instanceof Number n && n.intValue() != 0)
                return Map.of("resolved", false, "reason", "最新证据仍有此问题，继续阻断", "issue", current);
            j.update("UPDATE compute_quality_issue SET status='RESOLVED',verified_at=UTC_TIMESTAMP(6),verified_by=? WHERE id=?", actor(), id);
            reviewEvent("QUALITY_VERIFIED", ((Number) old.get("node_id")).longValue(), Map.of("issueId", id));
            return Map.of("resolved", true, "issue", j.queryForMap("SELECT * FROM compute_quality_issue WHERE id=?", id));
        });
    }

    private void reviewEvent(String type, long node, Map<String, Object> payload) {
        var body = json.valueToTree(payload); ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("actor", actor());
        store.jdbc().update("INSERT INTO resource_event(source,event_type,subject_kind,subject_id,occurred_at,impact_scope,payload) VALUES('COMPUTE_GOVERNANCE',?,'NODE',?,UTC_TIMESTAMP(6),'{}',?)", type, node, body.toString());
    }
    private String actor() { return Objects.requireNonNullElse(CurrentUser.username(), "system"); }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception e) { throw new IllegalStateException(e); } }
}
