package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.client.TavilyClient;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.session.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReActAgentAndChatFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ReActAgentService reActAgentService;

    @Autowired
    private SessionService sessionService;

    @MockBean
    private LlmClient llmClient;

    @MockBean
    private TavilyClient tavilyClient;

    @Test
    void multiStepReActToolCallPersistsAnswerAndCitationsOverHttpSse() throws Exception {
        when(tavilyClient.search(eq("Java 21 虚拟线程"), anyInt())).thenReturn(List.of(
                new TavilyClient.SearchHit("JEP 444 官方文档", "https://openjdk.org/jeps/444", "虚拟线程在 JDK 21 正式转正。", 0.95)
        ));

        AtomicInteger stepCounter = new AtomicInteger(0);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<LlmMessage> msgs = invocation.getArgument(1);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);

            int callNo = stepCounter.incrementAndGet();
            if (callNo == 1) {
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("call_1", "web_search", "{\"query\":\"Java 21 虚拟线程\"}")
                ), "tool_calls");
            }
            // 验证第 2 步传入大模型的消息严格包含 assistant(tool_calls) + tool(tool_call_id="call_1")
            LlmMessage toolMsg = msgs.get(msgs.size() - 1);
            assertEquals("tool", toolMsg.getRole());
            assertEquals("call_1", toolMsg.getToolCallId());
            assertTrue(toolMsg.getContent().contains("JEP 444"));

            String finalAnswer = "JDK 21 中虚拟线程（JEP 444）已正式发布。";
            if (onDelta != null) {
                onDelta.accept(finalAnswer);
            }
            return new LlmClient.StreamResult(finalAnswer, List.of(), "stop");
        });

        MvcResult started = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Java 21 虚拟线程发布了吗？\",\"mode\":\"agent\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andReturn();

        String sseBody = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(sseBody.contains("\"tool_call\":\"web_search\""));
        assertTrue(sseBody.contains("JDK 21 中虚拟线程（JEP 444）已正式发布。"));
        assertTrue(sseBody.contains("\"done\":true"));

        var sessions = sessionService.listSessions(1L, "agent");
        assertFalse(sessions.isEmpty());
        List<ChatMessageEntity> savedMessages = sessionService.listMessages(sessions.get(0).getId());
        assertEquals(2, savedMessages.size());
        assertEquals("USER", savedMessages.get(0).getRole());
        assertEquals("ASSISTANT", savedMessages.get(1).getRole());
        assertEquals("JDK 21 中虚拟线程（JEP 444）已正式发布。", savedMessages.get(1).getContent());
        assertNotNull(savedMessages.get(1).getCitations());
        assertTrue(savedMessages.get(1).getCitations().contains("https://openjdk.org/jeps/444"));
    }

    @Test
    void forcesToolFreeSummaryWhenReActHitsMaxSteps() {
        when(tavilyClient.search(anyString(), anyInt())).thenReturn(List.of(
                new TavilyClient.SearchHit("资料", "https://example.com/a", "摘要内容", 0.8)
        ));

        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> toolsArg = invocation.getArgument(2);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);
            if (toolsArg != null && !toolsArg.isEmpty()) {
                // 模拟模型陷入无限调工具倾向
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("call_loop", "web_search", "{\"query\":\"loop\"}")
                ), "tool_calls");
            }
            // 当 ReAct 达到 maxSteps 传空工具列表时，模型只能输出总结正文
            if (onDelta != null) {
                onDelta.accept("已达到步数上限，基于已有资料总结如下。");
            }
            return new LlmClient.StreamResult("已达到步数上限，基于已有资料总结如下。", List.of(), "stop");
        });

        var session = sessionService.createSession(2L, "agent", "ALL", "测试上限");
        var userMsg = sessionService.saveMessage(session.getId(), 2L, "USER", "测试死循环防护", "DONE", null);
        List<String> toolEvents = new ArrayList<>();

        ReActAgentService.AgentReply reply = reActAgentService.chat(
                session.getId(), userMsg.getId(), "测试死循环防护",
                delta -> {}, toolEvents::add, new AtomicBoolean(false));

        assertEquals(6, toolEvents.size(), "最多只允许执行 6 轮工具调用");
        assertEquals("已达到步数上限，基于已有资料总结如下。", reply.content());
    }
}
