package cn.ray.application.agent.service;

import cn.ray.application.agent.context.ConversationState;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.port.SessionRepository;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCapturingModelPort;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.runtime.support.ChatTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实应用编排与 SessionService，存储端口和回答核心为可控替身。每轮重建应用对象验证状态从消息恢复。 */
class ConversationStateFlowTest {
    private final AgentChatService agents = mock(AgentChatService.class);
    private final KbChatService knowledge = mock(KbChatService.class);
    private final KnowledgeAnswerService answers = mock(KnowledgeAnswerService.class);
    private final AuthService auth = mock(AuthService.class);
    private final TagService tags = mock(TagService.class);
    private final List<MessageEntity> stored = new ArrayList<>();
    private final AtomicReference<String> query = new AtomicReference<>();
    private final SessionEntity session = SessionEntity.builder().id(7L).userId(1L).title("test").scopeTag("ALL").build();
    private final AtomicReference<List<CitationAssembler.Citation>> citations = new AtomicReference<>(List.of(citation(11, "执行循环")));
    private SessionService sessions;

    @BeforeEach void setup() {
        var sessionRepository = mock(SessionRepository.class);
        var messages = mock(MessageRepository.class);
        when(sessionRepository.findById(7L)).thenReturn(Optional.of(session));
        when(messages.save(any())).thenAnswer(call -> {
            MessageEntity message = call.getArgument(0);
            message.setId((long) stored.size() + 1);
            stored.add(message);
            return message;
        });
        when(messages.findRecentBySessionId(eq(7L), anyInt())).thenAnswer(call ->
                List.copyOf(stored.subList(Math.max(0, stored.size() - (int) call.getArgument(1)), stored.size())));
        sessions = new SessionService(sessionRepository, messages);
        when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://model.invalid", "test", "test"));
        when(tags.resolveScopeTags(1L, "ALL")).thenReturn(Set.of("Java"));
        var prepared = new PreparedAgent.Knowledge(AgentExecutionType.RAG, answers, 1L, List.of("Java"),
                ModelConfig.builder().build(), null, List.of(), List.of());
        when(knowledge.prepareRag(eq(1L), anyCollection(), any(), any())).thenReturn(prepared);
        doAnswer(call -> { complete(call.getArgument(5)); return null; })
                .when(answers).answer(anyString(), eq(1L), anyCollection(), any(), any(), any());
        doAnswer(call -> { query.set(call.getArgument(1)); complete(call.getArgument(6)); return null; })
                .when(answers).answer(anyString(), anyString(), eq(1L), anyCollection(), any(), any(), any());
        var agent = mock(ReactLoopAgent.class);
        when(agent.send(anyString())).thenReturn(CompletableFuture.completedFuture("公开回答"));
        when(agents.prepare(anyLong(), anyLong(), anyLong(), anyString(), any(), any(), any(), anyBoolean()))
                .thenReturn(new AgentChatService.Prepared(new PreparedAgent.Chat(agent, List.of()),
                        mock(UsageCapturingModelPort.class), null, List.of()));
    }

