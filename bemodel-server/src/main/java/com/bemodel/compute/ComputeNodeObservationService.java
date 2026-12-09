package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
@Profile("compute")
final class ComputeNodeObservationService {
    private static final Logger LOG = LoggerFactory.getLogger(ComputeNodeObservationService.class);
    private static final Instant FIRST_TIMESTAMP = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant LAST_TIMESTAMP = Instant.parse("9999-12-31T23:59:59.999999Z");
    private static final Set<String> FIELDS = Set.of("subjectId", "resourceId", "eventType",
            "timestamp", "value", "source", "localIndex", "status", "errorCode", "testOnly");

    private enum Event {
        GPU("GPU", "GPU_OBSERVATION"),
        NODE_WATERMARK("NODE", "NODE_WATERMARK"),
        CONTAINER("CONTAINER", "RESOURCE_USAGE_LOG"),
        HEARTBEAT("HEARTBEAT", "NODE_WATERMARK");

        final String subjectKind;
        final String assetCode;

        Event(String subjectKind, String assetCode) {
            this.subjectKind = subjectKind;
            this.assetCode = assetCode;
        }
    }

    record Receipt(long observationId, Instant observedAt, Instant validUntil, String status, String sourceKind) {}
    private record Report(long nodeId, String resourceId, Event event, Instant observedAt, String source,
                          String sourceKind, Integer localIndex, String status, String errorCode, JsonNode value) {}

    private final ComputeDatabase.Store store;
    private final ComputeReleaseBridge releases;
    private final ObjectMapper json;

    ComputeNodeObservationService(ComputeDatabase.Store store, ComputeReleaseBridge releases, ObjectMapper json) {
        this.store = store;
        this.releases = releases;
        this.json = json;
    }

    Receipt ingest(JsonNode body) {
        Instant receivedAt = ComputeEvidenceService.now();
        try {
            Report report = parse(body, receivedAt);
            return store.transactions().execute(tx -> save(report, receivedAt));
        } catch (BizException e) {
            auditRejection(body, e.getMessage());
            throw e;
        }
    }

    private Report parse(JsonNode body, Instant receivedAt) {
        if (body == null || !body.isObject()) throw new BizException("INVALID_REPORT：上报体必须是 JSON 对象");
        fields(body, FIELDS);
        long nodeId = integer(body, "subjectId", 1, Long.MAX_VALUE);
        String resourceId = text(body, "resourceId", 255);
        String source = text(body, "source", 128);
        String eventType = text(body, "eventType", 24);
        Event event;
        try {
            event = Event.valueOf(eventType);
        } catch (IllegalArgumentException e) {
            throw new BizException("INVALID_EVENT_TYPE：" + eventType);
        }
        Instant at;
        try {
            at = OffsetDateTime.parse(text(body, "timestamp", 40)).toInstant();
        } catch (DateTimeParseException e) {
            throw new BizException("INVALID_TIMESTAMP：时间戳必须为带时区的 ISO-8601");
        }
        at = at.truncatedTo(ChronoUnit.MICROS);
        if (at.isBefore(FIRST_TIMESTAMP) || at.isAfter(receivedAt)) {
            throw new BizException("TIMESTAMP_OUT_OF_RANGE：采集时间超出有效范围或晚于服务端时间");
        }

        Integer index = null;
        if (event == Event.GPU) {
            if (resourceId.length() > 80) throw new BizException("INVALID_FIELD：GPU resourceId 长度超限");
            index = (int) integer(body, "localIndex", 0, Short.MAX_VALUE);
        } else if (body.has("localIndex")) {
            throw new BizException("INVALID_FIELD：localIndex 仅用于 GPU 观测");
        }
        boolean testOnly = body.has("testOnly") && flag(body, "testOnly");
        String status = body.has("status") ? text(body, "status", 5) : "OK";
        if (!Set.of("OK", "ERROR").contains(status)) throw new BizException("INVALID_STATUS：仅支持 OK 或 ERROR");
        if (!body.has("value")) throw new BizException("MISSING_FIELD：value");
        JsonNode value = body.get("value");
        String errorCode = null;
        if ("ERROR".equals(status)) {
            if (!value.isNull()) throw new BizException("INVALID_VALUE：采集失败须显式传 value=null");
            errorCode = text(body, "errorCode", 64);
            if (!errorCode.matches("[A-Z][A-Z0-9_]{0,63}")) {
                throw new BizException("INVALID_FIELD：errorCode 必须为大写结构化原因码");
            }
        } else if (!value.isObject() || body.has("errorCode")) {
            throw new BizException("INVALID_VALUE：采集成功须提供值对象");
        }
        return new Report(nodeId, resourceId, event, at, source, testOnly ? "SIMULATED" : "CONNECTED",
                index, status, errorCode, value);
    }

