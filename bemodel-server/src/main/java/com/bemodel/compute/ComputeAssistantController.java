package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.bemodel.common.Result;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;

/** M-12 算力助手入口：问答只读，停止/取消必须二次确认并单独授权。 */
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
        return Result.ok(assistant.ask(text));
    }

    @PostMapping("/actions")
    @ComputeAccess(ComputeOperation.ASSISTANT_ACTION)
    Result<?> action(@RequestBody JsonNode body) {
        String intent = body.path("intent").asText("").trim().toUpperCase(Locale.ROOT);
        JsonNode identifier = body.path("id");
        if (!identifier.isIntegralNumber() || !identifier.canConvertToLong()) throw new BizException("编号必须是有效正整数");
        long id = identifier.asLong();
        boolean confirm = body.path("confirm").isBoolean() && body.path("confirm").asBoolean();
        if (id < 1) throw new BizException("请提供有效的流程或申请编号");
        return Result.ok(assistant.action(intent, id, confirm));
    }
}
