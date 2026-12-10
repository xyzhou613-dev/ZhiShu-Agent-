package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.BizException;
import com.bemodel.common.PageResult;
import com.bemodel.llm.DeepSeekClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 算力助手：把自然语言问题接到已有查询、草稿规划和受控动作上。
 *
 * <p>回答只复述后端返回值，不生成“已批准/已启动”等结论；事实段附带申请、决策、快照、告警编号，
 * 便于回到追溯页核对。提交、停止和取消均须二次确认，并沿用 M-16 的授权。</p>
 */
@Service
@Profile("compute")
final class ComputeAssistantService {

    private static final Set<String> INTENTS = Set.of("GROUPS", "REQUEST", "WORKFLOW", "JOB", "QUEUE",
            "ALERTS", "GOVERNANCE", "TRACE", "STOP_WORKFLOW", "CANCEL_REQUEST", "UNKNOWN");

    private final ComputeGroupQuery groups;
    private final ComputeRequestService requests;
    private final ComputeWorkflowService workflows;
    private final ComputeQueueService queue;
    private final ComputeAlertService alerts;
    private final ComputeGovernanceService governance;
    private final ComputeTraceService traces;
    private final ComputeRuntimeSettings settings;
    private final ComputeDatabase.Store store;
    private final DeepSeekClient llm;
    private final ObjectMapper json;
    private final ComputeKnowledgeService knowledge;
    private final ComputeAssistantPlanning planning;

    ComputeAssistantService(ComputeGroupQuery groups, ComputeRequestService requests, ComputeWorkflowService workflows,
                            ComputeQueueService queue, ComputeAlertService alerts, ComputeGovernanceService governance,
                            ComputeTraceService traces, ComputeRuntimeSettings settings, ComputeDatabase.Store store,
                            DeepSeekClient llm, ObjectMapper json, ComputeKnowledgeService knowledge,
                            ComputeAssistantPlanning planning) {
        this.groups = groups;
        this.requests = requests;
        this.workflows = workflows;
        this.queue = queue;
        this.alerts = alerts;
        this.governance = governance;
        this.traces = traces;
        this.settings = settings;
        this.store = store;
        this.llm = llm;
        this.json = json;
        this.knowledge = knowledge;
        this.planning = planning;
    }

    private record Answer(String intent, Long id, String text, Object facts, List<Map<String, Object>> citations,
                          boolean needsConfirmation) {
    }

    Map<String, Object> ask(String question) {
        return ask(question, null);
    }

    Map<String, Object> ask(String question, JsonNode draft) {
        String text = question == null ? "" : question.trim();
        if (draft != null) return planning.ask(text, draft);
        var parsed = ComputeAssistantRouter.parse(text);
        if ("REQUEST_DRAFT".equals(parsed.intent())) return planning.ask(text, null);
        String mode = "RULE";
        if (parsed.modelEligible()) {
            if (llm.enabled()) {
                var byModel = classify(text);
                if (byModel != null) {
                    parsed = byModel;
                    mode = "LLM";
                } else {
                    mode = "LLM_FALLBACK";
                }
            } else {
                mode = "DISABLED";
            }
        }
        Answer answer = parsed.clarify() != null
                ? new Answer(ComputeAssistantRouter.UNKNOWN, null, parsed.clarify(), Map.of("allowed", true), List.of(), false)
                : "KNOWLEDGE".equals(parsed.intent()) ? knowledgeAnswer(text) : dispatch(parsed);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("question", text);
        result.put("intent", answer.intent());
        Map<String, Object> params = new LinkedHashMap<>();
        if (answer.id() != null) params.put("id", answer.id());
        result.put("params", params);
        result.put("answer", answer.text());
        result.put("facts", answer.facts());
        result.put("citations", answer.citations());
        result.put("needsConfirmation", answer.needsConfirmation());
        result.put("action", answer.needsConfirmation() ? Map.of("intent", answer.intent(), "id", answer.id()) : null);
        result.put("llm", mode);
        result.put("authorizesExecution", false);
        return result;
    }

