package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/** Fixed read-only MCP tools. No free-form prompt, SQL, endpoint or command dispatch. */
@Component
@Profile("compute")
@ConditionalOnProperty(name = "compute.mcp.enabled", havingValue = "true")
final class ComputeMcpTools {
    static final String IDENTITY = "compute.identity";
    record Identity(String actor, Set<String> roles) {
        boolean allows(ComputeOperation operation) { return roles.stream().anyMatch(operation::allows); }
    }
    private final ComputeAssistantService assistant;
    private final ComputeKnowledgeService knowledge;
    private final JdbcTemplate platform;
    private final ObjectMapper json;

    ComputeMcpTools(ComputeAssistantService assistant, ComputeKnowledgeService knowledge,
                    @Qualifier("platformJdbcTemplate") JdbcTemplate platform, ObjectMapper json) {
        this.assistant = assistant; this.knowledge = knowledge; this.platform = platform; this.json = json;
    }

    static Identity currentIdentity() {
        if (CurrentUser.username() == null) throw new BizException("MCP 调用需要登录");
        var roles = new HashSet<String>();
        for (String role : List.of("ADMIN", "EDITOR", "REVIEWER", "VIEWER"))
            if (CurrentUser.hasAnyRole(role)) roles.add(role);
        return new Identity(CurrentUser.username(), Set.copyOf(roles));
    }

    List<SyncToolSpecification> specifications() {
        return List.of(
                tool("compute_groups", "卡组状态", "查询当前卡组、持有、预留及不可分配原因，不表示申请已获批准。", ComputeOperation.RESOURCE_QUERY, Map.of(), List.of()),
                tool("compute_request_status", "申请状态", "按申请编号查询脱敏状态。仅 ADMIN / EDITOR。", ComputeOperation.REQUEST_QUERY, idSchema(), List.of("id")),
                tool("compute_workflow_status", "流程状态", "按流程编号查询步骤和脱敏动作状态，不返回原始回执或通知对象。", ComputeOperation.WORKFLOW_QUERY, idSchema(), List.of("id")),
                tool("compute_knowledge", "算力知识", "检索带出处和适用版本的规则说明、恢复手册、故障处理。文档不代替生效规则。", ComputeOperation.KNOWLEDGE_QUERY,
                        Map.of("q", Map.of("type", "string", "maxLength", 200), "category", Map.of("type", "string", "enum", List.of("", "RULE", "RECOVERY", "TROUBLESHOOTING", "BOUNDARY"))), List.of()));
    }

    private Map<String, Object> idSchema() {
        return Map.of("id", Map.of("type", "integer", "minimum", 1, "maximum", 999999999L));
    }

    private SyncToolSpecification tool(String name, String title, String description, ComputeOperation operation,
                                      Map<String, Object> properties, List<String> required) {
        var schema = Map.<String, Object>of("type", "object", "properties", properties,
                "required", required, "additionalProperties", false);
        return SyncToolSpecification.builder().tool(Tool.builder(name, schema).title(title).description(description)
                        .annotations(ToolAnnotations.builder().readOnlyHint(true).build()).build())
                .callHandler((context, request) -> execute(context, name, operation, request.arguments(), properties.keySet(), required))
                .build();
    }

    private CallToolResult execute(McpTransportContext context, String name, ComputeOperation operation,
                                   Map<String, Object> arguments, Set<String> keys, List<String> required) {
        Identity identity = context.get(IDENTITY) instanceof Identity user ? user : null;
        if (identity == null) return error("MCP 调用身份缺失");
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String outcome = "ERROR";
        String response;
        try {
            // Audit availability is a precondition; never return business data after an audit failure.
            audit(identity, "MCP_TOOL_ATTEMPT", name, "ATTEMPT");
            if (!identity.allows(operation)) {
                outcome = "DENIED";
                throw new BizException("当前角色无权调用该算力工具");
            }
            if (!keys.containsAll(args.keySet()) || !args.keySet().containsAll(required))
                throw new BizException("工具参数缺失或含未允许的字段");
            var previous = SecurityContextHolder.getContext();
            var scoped = SecurityContextHolder.createEmptyContext();
            scoped.setAuthentication(new UsernamePasswordAuthenticationToken(identity.actor(), null,
                    identity.roles().stream().map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
            try {
                SecurityContextHolder.setContext(scoped);
                Object result = switch (name) {
                    case "compute_groups" -> assistant.ask("卡组状态");
                    case "compute_request_status" -> assistant.ask("申请 " + id(args));
                    case "compute_workflow_status" -> assistant.ask("流程 " + id(args));
                    case "compute_knowledge" -> knowledge.search(text(args, "q"), text(args, "category"));
                    default -> throw new BizException("工具不在白名单内");
                };
                response = json.writeValueAsString(result);
                outcome = "SUCCESS";
            } finally {
                SecurityContextHolder.setContext(previous);
            }
        } catch (BizException e) {
            response = e.getMessage();
        } catch (Exception e) {
            response = "算力工具暂不可用，请联系平台维护人核对审计和后端状态";
        }
        try { audit(identity, "MCP_TOOL_RESULT", name, outcome); }
        catch (RuntimeException e) { return error("调用审计未完成，未返回业务结果"); }
        return CallToolResult.builder().addTextContent(response).isError(!"SUCCESS".equals(outcome)).build();
    }

    private long id(Map<String, Object> args) {
        Object value = args.get("id");
        if (!(value instanceof Number)) throw new BizException("编号必须是正整数");
        try {
            long id = new BigDecimal(value.toString()).longValueExact();
            if (id < 1 || id > 999999999L) throw new ArithmeticException();
            return id;
        } catch (NumberFormatException | ArithmeticException e) { throw new BizException("编号必须是有效的正整数"); }
    }

    private String text(Map<String, Object> args, String key) {
        Object value = args.getOrDefault(key, "");
        if (!(value instanceof String text) || text.length() > 200) throw new BizException("检索参数必须是 200 字符以内的文字");
        return text;
    }

    void audit(Identity identity, String operation, String subject, String outcome) {
        try {
            platform.update("INSERT INTO bm_compute_operation_audit(actor,operation,subject_ref,detail) VALUES(?,?,?,?)",
                    identity.actor(), operation, subject,
                    json.writeValueAsString(Map.of("outcome", outcome, "roles", identity.roles(), "version", "a800-mcp-v1", "authorizesExecution", false)));
        } catch (Exception e) { throw new IllegalStateException("算力 MCP 审计不可用"); }
    }

    private CallToolResult error(String message) { return CallToolResult.builder().addTextContent(message).isError(true).build(); }
}