    private Receipt save(Report report, Instant receivedAt) {
        var j = store.jdbc();
        var nodes = j.queryForList("""
                SELECT node_key,memory_capacity_bytes,temporary_capacity_bytes,persistent_capacity_bytes
                FROM compute_node WHERE id=? FOR SHARE
                """, report.nodeId());
        if (nodes.isEmpty()) throw new BizException("UNKNOWN_NODE：找不到上报节点");
        var node = nodes.getFirst();
        Map<String, Object> gpu = Map.of();
        Long subjectId = report.nodeId();
        if (report.event() == Event.GPU) {
            var cards = j.queryForList("""
                    SELECT id,node_id,gpu_uuid,gpu_index,vram_bytes FROM gpu_device WHERE gpu_uuid=? FOR SHARE
                    """, report.resourceId());
            if (cards.isEmpty() || !report.resourceId().equals(cards.getFirst().get("gpu_uuid"))) {
                throw new BizException("UNKNOWN_GPU：GPU UUID 未登记");
            }
            gpu = cards.getFirst();
            if (number(gpu, "node_id") != report.nodeId()) throw new BizException("GPU_NODE_MISMATCH：GPU 不属于上报节点");
            if (number(gpu, "gpu_index") != report.localIndex()) throw new BizException("GPU_INDEX_MISMATCH：本地卡号与 UUID 不匹配");
            subjectId = number(gpu, "id");
        } else if (report.event() == Event.CONTAINER) {
            subjectId = null;
        } else if (!report.resourceId().equals(node.get("node_key"))) {
            throw new BizException("NODE_RESOURCE_MISMATCH：资源编号须为上报节点的 nodeKey");
        }

        long age = sourceMaxAge(report);
        JsonNode value = report.value();
        if ("OK".equals(report.status())) validateValue(report.event(), value, node, gpu);

        var keyFields = json.createArrayNode().add(report.nodeId()).add(report.source()).add(report.event().name())
                .add(report.resourceId()).add(report.observedAt().toString());
        String key = ComputeReleaseBridge.hash(keyFields.toString());
        Instant validUntil = report.observedAt().plusSeconds(Math.min(age,
                ChronoUnit.SECONDS.between(report.observedAt(), LAST_TIMESTAMP)));
        String kind = report.event().subjectKind;
        j.update("""
                INSERT INTO resource_observation(node_id,source_subject_kind,source_subject_key,subject_kind,subject_id,
                    source,observed_at,received_at,valid_until,status,values_json,error_detail,ingest_key,ingest_source_kind)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,UNHEX(?),?)
                ON DUPLICATE KEY UPDATE id=id
                """, report.nodeId(), kind, report.resourceId(), subjectId == null ? null : kind, subjectId,
                report.source(), utc(report.observedAt()), utc(receivedAt), utc(validUntil), report.status(),
                value.isNull() ? null : value.toString(), report.errorCode(), key, report.sourceKind());
        var existing = j.queryForMap("""
                SELECT id,status,values_json,error_detail,valid_until,ingest_source_kind
                FROM resource_observation WHERE ingest_key=UNHEX(?) FOR UPDATE
                """, key);
        JsonNode stored = existing.get("values_json") == null ? json.nullNode() : read(existing.get("values_json").toString());
        if (!report.status().equals(existing.get("status")) || !report.sourceKind().equals(existing.get("ingest_source_kind"))
                || !Objects.equals(report.errorCode(), existing.get("error_detail")) || !read(value.toString()).equals(stored)) {
            throw new BizException("OBSERVATION_CONFLICT：同一采集标识已存在不同内容");
        }
        Instant expires = ((LocalDateTime) existing.get("valid_until")).toInstant(ZoneOffset.UTC);
        return new Receipt(number(existing, "id"), report.observedAt(), expires, report.status(), report.sourceKind());
    }

