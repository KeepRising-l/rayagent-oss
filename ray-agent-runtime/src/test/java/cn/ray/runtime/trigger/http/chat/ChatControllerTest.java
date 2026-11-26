package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;

/**
 * ChatController 会话解析的行为测试（审计 Cycle2 bugfix）。
 *
 * 行为：客户端传入非数字 sessionId 时不得 500——按「无会话」处理并新建，
 * 与 sessionId 不存在的路径一致。
 */
class ChatControllerTest {

    @Mock private ModelPort modelPort;
    @Mock private KbChatService kbChatService;
    @Mock private WebSearchPort webSearchPort;
    @Mock private DocumentReadPort documentReadPort;
    @Mock private SessionService sessionService;
    @Mock private TagService tagService;
    @Mock private UsageCollector usageCollector;
    @Mock private AuthService authService;
    @Mock private AgentChatService agentChatService;
    @Mock private ChatIntentRouter intentRouter;

    private ChatController controller;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        controller = new ChatController(cn.ray.runtime.support.ChatTestSupport.chats(agentChatService, kbChatService, intentRouter,
                documentReadPort, sessionService, tagService, usageCollector, authService));
        var answers = mock(cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService.class);
        when(kbChatService.prepareRag(anyLong(), any(), any(), any())).thenReturn(
                new cn.ray.domain.agent.model.entity.PreparedAgent.Knowledge(
                        cn.ray.domain.agent.model.enums.AgentExecutionType.RAG, answers, 1L, null,
                        cn.ray.domain.agent.model.valobj.ModelConfig.builder().build(), null, java.util.List.of(), java.util.List.of()));
        doAnswer(call -> {
            cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onComplete();
            return null;
        }).when(answers).answer(any(), anyLong(), any(), any(), any(), any());
    }

    private MockHttpServletRequest requestWithUser(long uid) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthAttributes.AUTH_USER_ID, uid);
        return request;
    }

    @Test
    void unconfiguredUserIsBlockedFromChatWithGuidance() {
        // BYOK 硬门槛：未配置模型服务的用户不得触发任何 LLM 调用（getLlmConfigRaw 未打桩默认返回 null）
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setMessage("问点什么");
        request.setMode("kb");

        assertDoesNotThrow(() -> controller.stream(request, requestWithUser(1L)));
        verify(sessionService, never()).createSession(anyLong(), anyString(), any(), any());
        verify(kbChatService, never()).prepareRag(anyLong(), any(), any(), any());
    }

    @Test
    void partialLegacyLlmConfigIsBlockedBeforeSessionCreation() {
        when(authService.isDisabled(1L)).thenReturn(false);
        when(authService.getLlmConfigRaw(1L)).thenReturn(
                new AuthService.LlmConfig("https://api.example.com/v1", "sk-test", null));
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setMessage("问点什么");
        request.setMode("kb");

        assertDoesNotThrow(() -> controller.stream(request, requestWithUser(1L)));

        verify(sessionService, never()).createSession(anyLong(), anyString(), any(), any());
        verify(kbChatService, never()).prepareRag(anyLong(), any(), any(), any());
    }

    @Test
    void malformedSessionIdFallsBackToNewSessionInsteadOf500() {
        when(authService.isDisabled(1L)).thenReturn(false);
        // 已配置模型服务：通过 BYOK 门槛后再验证 sessionId 容错
        when(authService.getLlmConfigRaw(1L)).thenReturn(
                new cn.ray.application.identity.service.AuthService.LlmConfig(
                        "https://api.example.com/v1", "sk-test", "test-model"));
        when(sessionService.createSession(1L, "kb", null, null))
                .thenReturn(SessionEntity.builder().id(7L).scopeTag("ALL").build());
        when(tagService.resolveScopeTags(eq(1L), any())).thenReturn(java.util.Set.of());
        when(sessionService.listRecentMessages(anyLong(), anyInt()))
                .thenReturn(java.util.List.of());

        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setMessage("问点什么");
        request.setMode("kb");
        request.setSessionId("不是数字");

        assertDoesNotThrow(() -> controller.stream(request, requestWithUser(1L)),
                "垃圾 sessionId 不应把 500 抛给客户端");
        verify(sessionService).createSession(1L, "kb", null, null);
    }

    @Test
    void unconfiguredUserCanUsePlatformDefaultLlmWhenConfigured() {
        var chats = cn.ray.runtime.support.ChatTestSupport.chats(agentChatService, kbChatService, intentRouter,
                documentReadPort, sessionService, tagService, usageCollector, authService);
        var systemConfig = mock(cn.ray.application.admin.service.SystemConfigService.class);
        when(systemConfig.hasConfiguredDefaultLlm()).thenReturn(true);
        when(systemConfig.getDefaultLlmBaseUrl()).thenReturn("https://api.deepseek.com");
        when(systemConfig.getDefaultLlmApiKey()).thenReturn("sk-platform-default");
        when(systemConfig.getDefaultLlmModel()).thenReturn("deepseek-chat");
        org.springframework.test.util.ReflectionTestUtils.setField(chats, "systemConfigService", systemConfig);

        when(authService.isDisabled(1L)).thenReturn(false);
        when(authService.getLlmConfigRaw(1L)).thenReturn(null);
        when(sessionService.createSession(1L, "kb", null, null))
                .thenReturn(SessionEntity.builder().id(18L).scopeTag("ALL").build());
        when(tagService.resolveScopeTags(eq(1L), any())).thenReturn(java.util.Set.of());
        when(sessionService.listRecentMessages(anyLong(), anyInt())).thenReturn(java.util.List.of());

        ChatController customController = new ChatController(chats);
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setMessage("平台默认模型可正常问答");
        request.setMode("kb");

        assertDoesNotThrow(() -> customController.stream(request, requestWithUser(1L)));
        verify(sessionService).createSession(1L, "kb", null, null);
    }
}
