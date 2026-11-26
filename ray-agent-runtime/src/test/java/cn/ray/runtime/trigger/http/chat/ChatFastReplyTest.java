package cn.ray.runtime.trigger.http.chat;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;

import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.context.ConversationContextService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实 Controller → 路由 → Agent → SSE；模型用可控流替代，不调用收费接口。 */
class ChatFastReplyTest {
    @ParameterizedTest
    @CsvSource({"auto, 1+1=？, AUTO", "agent, 不要联网，解释 Java 泛型, DIRECT", "auto, 不用搜索，解释 Java 泛型, DIRECT"})
    void requestPolicyReachesActualModelToolsAndSse(String mode, String question, String expectedRoute) throws Exception {
        ModelPort models = mock(ModelPort.class);
        AtomicReference<ModelConfig> sentConfig = new AtomicReference<>();
        when(models.stream(any(), anyList())).thenAnswer(invocation -> {
            sentConfig.set(invocation.getArgument(0));
            return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long count) {
                    subscriber.onNext(ModelChunk.builder().phase("answering").content("2").build());
                    subscriber.onComplete();
                }
                public void cancel() {}
            });
        });
        SessionService sessions = mock(SessionService.class);
        when(sessions.createSession(1L, mode, null, null))
                .thenReturn(SessionEntity.builder().id(7L).userId(1L).build());
        when(sessions.listRecentMessages(7L, 6)).thenReturn(List.of());
        when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class)))
                .thenAnswer(invocation -> MessageEntity.builder().id("USER".equals(invocation.getArgument(2)) ? 1L : 2L)
                        .userId(1L).role(invocation.getArgument(2)).content(invocation.getArgument(3)).build());
        when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class), isNull(), anyString()))
                .thenAnswer(invocation -> MessageEntity.builder().id("USER".equals(invocation.getArgument(2)) ? 1L : 2L)
                        .userId(1L).role(invocation.getArgument(2))
                        .content(invocation.getArgument(3)).conversationStateJson(invocation.getArgument(7)).build());
        AuthService auth = mock(AuthService.class);
        when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://example.test", "test", "deepseekv4.1flash"));
        ConversationContextService contexts = mock(ConversationContextService.class);
        when(contexts.prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any(), eq(false)))
                .thenReturn(new ConversationContextService.Prepared("", List.of()));
        MemoryRepository memoryRepository = mock(MemoryRepository.class);
        when(memoryRepository.list(1L)).thenReturn(List.of());
        AgentChatService agents = new AgentChatService(models, mock(WebSearchPort.class),
                new MemoryService(memoryRepository, mock(EmbeddingPort.class)), contexts, 16384,
                new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        ChatController controller = new ChatController(cn.ray.runtime.support.ChatTestSupport.chats(agents, mock(KbChatService.class), new ChatIntentRouter(),
                mock(DocumentReadPort.class), sessions, mock(TagService.class), mock(UsageCollector.class), auth));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var initial = mvc.perform(post("/api/chat/stream").requestAttr(AuthAttributes.AUTH_USER_ID, 1L)
                .contentType("application/json").content(new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(Map.of("message", question, "mode", mode))))
                .andExpect(request().asyncStarted()).andReturn();
        initial.getAsyncResult(5000);
        var result = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk())
                .andExpect(header().string("X-Accel-Buffering", "no")).andReturn();
        String sse = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var requestId = java.util.regex.Pattern.compile("\"request_id\":\"([^\"]+)\"").matcher(sse);
        assertTrue(requestId.find(), sse);
        assertNotNull(java.util.UUID.fromString(requestId.group(1)));
        assertFalse(requestId.find(), "同一请求只发送一次 request_id");
        assertTrue(sse.contains("\"route\":\"" + expectedRoute + "\""), sse);
        assertTrue(sse.contains("\"content\":\"2\""), sse);
        assertTrue(sse.indexOf("\"status\":\"generating\"") < sse.indexOf("\"content\":\"2\""), sse);
        assertTrue(sse.contains("\"metrics\""), sse);
        assertTrue(sse.contains("\"firstContentMs\""), sse);
        assertTrue(sse.contains("\"done\":true"), sse);
        assertTrue(sentConfig.get().isFastReply());
        assertEquals("DIRECT".equals(expectedRoute), sentConfig.get().getTools().isEmpty(),
                "显式离线请求必须在模型调用的真实工具列表中关闭 web_search");
        verify(models, times(1)).stream(any(), anyList());
        verify(models, never()).generate(any(), anyList());
        verify(models, never()).generate(any(), anyList(), any());
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("2"), eq("DONE"), isNull(), isNull(), anyString());
    }
}
