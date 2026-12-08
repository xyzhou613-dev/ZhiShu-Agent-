package com.bemodel.compute;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ComputeAssistantRouterTest {

    @Test
    void routesReadQuestionsToFixedTools() {
        assertEquals("GROUPS", ComputeAssistantRouter.parse("卡组状态").intent());
        assertEquals("GROUPS", ComputeAssistantRouter.parse("现在有哪些资源空闲").intent());
        assertEquals("REQUEST", ComputeAssistantRouter.parse("申请 3 的状态").intent());
        assertEquals(3L, ComputeAssistantRouter.parse("申请 3 的状态").id());
        assertEquals(12L, ComputeAssistantRouter.parse("申请#12").id());
        assertEquals("WORKFLOW", ComputeAssistantRouter.parse("流程 2 的进度").intent());
        assertEquals(2L, ComputeAssistantRouter.parse("流程2的进度").id());
        assertEquals("JOB", ComputeAssistantRouter.parse("作业 5 状态").intent());
        assertEquals(5L, ComputeAssistantRouter.parse("作业 5 状态").id());
        assertEquals("TRACE", ComputeAssistantRouter.parse("追溯申请 7").intent());
        assertEquals(7L, ComputeAssistantRouter.parse("追溯申请 7").id());
        assertEquals("QUEUE", ComputeAssistantRouter.parse("队列里还有谁").intent());
        assertEquals("ALERTS", ComputeAssistantRouter.parse("有哪些告警").intent());
        assertEquals("GOVERNANCE", ComputeAssistantRouter.parse("治理问题").intent());
    }

    @Test
    void writeActionsWinBeforeReadIntents() {
        var stop = ComputeAssistantRouter.parse("停止流程 4");
        assertEquals("STOP_WORKFLOW", stop.intent());
        assertEquals(4L, stop.id());
        var cancel = ComputeAssistantRouter.parse("取消申请 9");
        assertEquals("CANCEL_REQUEST", cancel.intent());
        assertEquals(9L, cancel.id());
    }

    @Test
    void missingIdentifierAsksForItInsteadOfGuessing() {
        var parsed = ComputeAssistantRouter.parse("流程的进度");
        assertEquals("UNKNOWN", parsed.intent());
        assertNotNull(parsed.clarify());
        assertTrue(parsed.clarify().contains("流程编号"), parsed.clarify());
        assertEquals("UNKNOWN", ComputeAssistantRouter.parse("").intent());
        assertEquals("UNKNOWN", ComputeAssistantRouter.parse("   ").intent());
    }

    @Test
    void unrelatedQuestionFallsBackToSupportedExamples() {
        var parsed = ComputeAssistantRouter.parse("帮我写一首诗");
        assertEquals("UNKNOWN", parsed.intent());
        assertTrue(parsed.clarify().contains("卡组状态"), parsed.clarify());
        assertTrue(parsed.clarify().contains("追溯申请"), parsed.clarify());
    }
}