    private Answer dispatch(ComputeAssistantRouter.Parsed parsed) {
        return switch (parsed.intent()) {
            case "GROUPS" -> groupStatus();
            case "REQUEST" -> requestStatus(parsed.id());
            case "WORKFLOW" -> workflowStatus(parsed.id());
            case "JOB" -> jobStatus(parsed.id());
            case "QUEUE" -> queueStatus();
            case "ALERTS" -> alertStatus();
            case "GOVERNANCE" -> governanceStatus();
            case "TRACE" -> traceStatus(parsed.id());
            case "STOP_WORKFLOW" -> pendingStop(parsed.id());
            case "CANCEL_REQUEST" -> pendingCancel(parsed.id());
            default -> new Answer(ComputeAssistantRouter.UNKNOWN, null, "暂未识别该问题，请换一种说法。",
                    Map.of("allowed", true), List.of(), false);
        };
    }

    private Answer knowledgeAnswer(String question) {
        if (!allowed(ComputeOperation.KNOWLEDGE_QUERY)) return denied(ComputeOperation.KNOWLEDGE_QUERY);
        String query = question.length() > 200 ? question.substring(0, 200) : question;
        if (question.contains("规则说明") && !question.matches("(?is).*R-\\d{2}.*")) query = "";
        var result = knowledge.search(query, question.contains("规则说明") ? "RULE" : "");
        var articles = result.articles().stream().limit(4).toList();
        String text = articles.isEmpty() ? "未找到匹配的算力知识。可到算力知识页查看规则说明、恢复手册和故障处理。"
                : articles.stream().map(a -> a.title() + "（文档 " + a.documentVersion() + "，适用 " + a.policyVersion() + "）："
                    + a.sections().stream().map(s -> s.title() + "：" + s.text()).collect(java.util.stream.Collectors.joining("\n")))
                    .collect(java.util.stream.Collectors.joining("\n\n"));
        text += "\n说明文档不代表当前生效规则或实时状态；执行依据以正式决策、固定快照和账本为准。";
        var citations = articles.stream().map(a -> Map.<String, Object>of("kind", "KNOWLEDGE", "id", a.id(),
                "documentVersion", a.documentVersion(), "policyVersion", a.policyVersion(), "sources", a.sources())).toList();
        return new Answer("KNOWLEDGE", null, text, Map.of("version", result.version(), "articles", articles,
                "total", result.articles().size(), "applicability", result.applicability()), citations, false);
    }

    private Answer groupStatus() {
        if (!allowed(ComputeOperation.RESOURCE_QUERY)) return denied(ComputeOperation.RESOURCE_QUERY);
        var rows = groups.groups(settings.nodeKey(), java.time.Instant.now());
        var facts = new ArrayList<Map<String, Object>>();
        var citations = new ArrayList<Map<String, Object>>();
        StringBuilder text = new StringBuilder("节点 " + settings.nodeKey() + " 共 " + rows.size() + " 个卡组，可直接分配 "
                + rows.stream().filter(ComputeGroupQuery.Group::directlyAllocatable).count() + " 个。");
        for (var group : rows) {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("group", group.code());
            fact.put("groupId", group.groupId());
            fact.put("holder", group.holder() == null ? "空闲"
                    : group.holder().kind() + " #" + group.holder().id()
                    + (group.holder().name() == null ? "" : " " + group.holder().name()));
            fact.put("pending", group.reservation() == null ? "无"
                    : "预留 #" + group.reservation().allocationId() + "（申请 #" + group.reservation().requestId() + "）");
            fact.put("directlyAllocatable", group.directlyAllocatable());
            fact.put("reasons", group.reasons());
            fact.put("ledgerAvailable", group.ledgerAvailable());
            facts.add(fact);
            citations.add(Map.of("kind", "GROUP", "id", group.groupId()));
            text.append(" ").append(group.code()).append("：").append(fact.get("holder"))
                    .append("，待生效").append(fact.get("pending"))
                    .append(group.directlyAllocatable() ? "，可直接分配" : "，不可直接分配：" + String.join("、", group.reasons()));
            text.append("。");
        }
        text.append(" 预留不等于实际持有，是否可执行以正式决策和账本为准。");
        return new Answer("GROUPS", null, text.toString(), Map.of("groups", facts), citations, false);
    }

