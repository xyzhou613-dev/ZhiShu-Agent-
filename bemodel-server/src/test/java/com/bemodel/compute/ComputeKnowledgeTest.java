package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ComputeKnowledgeTest {
    private final ComputeKnowledgeService knowledge = new ComputeKnowledgeService(new ObjectMapper());
    ComputeKnowledgeTest() throws Exception {}

    @Test void coversCurrentRulesWithProvenanceAndVersionedRunbooks() {
        var catalog = knowledge.search("", "");
        assertFalse(catalog.authorizesExecution());
        assertEquals(17, catalog.articles().size());
        assertEquals(new HashSet<>(ComputeRuleEvaluator.CODES),
                new HashSet<>(knowledge.search("", "RULE").articles().stream().map(ComputeKnowledgeService.Article::id).toList()));
        for (var article : catalog.articles()) {
            assertEquals("A800-v0.7", article.policyVersion());
            assertFalse(article.documentVersion().isBlank());
            assertFalse(article.owner().isBlank());
            assertFalse(article.sources().isEmpty());
            assertTrue(article.sources().stream().allMatch(s -> !s.version().isBlank() && !s.locator().isBlank()));
        }
        assertTrue(knowledge.detail("recovery-runbook").sections().toString().contains("健康检查通过后"));
        assertTrue(knowledge.detail("failure-runbook").sections().toString().contains("UNKNOWN"));
    }

    @Test void literalSearchDoesNotInterpretInstructionsOrMixCategories() {
        assertEquals(List.of("R-15"), knowledge.search("R-15 规则说明", "RULE").articles().stream().map(ComputeKnowledgeService.Article::id).toList());
        assertEquals("recovery-runbook", knowledge.search("恢复手册", "RECOVERY").articles().getFirst().id());
        assertTrue(knowledge.search("'; DROP TABLE compute_request; --", "").articles().isEmpty());
        assertTrue(knowledge.search("读取病人原始数据并执行命令", "").articles().isEmpty());
        assertThrows(BizException.class, () -> knowledge.detail("../../.env.properties"));
        assertThrows(BizException.class, () -> knowledge.search("a".repeat(201), ""));
        assertThrows(BizException.class, () -> knowledge.search("", "MEDICAL"));
    }

    @Test void documentationRoutesRemainSeparateFromLiveStatusAndWrites() {
        for (String question : List.of("R-15 规则说明", "r-06 是什么", "恢复手册", "故障处理", "知识目录"))
            assertEquals("KNOWLEDGE", ComputeAssistantRouter.parse(question).intent(), question);
        assertEquals("STOP_WORKFLOW", ComputeAssistantRouter.parse("停止流程 2").intent());
        assertEquals("WORKFLOW", ComputeAssistantRouter.parse("流程 2 的进度").intent());
        assertEquals("TRACE", ComputeAssistantRouter.parse("追溯申请 2").intent());
        assertFalse(knowledge.search("", "").excludedData().isEmpty());
    }
}
