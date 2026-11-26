package cn.ray.domain.agent.service.react;


import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContextWindowTest {
    @Test void budgetDropsOldMessagesButKeepsCurrentToolGroupAndOriginalHistory() {
        AgentHistory history = new AgentHistory();
        for (int i = 0; i < 6; i++) history.add(ChatMessage.builder().role("user").content("旧".repeat(200)).build());
        history.beginTurn(ChatMessage.builder().role("user").content("当前问题").build());
        history.add(ChatMessage.builder().role("assistant").toolCalls(List.of(ChatMessage.ToolCall.builder()
                .id("call").name("search").arguments("{}").build())).build());
        history.add(ChatMessage.builder().role("tool").toolCallId("call").content("结果").build());
        ModelConfig config = ModelConfig.builder().systemPrompt("系统规则").build();

        var input = history.modelMessages(1, config, 200);

        assertEquals(3, input.size());
        assertEquals("当前问题", input.get(0).getContent());
        assertEquals("call", input.get(2).getToolCallId());
        assertTrue(ContextWindow.estimateConfig(config) + ContextWindow.estimateMessages(input) <= 200);
        assertEquals(9, history.snapshot().size());
    }

    @Test void currentQuestionIsNeverSilentlyRemovedToFitBudget() {
        AgentHistory history = new AgentHistory();
        history.beginTurn(ChatMessage.builder().role("user").content("长".repeat(1000)).build());
        assertThrows(ContextWindow.BudgetExceededException.class,
                () -> history.modelMessages(20, ModelConfig.builder().build(), 100));
    }

    @Test void systemPromptAndToolDefinitionsConsumeTheInputBudget() {
        AgentHistory history = new AgentHistory();
        history.beginTurn(ChatMessage.builder().role("user").content("短问题").build());
        assertThrows(ContextWindow.BudgetExceededException.class,
                () -> history.modelMessages(20, ModelConfig.builder().systemPrompt("规则".repeat(100)).build(), 100));
    }

    @Test void thirtyShortRoundsUseSlidingWindowInsteadOfAFixedRoundLimit() {
        var original = new java.util.ArrayList<ChatMessage>();
        for (int turn = 1; turn <= 30; turn++) {
            AgentHistory history = new AgentHistory();
            history.restore(original);
            history.beginTurn(ChatMessage.builder().role("user").content("第" + turn + "轮的问题").build());
            var input = history.modelMessages(20, ModelConfig.builder().systemPrompt("规则").build(), 12000);
            assertTrue(input.size() <= 20);
            assertEquals("第" + turn + "轮的问题", input.get(input.size() - 1).getContent());
            original.add(ChatMessage.builder().role("user").content("旧问题").build());
            original.add(ChatMessage.builder().role("assistant").content("旧回答").build());
        }
    }

    @Test void oversizeCurrentToolResultFailsExplicitlyWithoutDeletingQuestionOrToolPair() {
        AgentHistory history = new AgentHistory();
        history.beginTurn(ChatMessage.builder().role("user").content("当前问题").build());
        history.add(ChatMessage.builder().role("assistant").toolCalls(List.of(ChatMessage.ToolCall.builder()
                .id("call").name("search").arguments("{}").build())).build());
        history.add(ChatMessage.builder().role("tool").toolCallId("call").content("结果".repeat(2000)).build());
        assertThrows(ContextWindow.BudgetExceededException.class,
                () -> history.modelMessages(20, ModelConfig.builder().build(), 1000));
        assertEquals(3, history.snapshot().size());
        assertEquals("call", history.snapshot().get(2).getToolCallId());
    }

    @Test void budgetDiagnosticsContainSizesAndSourcesButNoPromptOrCredentials() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ContextWindow.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            AgentHistory history = new AgentHistory();
            history.beginTurn(ChatMessage.builder().role("user").content("private-question").build());
            history.modelMessages(20, ModelConfig.builder().model("test-model").apiKey("sk-secret")
                    .systemPrompt("private-system-prompt").build(), 12000);
            String line = appender.list.get(0).getFormattedMessage();
            assertTrue(line.contains("source=local"));
            assertTrue(line.contains("estimateUnit=ESTIMATED_TOKENS"));
            assertTrue(line.contains("currentTurnTokens="));
            assertFalse(line.contains("private-question"));
            assertFalse(line.contains("private-system-prompt"));
            assertFalse(line.contains("sk-secret"));
            assertEquals("custom_or_default", ContextWindow.safeModelName("sk-secret"));
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @Test void chineseAndMixedCodeTokenEstimationAvoidsUtf8ByteDistortionAndTruncatesCleanly() {
        String fiveThousandChinese = "中文测试字".repeat(1000);
        String fourThousandAscii = "abcd".repeat(1000);
        assertEquals(5000, ContextWindow.estimateText(fiveThousandChinese), "5000 个汉字应估算为 5000 Token 而非 15000 字节");
        assertEquals(1000, ContextWindow.estimateText(fourThousandAscii), "4000 个 ASCII 字符应估算为 1000 Token");

        // 5000 字中文问题在默认 12288 Token 输入预算内应正常放行，不再像旧版按 15000 UTF-8 字节误报超限
        AgentHistory history = new AgentHistory();
        history.beginTurn(ChatMessage.builder().role("user").content(fiveThousandChinese).build());
        var selected = history.modelMessages(20, ModelConfig.builder().systemPrompt("系统规则").build(), 12288);
        assertEquals(1, selected.size());

        // 中英代码 + Emoji 混排在任意预算刻度截断都满足单调有界，且绝不拆裂代理对
        String mixed = "Java并发线程池😀ThreadPoolExecutor(core=4,max=32)🚀中文混合估算";
        for (int budget = 1; budget <= 45; budget++) {
            String truncated = ContextWindow.truncateToBudget(mixed, budget);
            assertTrue(ContextWindow.estimateText(truncated) <= budget, "budget=" + budget);
            if (!truncated.isEmpty()) {
                assertFalse(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1)));
                assertFalse(Character.isLowSurrogate(truncated.charAt(0)));
            }
        }
    }
}