    private Answer requestStatus(Long id) {
        if (!allowed(ComputeOperation.REQUEST_QUERY)) return denied(ComputeOperation.REQUEST_QUERY);
        var detail = requests.detail(requireId(id, "申请"));
        var request = detail.request();
        var jobs = detail.jobs().stream().map(job -> {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("id", job.id());
            fact.put("status", job.status());
            fact.put("gpuCount", job.effectiveGpuCount());
            return fact;
        }).toList();
        String text = "申请 #" + request.id() + " 当前状态 " + request.status() + "，申请 " + request.requestedGpuCount()
                + " 张卡，共 " + jobs.size() + " 个作业"
                + (jobs.isEmpty() ? "。" : "：" + jobs.stream().map(j -> "#" + j.get("id") + " " + j.get("status")).toList() + "。")
                + " 是否已获批准以正式决策记录为准。";
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("requestId", request.id());
        facts.put("status", request.status());
        facts.put("requestedGpuCount", request.requestedGpuCount());
        facts.put("submittedAt", String.valueOf(request.submittedAt()));
        facts.put("jobs", jobs);
        var citations = new ArrayList<Map<String, Object>>();
        citations.add(Map.of("kind", "REQUEST", "id", request.id()));
        jobs.forEach(j -> citations.add(Map.of("kind", "JOB", "id", j.get("id"))));
        return new Answer("REQUEST", request.id(), text, facts, citations, false);
    }

    private Answer workflowStatus(Long id) {
        if (!allowed(ComputeOperation.WORKFLOW_QUERY)) return denied(ComputeOperation.WORKFLOW_QUERY);
        var w = workflows.detail(requireId(id, "流程"));
        @SuppressWarnings("unchecked")
        var actions = (List<Map<String, Object>>) w.getOrDefault("actions", List.of());
        String text = "流程 #" + w.get("id") + " 当前步骤 " + w.get("step") + "，状态 " + w.get("status")
                + "，恢复状态 " + Objects.toString(w.get("recovery_state"), "无")
                + "，共 " + actions.size() + " 个动作"
                + (w.get("last_error") == null ? "。" : "；最近错误：" + w.get("last_error") + "。")
                + " 步骤推进以流程记录和动作回执为准。";
        Map<String, Object> facts = new LinkedHashMap<>();
        for (String key : List.of("id", "request_id", "job_id", "group_id", "step", "status", "desired_state",
                "recovery_state", "last_error", "end_reason", "row_version")) {
            if (w.get(key) != null) facts.put(key, w.get(key));
        }
        facts.put("actions", actions);
        var citations = new ArrayList<Map<String, Object>>();
        citations.add(Map.of("kind", "WORKFLOW", "id", w.get("id")));
        if (w.get("decision_id") != null) citations.add(Map.of("kind", "DECISION", "id", w.get("decision_id")));
        return new Answer("WORKFLOW", ((Number) w.get("id")).longValue(), text, facts, citations, false);
    }

    private Answer jobStatus(Long id) {
        if (!allowed(ComputeOperation.REQUEST_QUERY)) return denied(ComputeOperation.REQUEST_QUERY);
        long job = requireId(id, "作业");
        var rows = store.jdbc().queryForList("SELECT j.*,r.status AS request_status FROM compute_job j JOIN compute_request r ON r.id=j.request_id WHERE j.id=?", job);
        if (rows.isEmpty()) throw new BizException("作业不存在");
        var row = rows.getFirst();
        var workflows = store.jdbc().queryForList("SELECT id,step,status FROM workflow_run WHERE job_id=? AND managed=TRUE ORDER BY id DESC", job);
        String text = "作业 #" + job + " 属于申请 #" + row.get("request_id") + "，状态 " + row.get("status")
                + "，有效卡数 " + row.get("effective_gpu_count")
                + (workflows.isEmpty() ? "，暂无受管流程。" : "，流程 #" + workflows.getFirst().get("id") + " 在 " + workflows.getFirst().get("step") + "。")
                + " 作业运行状态不等于已获批准。";
        Map<String, Object> facts = new LinkedHashMap<>();
        for (String key : List.of("id", "request_id", "status", "effective_gpu_count", "created_at", "started_at", "ended_at")) {
            if (row.get(key) != null) facts.put(key, row.get(key));
        }
        facts.put("workflows", workflows);
        var citations = new ArrayList<Map<String, Object>>();
        citations.add(Map.of("kind", "JOB", "id", job));
        citations.add(Map.of("kind", "REQUEST", "id", row.get("request_id")));
        return new Answer("JOB", job, text, facts, citations, false);
    }

