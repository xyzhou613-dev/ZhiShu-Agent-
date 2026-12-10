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
        assertEquals("a800-knowledge-v2", catalog.version());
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
        assertTrue(knowledge.detail("R-13").sections().toString().contains("三卡或四卡"));
        assertTrue(knowledge.detail("recovery-runbook").sections().toString().contains("接续后的责任"));
        assertTrue(knowledge.detail("failure-runbook").sections().toString().contains("OBSERVATION_CONFLICT"));
        assertTrue(knowledge.detail("failure-runbook").sections().toString().contains("容器归属核实"));
    }

    @Test void literalSearchDoesNotInterpretInstructionsOrMixCategories() {
        assertEquals(List.of("R-15"), knowledge.search("R-15 规则说明", "RULE").articles().stream().map(ComputeKnowledgeService.Article::id).toList());
        assertEquals("recovery-runbook", knowledge.search("恢复手册", "RECOVERY").articles().getFirst().id());
        assertTrue(knowledge.search("OBSERVATION_CONFLICT", "").articles().stream().anyMatch(a -> a.id().equals("failure-runbook")));
        assertTrue(knowledge.search("三卡", "RULE").articles().stream().anyMatch(a -> a.id().equals("R-13")));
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