    @Test void manualKnowledgeCanResumeInAutoAfterRecreatingTheApplication() {
        ask("讲解执行循环", "kb");
        var initial = ConversationState.read(stored.get(1).getConversationStateJson());
        assertEquals(ConversationState.Source.KNOWLEDGE, initial.source());
        assertEquals(1, initial.topic().messageId());
        assertEquals(11, initial.documents().get(0).id());
        var output = ask("它的终止条件有哪些", "auto");
        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("KNOWLEDGE") && route.reason().equals("structured_scope")));
        assertEquals("讲解执行循环\n【当前资料】执行循环\n它的终止条件有哪些", query.get());
        assertEquals(1, ConversationState.read(stored.get(3).getConversationStateJson()).topic().messageId());
        verifyNoInteractions(agents);
    }

    @Test void anIndependentPublicQuestionResetsThePrivateObject() {
        ask("讲解执行循环", "kb");
        ask("上海今天的天气", "auto");
        var state = ConversationState.read(stored.get(3).getConversationStateJson());
        assertEquals(ConversationState.Source.PUBLIC, state.source());
        assertEquals(3, state.topic().messageId());
        assertTrue(state.documents().isEmpty());
        ask("继续", "auto");
        verify(knowledge, times(1)).prepareRag(anyLong(), anyCollection(), any(), any());
        verify(agents, times(2)).prepare(anyLong(), anyLong(), anyLong(), anyString(), any(), any(), any(), anyBoolean());
    }

    @Test void multipleDocumentsClarifyWithoutAnotherRetrievalOrModelCall() {
        citations.set(List.of(citation(11, "执行循环"), citation(22, "检索流程")));
        ask("概括这两份资料", "kb");
        var output = ask("它的终止条件有哪些", "auto");
        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("CLARIFY") && route.reason().equals("object_ambiguous")));
        assertEquals(2, ConversationState.read(stored.get(3).getConversationStateJson()).documents().size());
        verify(knowledge, times(1)).prepareRag(anyLong(), anyCollection(), any(), any());
        verifyNoInteractions(agents);
        ask("第9份", "auto");
        ask("继续", "auto");
        assertEquals("object_ambiguous", ConversationState.read(stored.get(stored.size() - 1).getConversationStateJson()).clarification());
        verify(knowledge, times(1)).prepareRag(anyLong(), anyCollection(), any(), any());
        citations.set(List.of(citation(11, "执行循环")));
        var selected = ask("第1份", "auto");
        assertTrue(selected.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("KNOWLEDGE") && route.reason().equals("object_selected")));
        assertTrue(query.get().contains("【当前资料】执行循环"));
        assertTrue(query.get().contains("它的终止条件有哪些"));
        assertEquals(11, ConversationState.read(stored.get(stored.size() - 1).getConversationStateJson()).documents().get(0).id());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOrCancelledAnswersCannotSupplyTheNextStructuredTopic(boolean cancelled) {
        ask("讲解执行循环", "kb");
        doAnswer(call -> {
            KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onDelta("半截");
            if (cancelled) ((ExecutionCancellation) call.getArgument(4)).cancel();
            else callback.onError("测试失败");
            return null;
        }).when(answers).answer(anyString(), eq(1L), anyCollection(), any(), any(), any());
        ask("解释另一个主题", "kb");
        assertNull(stored.get(3).getConversationStateJson());
        var output = ask("继续", "auto");
        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("AUTO") && route.reason().equals("semantic_auto")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstRequestFailureWithoutPartialTextStillBlocksLegacyInference(boolean cancelled) {
        doAnswer(call -> {
            if (cancelled) ((ExecutionCancellation) call.getArgument(4)).cancel();
            else ((KnowledgeStreamCallback) call.getArgument(5)).onError("测试失败");
            return null;
        }).when(answers).answer(anyString(), eq(1L), anyCollection(), any(), any(), any());
        ask("总结我的笔记", "kb");
        assertEquals(1, stored.size());
        assertEquals(ConversationState.PENDING_MARKER, stored.get(0).getConversationStateJson());
        var output = ask("继续", "auto");
        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("AUTO") && route.reason().equals("semantic_auto")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledOrFailedFollowupSelfHealsEarlierTopicOnRetry(boolean cancelled) {
        ask("讲解执行循环", "kb");
        doAnswer(call -> {
            KnowledgeStreamCallback callback = call.getArgument(6);
            callback.onDelta("半截");
            if (cancelled) ((ExecutionCancellation) call.getArgument(5)).cancel();
            else callback.onError("临时超时");
            return null;
        }).when(answers).answer(anyString(), anyString(), eq(1L), anyCollection(), any(), any(), any());

        ask("它有哪些终止条件", "auto");

        // 恢复正常后用户重试同一追问，应自动恢复第 1 轮“讲解执行循环”主题与知识库范围，而非失忆切回公网
        doAnswer(call -> {
            query.set(call.getArgument(1));
            complete(call.getArgument(6));
            return null;
        }).when(answers).answer(anyString(), anyString(), eq(1L), anyCollection(), any(), any(), any());

        var retried = ask("它有哪些终止条件", "auto");
        assertTrue(retried.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && route.route().equals("KNOWLEDGE") && route.reason().equals("structured_scope")));
        assertTrue(query.get().startsWith("讲解执行循环\n【当前资料】执行循环\n它有哪些终止条件"));
        verifyNoInteractions(agents);
    }

    private Output ask(String question, String mode) {
        var output = new Output();
        var app = ChatTestSupport.chats(agents, knowledge, new ChatIntentRouter(), mock(DocumentReadPort.class),
                sessions, tags, mock(UsageCollector.class), auth);
        app.start(new ChatCommand(1L, question, mode, "7", true), output, new ExecutionCancellation());
        assertEquals(1, output.completed);
        return output;
    }
    private void complete(KnowledgeStreamCallback callback) {
        callback.onCitations(citations.get());
        callback.onDelta("知识库回答");
        callback.onComplete();
    }
    private static CitationAssembler.Citation citation(long id, String title) {
        return new CitationAssembler.Citation(1, id * 10, id, title, "片段", .9);
    }
    private static final class Output implements ChatOutput {
        private final List<ChatEvent> events = new ArrayList<>();
        private int completed;
        public void onEvent(ChatEvent event) { events.add(event); }
        public void complete() { completed++; }
    }
}
