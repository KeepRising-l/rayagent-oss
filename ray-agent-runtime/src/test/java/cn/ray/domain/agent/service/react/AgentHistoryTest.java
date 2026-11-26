package cn.ray.domain.agent.service.react;


import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AgentHistoryTest {

    @Test
    void windowKeepsToolCallsAndResultsTogetherWithoutDeletingOriginalMessages() {
        AgentHistory history = new AgentHistory();
        history.add(message("user", "旧问题"));
        history.add(message("assistant", "旧回答"));
        history.add(ChatMessage.builder().role("assistant")
                .toolCalls(List.of(call("call_1"), call("call_2"))).build());
        history.add(ChatMessage.builder().role("tool").content("结果1").toolCallId("call_1").build());
        history.add(ChatMessage.builder().role("tool").content("结果2").toolCallId("call_2").build());
        for (int i = 0; i < 18; i++) history.add(message("user", "后续问题" + i));

        List<ModelMessage> window = history.modelMessages(20);

        assertEquals(21, window.size());
        assertEquals("assistant", window.get(0).getRole());
        assertEquals("call_1", window.get(0).getToolCalls().get(0).getId());
        assertEquals("call_1", window.get(1).getToolCallId());
        assertEquals("call_2", window.get(2).getToolCallId());
        assertEquals(23, history.snapshot().size());
    }

    @Test
    void snapshotsDoNotChangeWhenHistoryIsAppendedOrCleared() {
        AgentHistory history = new AgentHistory();
        history.add(message("user", "第一条"));
        List<ChatMessage> snapshot = history.snapshot();

        history.add(message("assistant", "第二条"));
        history.clear();

        assertEquals(1, snapshot.size());
        assertTrue(history.snapshot().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(message("user", "修改")));
    }

    private static ChatMessage message(String role, String content) {
        return ChatMessage.builder().role(role).content(content).build();
    }

    private static ChatMessage.ToolCall call(String id) {
        return ChatMessage.ToolCall.builder().id(id).name("search").arguments("{}").build();
    }
}
