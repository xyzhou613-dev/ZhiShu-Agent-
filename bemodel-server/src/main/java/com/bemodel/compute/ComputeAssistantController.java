package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.bemodel.common.Result;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;

/** 算力助手问答、申请规划及受控动作。 */
@RestController
@Profile("compute")
@RequestMapping("/api/compute/assistant")
final class ComputeAssistantController {
    private final ComputeAssistantService assistant;
    ComputeAssistantController(ComputeAssistantService assistant) { this.assistant = assistant; }

    @PostMapping("/ask")
    @ComputeAccess(ComputeOperation.ASSISTANT_QUERY)
    Result<?> ask(@RequestBody JsonNode body) {
        JsonNode question = body.path("question");
        if (!question.isTextual() || question.asText().isBlank()) throw new BizException("请先输入要问的问题");
        String text = question.asText().trim();
        if (text.length() > 500) throw new BizException("问题不能超过 500 个字符");
        return Result.ok(assistant.ask(text, body.get("draft")));
    }

    @PostMapping("/plan")
    @ComputeAccess(ComputeOperation.REQUEST_SUBMIT)
    Result<?> preview(@RequestBody JsonNode body) {
        if (!body.isObject() || body.size() != 1 || !body.has("draft")) throw new BizException("请提供 draft 对象");
        return Result.ok(assistant.preview(body.path("draft")));
    }

    @PostMapping("/actions")
    @ComputeAccess(ComputeOperation.ASSISTANT_ACTION)
    Result<?> action(@RequestBody JsonNode body) {
        String intent = body.path("intent").asText("").trim().toUpperCase(Locale.ROOT);
        if ("SUBMIT_REQUEST".equals(intent)) return Result.ok(assistant.submitRequest(body));
        JsonNode identifier = body.path("id");
        if (!identifier.isIntegralNumber() || !identifier.canConvertToLong()) throw new BizException("编号必须是有效正整数");
        long id = identifier.asLong();
        boolean confirm = body.path("confirm").isBoolean() && body.path("confirm").asBoolean();
        if (id < 1) throw new BizException("请提供有效的流程或申请编号");
        return Result.ok(assistant.action(intent, id, confirm));
    }
}