    private Answer queueStatus() {
        if (!allowed(ComputeOperation.QUEUE_QUERY)) return denied(ComputeOperation.QUEUE_QUERY);
        PageResult<ComputeQueueService.Entry> page = queue.list(settings.nodeKey(), "WAITING", 1, 20);
        var waiting = page.getList();
        var facts = waiting.stream().map(entry -> {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("requestId", entry.requestId());
            fact.put("targetGroup", entry.targetGroupCode());
            fact.put("priority", entry.priority());
            fact.put("position", entry.position());
            fact.put("head", entry.head());
            fact.put("reason", entry.reasonCode());
            return fact;
        }).toList();
        String text = "当前节点待调度队列共 " + page.getTotal() + " 条"
                + (waiting.isEmpty() ? "。" : "，队首为申请 #" + waiting.getFirst().requestId()
                + "（目标 " + Objects.toString(waiting.getFirst().targetGroupCode(), "未定")
                + "，原因 " + Objects.toString(waiting.getFirst().reasonCode(), "无") + "）。")
                + " 入队不等于已预留，仍要经过正式决策和事务预留。";
        var citations = waiting.stream().map(entry -> Map.<String, Object>of("kind", "REQUEST", "id", entry.requestId())).toList();
        return new Answer("QUEUE", null, text, Map.of("total", page.getTotal(), "entries", facts), citations, false);
    }

    private Answer alertStatus() {
        if (!allowed(ComputeOperation.ACTION_RESULT_QUERY)) return denied(ComputeOperation.ACTION_RESULT_QUERY);
        long unread = alerts.unread();
        var page = alerts.list(1, 20);
        var active = page.getList().stream().filter(row -> truthy(row.get("active"))).toList();
        var facts = active.stream().map(row -> {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("id", row.get("id"));
            fact.put("reason", row.get("reason_code"));
            fact.put("requestId", row.get("request_id"));
            fact.put("workflowId", row.get("workflow_id"));
            fact.put("step", row.get("step"));
            fact.put("acknowledged", row.get("acknowledged_at") != null);
            return fact;
        }).toList();
        String text = "当前未读告警 " + unread + " 条，仍需处理 " + active.size() + " 条"
                + (active.isEmpty() ? "。" : "：" + active.stream().limit(3)
                .map(row -> row.get("reason_code") + "（申请 " + row.get("request_id") + "/流程 " + row.get("workflow_id") + "）").toList() + "。")
                + " 已读只表示维护人员看过，不代表通知投递成功或资源已恢复。";
        var citations = active.stream().map(row -> Map.<String, Object>of("kind", "ALERT", "id", row.get("id"))).toList();
        return new Answer("ALERTS", null, text, Map.of("unread", unread, "active", facts), citations, false);
    }

    private Answer governanceStatus() {
        if (!allowed(ComputeOperation.EVIDENCE_QUERY)) return denied(ComputeOperation.EVIDENCE_QUERY);
        var page = governance.list(1, 20);
        var open = page.getList().stream().filter(row -> "OPEN".equals(row.get("status"))).toList();
        var owners = new LinkedHashMap<String, Long>();
        open.forEach(row -> owners.merge(Objects.toString(row.get("owner"), "未登记"), 1L, Long::sum));
        var facts = open.stream().map(row -> {
            Map<String, Object> fact = new LinkedHashMap<>();
            fact.put("id", row.get("id"));
            fact.put("subject", row.get("subject_key"));
            fact.put("reason", row.get("reason_code"));
            fact.put("owner", row.get("owner"));
            fact.put("source", row.get("source"));
            fact.put("occurrences", row.get("occurrences"));
            return fact;
        }).toList();
        String text = "治理问题共 " + page.getTotal() + " 条，未关闭 " + open.size() + " 条"
                + (open.isEmpty() ? "。" : "；负责人分布：" + owners + "。重新采集的事实合格后才能核实关闭，关闭问题不会直接释放资源。");
        var citations = open.stream().map(row -> Map.<String, Object>of("kind", "ISSUE", "id", row.get("id"))).toList();
        return new Answer("GOVERNANCE", null, text, Map.of("total", page.getTotal(), "open", facts), citations, false);
    }

