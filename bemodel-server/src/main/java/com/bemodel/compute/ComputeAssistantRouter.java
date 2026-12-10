package com.bemodel.compute;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M-12 算力助手意图路由（确定性优先）。
 *
 * <p>只把自然语言映射到固定的只读工具、申请草稿和受控写动作。
 * 规则未命中时才交给 LLM 分类，LLM 只能从同一组枚举里选，并必须给出可校验的数字编号；
 * 任何解析失败都退回“请补充信息”，不猜测编号，也不根据问题内容生成业务事实。</p>
 */
final class ComputeAssistantRouter {

    record Parsed(String intent, Long id, String clarify, boolean modelEligible) {
        Parsed(String intent, Long id, String clarify) { this(intent, id, clarify, false); }
        boolean needsId() {
            return "REQUEST".equals(intent) || "TRACE".equals(intent) || "WORKFLOW".equals(intent)
                    || "JOB".equals(intent) || "STOP_WORKFLOW".equals(intent) || "CANCEL_REQUEST".equals(intent);
        }
    }

    static final String UNKNOWN = "UNKNOWN";
    private static final Pattern NUMBER = Pattern.compile("#?\\s*([+\\-−]?\\s*(?:\\d+(?:[.,]\\d+)*|\\.\\d+)(?:[eE][+-]?\\d+)?)");

    private ComputeAssistantRouter() {
    }

    static Parsed parse(String question) {
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) return clarify("请先描述要查询的内容，例如“卡组状态”“申请 3 的状态”“流程 2 的进度”。");

        if (Pattern.compile("(?i)(?<![a-z0-9])R-\\d{2}(?!\\d)").matcher(q).find()
                || has(q, "知识库", "知识目录", "规则说明", "恢复手册", "恢复流程", "如何恢复", "故障处理", "人工接管")) {
            return new Parsed("KNOWLEDGE", null, null);
        }

        Parsed action = parseAction(q);
        if (action != null) return action;

        String lower = q.toLowerCase(Locale.ROOT);
        if (has(q, "追溯", "证据链", "决策", "快照", "依据")) {
            Long id = numberAfter(q, "申请", "单号", "追溯", "编号");
            return id == null ? clarify("请提供要追溯的申请编号，例如“追溯申请 3”。") : new Parsed("TRACE", id, null);
        }
        if (has(q, "流程", "进度", "步骤")) {
            Long id = numberAfter(q, "流程", "步骤", "编号");
            return id == null ? clarify("请提供流程编号，例如“流程 2 的进度”。") : new Parsed("WORKFLOW", id, null);
        }
        if (ComputeAssistantPlanning.isApplication(q)) return new Parsed("REQUEST_DRAFT", null, null);
        if (has(q, "作业", "任务")) {
            Long id = numberAfter(q, "作业", "任务", "编号");
            return id == null ? clarify("请提供作业编号，例如“作业 2 的状态”。") : new Parsed("JOB", id, null);
        }
        if (has(q, "申请", "单子", "工单")) {
            Long id = numberAfter(q, "申请", "单子", "工单", "编号");
            return id == null ? clarify("请提供申请编号，例如“申请 3 的状态”。") : new Parsed("REQUEST", id, null);
        }
        if (has(q, "队列", "排队", "队首", "等待调度")) return new Parsed("QUEUE", null, null);
        if (has(q, "告警", "预警", "异常", "未读")) return new Parsed("ALERTS", null, null);
        if (has(q, "治理", "数据质量", "质量问题", "不合格", "问题")) return new Parsed("GOVERNANCE", null, null);
        if (has(lower, "卡组", "资源", "空闲", "占用", "显卡", "卡", "gpu")) return new Parsed("GROUPS", null, null);
        if (lower.isBlank()) return clarify("请先描述要查询的内容。");
        return new Parsed(UNKNOWN, null, "暂未识别这个问题。可以问：卡组状态、申请 N 的状态、作业 N 的状态、流程 N 的进度、队列、告警、治理问题、追溯申请 N。", true);
    }

    /** 写动作必须先匹配，避免“停止流程 2”被流程查询吃掉。 */
    private static Parsed parseAction(String q) {
        if (has(q, "停止", "中止", "停掉", "结束流程")) {
            if (!q.contains("流程")) return clarify("请明确要停止的流程编号；作业编号不能作为流程编号，例如“停止流程 2”。");
            Long id = numberAfter(q, "流程");
            return id == null ? clarify("请提供要停止的流程编号，例如“停止流程 2”。") : new Parsed("STOP_WORKFLOW", id, null);
        }
        if (has(q, "取消")) {
            if (!has(q, "申请", "工单", "单子")) return clarify("请明确要取消的申请编号，例如“取消申请 3”。");
            Long id = numberAfter(q, "申请", "工单", "单子");
            return id == null ? clarify("请提供要取消的申请编号，例如“取消申请 3”。") : new Parsed("CANCEL_REQUEST", id, null);
        }
        return null;
    }

    private static boolean has(String text, String... keywords) {
        for (String keyword : keywords) if (text.contains(keyword)) return true;
        return false;
    }

    /** 取关键词后 0～3 个字符内最近的一个数字，避免把别的编号当成本条目的编号。 */
    private static Long numberAfter(String text, String... keywords) {
        for (String keyword : keywords) {
            int at = text.indexOf(keyword);
            if (at < 0) continue;
            Matcher matcher = NUMBER.matcher(text);
            if (matcher.find(at + keyword.length()) && matcher.start() - (at + keyword.length()) <= 3) {
                return validNumber(matcher.group(1));
            }
        }
        return null;
    }

    static boolean containsExactId(String text, long id) {
        Matcher matcher = NUMBER.matcher(text);
        int count = 0;
        boolean match = false;
        while (matcher.find()) { count++; match = Long.valueOf(id).equals(validNumber(matcher.group(1))); }
        return count == 1 && match;
    }

    private static Long validNumber(String value) {
        if (!value.matches("[1-9][0-9]{0,18}")) return null;
        try { return Long.parseLong(value); } catch (NumberFormatException overflow) { return null; }
    }

    private static Parsed clarify(String question) {
        return new Parsed(UNKNOWN, null, question);
    }
}