    private long sourceMaxAge(Report report) {
        var rows = store.jdbc().queryForList("""
                SELECT s.settings, JSON_EXTRACT(v.definition,'$.parameters.maxAgeSeconds') AS max_age
                FROM active_rule_set p JOIN rule_set s ON s.id=p.rule_set_id
                JOIN rule_set_member m ON m.rule_set_id=s.id AND m.rule_code='R-11'
                JOIN rule_version v ON v.id=m.rule_version_id WHERE p.id=1
                """);
        if (rows.isEmpty()) throw new BizException("SOURCE_POLICY_UNAVAILABLE：请先发布并同步采集来源和 R-11");
        var active = rows.getFirst();
        JsonNode policy = ComputeEvidenceService.configuredPolicy(read(active.get("settings").toString()), report.event().assetCode);
        if (!report.source().equals(policy.path("authoritative_source").asText())
                || ComputeSimulatorService.SOURCE.equals(report.source()) || "A800_DEMO_FIXTURE".equals(report.source())) {
            throw new BizException("SOURCE_MISMATCH：上报来源与已发布的采集来源不匹配");
        }
        if (!report.sourceKind().equals(policy.path("source_kind").asText())) {
            throw new BizException("SOURCE_KIND_MISMATCH：真实和测试上报须对应各自已发布的来源类型");
        }
        long ruleAge = active.get("max_age") == null ? 0 : read(active.get("max_age").toString()).asLong();
        if (ruleAge <= 0) throw new BizException("SOURCE_POLICY_UNAVAILABLE：R-11 缺少有效时效配置");
        return ComputeEvidenceService.maxAgeSeconds(policy, ruleAge);
    }

    private void validateValue(Event event, JsonNode value, Map<String, Object> node, Map<String, Object> gpu) {
        switch (event) {
            case GPU -> {
                fields(value, Set.of("healthy", "occupied", "utilizationPercent", "vramUsedBytes"));
                flag(value, "healthy");
                flag(value, "occupied");
                if (value.has("utilizationPercent")) integer(value, "utilizationPercent", 0, 100);
                if (value.has("vramUsedBytes")) integer(value, "vramUsedBytes", 0, number(gpu, "vram_bytes"));
            }
            case NODE_WATERMARK -> {
                fields(value, Set.of("memoryUsedBytes", "temporaryUsedBytes", "persistentUsedBytes"));
                integer(value, "memoryUsedBytes", 0, number(node, "memory_capacity_bytes"));
                integer(value, "temporaryUsedBytes", 0, number(node, "temporary_capacity_bytes"));
                integer(value, "persistentUsedBytes", 0, number(node, "persistent_capacity_bytes"));
            }
            case CONTAINER -> {
                fields(value, Set.of("running"));
                flag(value, "running");
            }
            case HEARTBEAT -> {
                fields(value, Set.of("alive"));
                flag(value, "alive");
            }
        }
    }

    private void auditRejection(JsonNode body, String reason) {
        JsonNode source = body == null ? json.nullNode() : body.path("source");
        String reportedSource = source.isTextual() && source.textValue().length() <= 128 ? source.textValue() : "";
        try {
            releases.audit("NODE_OBSERVATION_REJECTED", "node-observation", Map.of("source", reportedSource, "reason", reason));
        } catch (RuntimeException e) {
            LOG.warn("节点观测拒收审计写入失败", e);
        }
    }

    private static void fields(JsonNode node, Set<String> allowed) {
        for (var names = node.fieldNames(); names.hasNext(); ) {
            if (!allowed.contains(names.next())) throw new BizException("UNKNOWN_FIELD：包含未支持的字段");
        }
    }

    private static JsonNode required(JsonNode body, String key) {
        JsonNode value = body.get(key);
        if (value == null || value.isNull()) throw new BizException("MISSING_FIELD：" + key);
        return value;
    }

    private static String text(JsonNode body, String key, int limit) {
        JsonNode value = required(body, key);
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > limit
                || !value.textValue().equals(value.textValue().strip())
                || value.textValue().chars().anyMatch(Character::isISOControl)) {
            throw new BizException("INVALID_FIELD：" + key);
        }
        return value.textValue();
    }

    private static long integer(JsonNode body, String key, long min, long max) {
        JsonNode value = required(body, key);
        if (!value.isIntegralNumber()) throw new BizException("INVALID_FIELD：" + key + " 必须是整数");
        if (!value.canConvertToLong() || value.longValue() < min || value.longValue() > max) {
            throw new BizException("VALUE_OUT_OF_RANGE：" + key);
        }
        return value.longValue();
    }

    private static boolean flag(JsonNode body, String key) {
        JsonNode value = required(body, key);
        if (!value.isBoolean()) throw new BizException("INVALID_FIELD：" + key + " 必须是布尔值");
        return value.booleanValue();
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("节点观测或来源登记 JSON 损坏", e);
        }
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