    private Answer traceStatus(Long id) {
        if (!allowed(ComputeOperation.REQUEST_QUERY)) return denied(ComputeOperation.REQUEST_QUERY);
        var trace = traces.request(requireId(id, "申请"));
        var request = (Map<String, Object>) trace.get("request");
        var decisions = (List<Map<String, Object>>) trace.getOrDefault("decisions", List.of());
        var current = decisions.stream().filter(row -> truthy(row.get("current"))).toList();
        String text = "申请 #" + request.get("id") + " 的链路：正式决策 " + decisions.size() + " 条"
                + (current.isEmpty() ? "" : "（当前 " + current.stream()
                .map(row -> row.get("kind") + "/" + row.get("outcome")).toList() + "）")
                + "，规则结果 " + size(trace, "checks") + " 条，证据关联 " + size(trace, "evidenceLinks")
                + " 条，封存快照 " + size(trace, "snapshots") + " 份，当时事实 " + size(trace, "evidence")
                + " 条，流程 " + size(trace, "workflows") + " 条，动作 " + size(trace, "actions")
                + " 条，事件 " + size(trace, "events") + " 条。快照是决策当时的封存数据，当前账本不等于历史回放。";
        Map<String, Object> facts = new LinkedHashMap<>();
        var requestFacts = new LinkedHashMap<String,Object>();
        for (String key : List.of("id", "project_id", "task_type_id", "requested_gpu_count", "status", "submitted_at")) requestFacts.put(key, request.get(key));
        facts.put("request", requestFacts);
        facts.put("counts", Map.of("decisions", decisions.size(), "checks", size(trace, "checks"),
                "evidenceLinks", size(trace, "evidenceLinks"), "snapshots", size(trace, "snapshots"),
                "evidence", size(trace, "evidence"), "workflows", size(trace, "workflows"),
                "actions", size(trace, "actions"), "events", size(trace, "events")));
        var citations = new ArrayList<Map<String, Object>>();
        citations.add(Map.of("kind", "REQUEST", "id", request.get("id")));
        decisions.stream().limit(5).forEach(row -> citations.add(Map.of("kind", "DECISION", "id", row.get("id"))));
        ((List<Map<String, Object>>) trace.getOrDefault("snapshots", List.of())).stream().limit(5)
                .forEach(row -> citations.add(Map.of("kind", "SNAPSHOT", "id", row.get("id"))));
        return new Answer("TRACE", ((Number) request.get("id")).longValue(), text, facts, citations, false);
    }

    private Answer pendingStop(Long id) {
        long workflow = requireId(id, "流程");
        if (!allowed(ComputeOperation.ASSISTANT_ACTION)) return denied(ComputeOperation.ASSISTANT_ACTION);
        var detail = workflows.detail(workflow);
        String text = "准备请求停止流程 #" + workflow + "（当前 " + detail.get("step") + "）。"
                + "停止只是请求退出，FLEX 是否回收以 DONE 和账本为准；需要你确认后才会执行。";
        return new Answer("STOP_WORKFLOW", workflow, text,
                Map.of("workflowId", workflow, "step", detail.get("step"), "status", detail.get("status")),
                List.of(Map.of("kind", "WORKFLOW", "id", workflow)), true);
    }

    private Answer pendingCancel(Long id) {
        long request = requireId(id, "申请");
        if (!allowed(ComputeOperation.ASSISTANT_ACTION)) return denied(ComputeOperation.ASSISTANT_ACTION);
        var detail = requests.detail(request);
        String text = "准备取消申请 #" + request + "（当前 " + detail.request().status() + "）。"
                + "取消会按当前步骤安全回收，未确认退出前不会释放资源；需要你确认后才会执行。";
        return new Answer("CANCEL_REQUEST", request, text,
                Map.of("requestId", request, "status", detail.request().status()),
                List.of(Map.of("kind", "REQUEST", "id", request)), true);
    }

    Map<String, Object> preview(JsonNode draft) {
        return planning.preview(draft);
    }

    Map<String, Object> submitRequest(JsonNode body) {
        return planning.confirm(body);
    }

    Map<String, Object> action(String intentText, long id, boolean confirm) {
        String intent = intentText == null ? "" : intentText.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("STOP_WORKFLOW", "CANCEL_REQUEST").contains(intent)) throw new BizException("不支持的助手动作");
        if (!confirm) throw new BizException("需要显式确认后才能执行停止或取消");
        Map<String, Object> state;
        if ("STOP_WORKFLOW".equals(intent)) {
            state = workflows.stop(id, false);
        } else {
            var workflowsOfRequest = store.jdbc().queryForList(
                    "SELECT id FROM workflow_run WHERE request_id=? AND managed=TRUE ORDER BY id DESC LIMIT 1", id);
            if (workflowsOfRequest.isEmpty()) {
                state = Map.of("request", requests.cancel(id));
            } else {
                state = workflows.stop(((Number) workflowsOfRequest.getFirst().get("id")).longValue(), true);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("intent", intent);
        result.put("id", id);
        result.put("executed", true);
        result.put("state", state);
        result.put("authorizesExecution", false);
        return result;
    }

    /** LLM 只做意图分类和编号抽取；任何解析失败都回退到规则路由的澄清话术。 */
    private ComputeAssistantRouter.Parsed classify(String question) {
        String system = "你是算力治理平台的意图分类器。只输出一行 JSON：{\"intent\":\"...\",\"id\":数字或null}。"
                + "intent 只能是 GROUPS、REQUEST、WORKFLOW、JOB、QUEUE、ALERTS、GOVERNANCE、TRACE、STOP_WORKFLOW、CANCEL_REQUEST、UNKNOWN。"
                + "不要输出解释；不确定时输出 UNKNOWN；不要编造编号；不要回答业务问题本身。";
        var reply = llm.chat("COMPUTE_INTENT", system, question);
        if (reply.isEmpty()) return null;
        try {
            String body = reply.get().trim();
            if (body.startsWith("```")) {
                body = body.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "");
            }
            JsonNode node = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            String intent = node.path("intent").asText("").trim().toUpperCase(Locale.ROOT);
            if (!INTENTS.contains(intent) || ComputeAssistantRouter.UNKNOWN.equals(intent)) return null;
            if (!node.isObject() || node.size() != 2 || !node.has("intent") || !node.has("id") || !node.path("intent").isTextual()) return null;
            JsonNode number = node.path("id");
            Long id = number.isIntegralNumber() && number.canConvertToLong() ? number.asLong() : null;
            var parsed = new ComputeAssistantRouter.Parsed(intent, id, null);
            if (parsed.needsId() && (id == null || id < 1 || !ComputeAssistantRouter.containsExactId(question,id))) return null;
            if (!parsed.needsId() && !number.isNull()) return null;
            // 模型仅补充只读分类；写意图必须由确定性路由识别具体主体。
            if (Set.of("STOP_WORKFLOW", "CANCEL_REQUEST").contains(intent)) return null;
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean allowed(ComputeOperation operation) {
        return CurrentUser.hasAnyRole(operation.roles().toArray(String[]::new));
    }

    private Answer denied(ComputeOperation operation) {
        return new Answer("DENIED", null, "当前角色无权查看“" + operation.description() + "”。可以改用有权限的页面或联系管理员。",
                Map.of("allowed", false), List.of(), false);
    }

    private long requireId(Long id, String subject) {
        if (id == null || id < 1) throw new BizException("请提供有效的" + subject + "编号");
        return id;
    }

    private int size(Map<String, Object> trace, String key) {
        Object value = trace.get(key);
        return value instanceof List<?> list ? list.size() : 0;
    }

    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0;
    }
}
