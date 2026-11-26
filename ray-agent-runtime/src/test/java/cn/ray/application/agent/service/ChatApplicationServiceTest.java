package cn.ray.application.agent.service;

import cn.ray.application.agent.route.ChatIntentRouter;

import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCapturingModelPort;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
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
import org.mockito.ArgumentCaptor;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatApplicationServiceTest {
    private final AgentChatService agents = mock(AgentChatService.class);
    private final KbChatService knowledge = mock(KbChatService.class);
    private final DocumentReadPort documents = mock(DocumentReadPort.class);
    private final SessionService sessions = mock(SessionService.class);
    private final TagService tags = mock(TagService.class);
    private final AuthService auth = mock(AuthService.class);
    private final UsageCollector usage = mock(UsageCollector.class);
    private final ExecutionCancellation token = new ExecutionCancellation();
    private final Output output = new Output();
    private final ReactLoopAgent agent = mock(ReactLoopAgent.class);
    private final CompletableFuture<String> response = new CompletableFuture<>();
    private final AtomicReference<Consumer<String>> delta = new AtomicReference<>();
    private final KnowledgeAnswerService answers = mock(KnowledgeAnswerService.class);
    private final AtomicReference<KnowledgeStreamCallback> kbCallback = new AtomicReference<>();
    private final CitationAssembler.Citation citation = new CitationAssembler.Citation(1, 3L, 2L, "资料标题", "片段", 0.9);

    @BeforeEach void setup() {
        when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://model.invalid/v1", "test-key", "test"));
        when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder().id(7L).userId(1L).scopeTag("ALL").build()));
        when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class)))
                .thenAnswer(call -> MessageEntity.builder().id("USER".equals(call.getArgument(2)) ? 10L : 11L)
                        .userId(1L).role(call.getArgument(2)).content(call.getArgument(3)).build());
        when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class),
                isNull(), anyString())).thenAnswer(call -> MessageEntity.builder().id("USER".equals(call.getArgument(2)) ? 10L : 11L).userId(1L)
                .role(call.getArgument(2)).content(call.getArgument(3)).conversationStateJson(call.getArgument(7)).build());
        when(agent.send(anyString())).thenReturn(response);
        doAnswer(call -> { delta.set(call.getArgument(0)); return null; }).when(agent).setStreamDeltaSink(any());
        var meter = mock(UsageCapturingModelPort.class);
        when(meter.totalUsage()).thenReturn(ModelChunk.TokenUsage.builder().promptTokens(3).completionTokens(2).totalTokens(5).build());
        when(agents.prepare(anyLong(), anyLong(), anyLong(), anyString(), any(), any(), any(), anyBoolean()))
                .thenReturn(new AgentChatService.Prepared(new PreparedAgent.Chat(agent, List.of()), meter, null, List.of()));
        when(tags.resolveScopeTags(1L, "ALL")).thenReturn(Set.of("Java"));
        when(knowledge.prepareRag(eq(1L), eq(Set.of("Java")), any(), same(token)))
                .thenReturn(prepared(AgentExecutionType.RAG));
        doAnswer(call -> { kbCallback.set(call.getArgument(5)); return null; })
                .when(answers).answer(anyString(), eq(1L), anyCollection(), any(), same(token), any());
        doAnswer(call -> { kbCallback.set(call.getArgument(6)); return null; })
                .when(answers).answer(anyString(), anyString(), eq(1L), anyCollection(), any(), same(token), any());
    }

    @Test void successSavesBeforeMessageAndDoneAndNormalDisconnectDoesNotSaveAgain() {
        output.cancelOnComplete = true;
        service(Runnable::run).start(command("direct"), output, token);
        delta.get().accept("回答");
        response.complete("回答");

        assertEquals(1, output.completed.get());
        assertTrue(token.isCancelled(), "模拟 SSE 正常完成触发 onCompletion");
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("回答"), eq("DONE"), isNull(), isNull(), anyString());
        verify(usage).record(1L, 7L, "AGENT", 3, 2, 5);
        assertEquals(1, output.events.stream().filter(ChatEvent.Message.class::isInstance).count());
        assertTrue(index(ChatEvent.Message.class) < index(ChatEvent.Done.class));
        verify(agent).close();
    }

    @Test void cancelPersistsPartialOnceAndSuppressesLateEventsAndError() {
        service(Runnable::run).start(command("direct"), output, token);
        delta.get().accept("半截回答");
        token.cancel();
        delta.get().accept("迟到文字");
        response.completeExceptionally(new IllegalStateException("迟到错误"));
        token.cancel();

        verify(sessions).saveMessage(7L, 1L, "ASSISTANT", "半截回答", "CANCELLED", null);
        verify(sessions, times(1)).saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), nullable(String.class));
        assertEquals(1, output.completed.get());
        assertEquals(1, output.events.stream().filter(ChatEvent.Content.class::isInstance).count());
        assertEquals(-1, index(ChatEvent.Done.class));
        assertEquals(-1, index(ChatEvent.Error.class));
        verify(agent).close();
    }

    @Test void modelFailureKeepsPartialAndEmitsOnlyErrorAfterSavedMessage() {
        service(Runnable::run).start(command("direct"), output, token);
        delta.get().accept("已输出片段");
        response.complete("错误: 模型生成失败");
        verify(sessions).saveMessage(7L, 1L, "ASSISTANT", "已输出片段", "DONE", null);
        assertTrue(index(ChatEvent.Message.class) < index(ChatEvent.Error.class));
        assertEquals(-1, index(ChatEvent.Done.class));
        verify(usage).record(1L, 7L, "AGENT", 3, 2, 5);
        assertEquals(1, output.completed.get());
    }

    @Test void ragPersistsFullCitationShapeAndUsageExactlyOnceBeforeDone() throws Exception {
        service(Runnable::run).start(command("kb"), output, token);
        var callback = kbCallback.get();
        callback.onCitations(List.of(citation));
        callback.onMiss();
        callback.onDelta("知识库回答");
        callback.onUsage(ModelChunk.TokenUsage.builder().promptTokens(4).completionTokens(2).totalTokens(6).build());
        callback.onComplete();
        callback.onComplete();
        callback.onError("迟到失败");

        ArgumentCaptor<String> refs = ArgumentCaptor.forClass(String.class);
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("知识库回答"), eq("DONE"), refs.capture(), isNull(), anyString());
        var saved = new com.fasterxml.jackson.databind.ObjectMapper().readTree(refs.getValue()).get(0);
        assertEquals(2L, saved.path("documentId").asLong());
        assertEquals(3L, saved.path("chunkId").asLong());
        assertEquals("资料标题", saved.path("title").asText());
        assertEquals("资料标题", saved.path("documentTitle").asText());
        verify(usage).record(1L, 7L, "KB", 4, 2, 6);
        assertEquals(1, output.events.stream().filter(ChatEvent.Done.class::isInstance).count());
        assertEquals(1, output.completed.get());
        assertTrue(index(ChatEvent.Citations.class) < index(ChatEvent.Content.class));
        assertTrue(index(ChatEvent.Message.class) < index(ChatEvent.Done.class));
    }

    @Test void ragCancellationKeepsCitationsAndDoesNotWriteAgainOnLateCompletion() {
        service(Runnable::run).start(command("kb"), output, token);
        kbCallback.get().onCitations(List.of(citation));
        kbCallback.get().onDelta("知识库半截");
        token.cancel();
        kbCallback.get().onDelta("迟到");
        kbCallback.get().onComplete();

        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("知识库半截"), eq("CANCELLED"), contains("chunkId"));
        verify(sessions, times(1)).saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), nullable(String.class));
        assertEquals(1, output.completed.get());
        assertEquals(-1, index(ChatEvent.Done.class));
    }

    @Test void documentPreparationUsesOwnedEarlierDoneHistoryAndFullDocument() {
        when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder().id(7L).userId(1L)
                .scopeTag("document:22").applicationType("interview").build()));
        when(documents.read(22L, 1L)).thenReturn(new DocumentReadPort.DocumentContent(22L, "简历", "完整素材"));
        when(sessions.listRecentMessages(7L, 20)).thenReturn(List.of(
                message(1L, 1L, "USER", "DONE", "之前的问题"),
                message(2L, 1L, "ASSISTANT", "DONE", "之前的回答"),
                message(3L, 2L, "ASSISTANT", "DONE", "其他用户"),
                message(4L, 1L, "ASSISTANT", "CANCELLED", "取消的回答"),
                message(10L, 1L, "USER", "DONE", "问题"),
                message(11L, 1L, "USER", "DONE", "后来的并发问题")));
        when(knowledge.prepareDocument(eq(1L), anyString(), anyList(), any(), same(token)))
                .thenReturn(prepared(AgentExecutionType.DOCUMENT));
        doAnswer(call -> {
            KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onUsage(ModelChunk.TokenUsage.builder().totalTokens(8).build());
            callback.onDelta("面试点评");
            callback.onComplete();
            return null;
        }).when(answers).answerDocument(anyString(), anyString(), anyList(), any(), same(token), any());

        service(Runnable::run).start(command("kb"), output, token);

        @SuppressWarnings("unchecked") ArgumentCaptor<List<ModelMessage>> history = ArgumentCaptor.forClass(List.class);
        verify(knowledge).prepareDocument(eq(1L), contains("完整素材"), history.capture(), any(), same(token));
        assertEquals(List.of("之前的问题", "之前的回答"), history.getValue().stream().map(ModelMessage::getContent).toList());
        verifyNoInteractions(tags);
        verify(answers, never()).answer(any(), any(), any(), any(), any(), any());
        verify(usage).record(1L, 7L, "INTERVIEW", 0, 0, 8);
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("面试点评"), eq("DONE"), isNull(), isNull(), anyString());
    }

    @Test void saveFailureIsNotRetriedByDisconnectAndDoesNotEmitDone() {
        output.cancelOnComplete = true;
        doThrow(new IllegalStateException("database unavailable")).when(sessions)
                .saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), anyString(), anyString(), nullable(String.class), isNull(), anyString());
        service(Runnable::run).start(command("direct"), output, token);
        response.complete("回答");
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("回答"), eq("DONE"), isNull(), isNull(), anyString());
        assertEquals(-1, index(ChatEvent.Done.class));
        assertEquals(-1, index(ChatEvent.Message.class));
        assertEquals(1, output.events.stream().filter(ChatEvent.Error.class::isInstance).count());
        assertEquals(1, output.completed.get());
    }

    @Test void usageCollectorFailureIsBypassedAndAnswerStillSavesAndCompletes() {
        doThrow(new IllegalStateException("usage unavailable")).when(usage).record(any(), any(), anyString(), anyInt(), anyInt(), anyInt());
        service(Runnable::run).start(command("direct"), output, token);
        response.complete("回答");
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("回答"), eq("DONE"), isNull(), isNull(), anyString());
        assertNotEquals(-1, index(ChatEvent.Done.class));
        assertEquals(-1, index(ChatEvent.Error.class));
    }

    @Test void cancellationWhileQueuedDoesNotPrepareOrExecuteAnAgent() {
        AtomicReference<Runnable> queued = new AtomicReference<>();
        service(queued::set).start(command("direct"), output, token);
        token.cancel();
        queued.get().run();
        verifyNoInteractions(agents, agent, usage, knowledge, documents);
        verify(sessions, never()).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), any(), anyString(), any());
        assertEquals(1, output.completed.get());
    }

    @Test void cancellationAtEndOfAssemblyClosesPreparedAgentWithoutStartingOrRecordingUsage() {
        var meter = mock(UsageCapturingModelPort.class);
        when(agents.prepare(anyLong(), anyLong(), anyLong(), anyString(), any(), any(), any(), anyBoolean()))
                .thenAnswer(call -> {
                    token.cancel();
                    return new AgentChatService.Prepared(new PreparedAgent.Chat(agent, List.of()), meter, null, List.of());
                });
        service(Runnable::run).start(command("direct"), output, token);
        verify(agent, never()).send(anyString());
        verify(agent).close();
        verifyNoInteractions(meter, usage);
        assertEquals(1, output.completed.get());
        assertEquals(-1, index(ChatEvent.Done.class));
    }

    @Test void offlineKnowledgeFollowupUsesOnlyOwnedEarlierCompletedUserQuestions() {
        when(sessions.listRecentMessages(7L, 16)).thenReturn(List.of(
                message(11L, 1L, "USER", "DONE", "联网查官网"),
                message(10L, 1L, "USER", "DONE", "不要联网，继续讲第二章"),
                message(9L, 2L, "USER", "DONE", "解释 Java 泛型"),
                message(8L, 1L, "ASSISTANT", "DONE", "解释 Java 泛型"),
                message(8L, 1L, "USER", "DONE", "其他会话问题").toBuilder().sessionId(99L).build(),
                message(7L, 1L, "USER", "CANCELLED", "解释 Java 泛型"),
                message(6L, 1L, "USER", "DONE", "总结我的笔记")));

        service(Runnable::run).start(new ChatCommand(1L, "不要联网，继续讲第二章", "auto", "7", true), output, token);

        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && "KNOWLEDGE".equals(route.route()) && "followup_scope".equals(route.reason())));
        verify(knowledge).prepareRag(eq(1L), eq(Set.of("Java")), any(), same(token));
        verify(answers).answer(eq("不要联网，继续讲第二章"), eq("总结我的笔记\n不要联网，继续讲第二章"),
                eq(1L), eq(List.of("Java")), any(), same(token), any());
        verifyNoInteractions(agents);
        kbCallback.get().onDelta("第二章解释");
        kbCallback.get().onComplete();
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("第二章解释"), eq("DONE"), isNull(), isNull(), anyString());
    }

    @Test void privateFollowupAskingForWebClarifiesWithoutPreparingEitherExecutor() {
        when(sessions.listRecentMessages(7L, 16)).thenReturn(List.of(
                message(6L, 1L, "USER", "DONE", "总结我的文档")));

        service(Runnable::run).start(new ChatCommand(1L, "那把它联网搜索一下", "auto", "7", true), output, token);

        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Route route
                && "CLARIFY".equals(route.route())));
        verifyNoInteractions(agents, knowledge);
        assertNotEquals(-1, index(ChatEvent.Content.class));
        assertNotEquals(-1, index(ChatEvent.Done.class));
    }

    @Test void deadlineSavesPartialAnswerOnceAndReportsErrorWithoutDone() throws Exception {
        var executions = new cn.ray.domain.agent.service.execution.AgentExecutionService(
                new cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher(
                        new cn.ray.domain.agent.service.execution.node.ReactExecutionNode(),
                        new cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode()),
                new cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode(),
                new cn.ray.domain.agent.service.execution.ExecutionLimits(3, 2, java.time.Duration.ofMillis(300)));
        var service = new ChatApplicationService(agents, knowledge, new ChatIntentRouter(), documents, sessions, tags,
                auth, executions, new FinalizeNode(sessions, usage), Runnable::run);
        service.start(command("direct"), output, token);
        delta.get().accept("部分回答");
        assertTrue(output.finished.await(2, java.util.concurrent.TimeUnit.SECONDS));
        response.complete("迟到回答");
        token.cancel();
        verify(sessions).saveMessage(7L, 1L, "ASSISTANT", "部分回答", "DONE", null);
        verify(usage, times(1)).record(1L, 7L, "AGENT", 3, 2, 5);
        assertEquals(1, output.events.stream().filter(ChatEvent.Error.class::isInstance).count());
        assertTrue(output.events.stream().anyMatch(event -> event instanceof ChatEvent.Error error
                && error.message().contains("总耗时预算")));
        assertEquals(1, output.events.stream().filter(ChatEvent.Request.class::isInstance).count());
        assertEquals(-1, index(ChatEvent.Done.class));
        assertEquals(1, output.completed.get());
        verify(agent, times(1)).close();
    }

    @Test void blockedKnowledgeRetrievalCanFinishTheChatBeforeReturning() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(3, java.util.concurrent.TimeUnit.SECONDS));
            KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onDelta("迟到检索回答");
            callback.onComplete();
            return null;
        }).when(answers).answer(anyString(), eq(1L), anyCollection(), any(), same(token), any());
        var executions = new cn.ray.domain.agent.service.execution.AgentExecutionService(
                new cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher(
                        new cn.ray.domain.agent.service.execution.node.ReactExecutionNode(),
                        new cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode()),
                new cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode(),
                new cn.ray.domain.agent.service.execution.ExecutionLimits(3, 2, java.time.Duration.ofMillis(300)));
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var service = new ChatApplicationService(agents, knowledge, new ChatIntentRouter(), documents, sessions, tags,
                    auth, executions, new FinalizeNode(sessions, usage), worker);
            service.start(command("kb"), output, token);
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(output.finished.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, release.getCount(), "聊天应在同步检索返回前完成超时收尾");
            release.countDown();
            worker.submit(() -> {}).get(1, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, output.completed.get());
            assertEquals(1, output.events.stream().filter(ChatEvent.Error.class::isInstance).count());
            assertEquals(-1, index(ChatEvent.Content.class));
            assertEquals(-1, index(ChatEvent.Done.class));
            verify(sessions, never()).saveMessage(anyLong(), anyLong(), eq("ASSISTANT"), anyString(), anyString(), any());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test void knowledgeModeEmitsLatencyMetricsBeforeDone() {
        doAnswer(call -> {
            KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onDelta("知识库回答");
            callback.onComplete();
            return null;
        }).when(answers).answer(anyString(), eq(1L), anyCollection(), any(), same(token), any());

        service(Runnable::run).start(command("kb"), output, token);

        int metricsIndex = index(ChatEvent.Metrics.class);
        int doneIndex = index(ChatEvent.Done.class);
        assertTrue(metricsIndex >= 0, "知识库模式应下发 Metrics 事件");
        assertTrue(metricsIndex < doneIndex, "Metrics 应在 Done 之前下发");
        ChatEvent.Metrics metrics = (ChatEvent.Metrics) output.events.get(metricsIndex);
        assertTrue(metrics.values().get("preparationMs") >= 0);
        assertTrue(metrics.values().get("firstContentMs") >= 0);
        assertTrue(metrics.values().get("totalMs") >= 0);
        int summaryIndex = index(ChatEvent.ExecutionSummary.class);
        assertTrue(summaryIndex >= 0 && summaryIndex < doneIndex, "Done 前应下发脱敏 ExecutionSummary 事件");
        ChatEvent.ExecutionSummary summary = (ChatEvent.ExecutionSummary) output.events.get(summaryIndex);
        assertEquals("COMPLETED", summary.status());
        assertFalse(summary.toString().contains("test-key"));
        assertFalse(summary.toString().contains("问题"));
    }

    @Test void preparationTimeoutDuringSummaryTriggersTimeLimitCircuitBreakerWithTraceSummary() throws Exception {
        var blocked = new java.util.concurrent.CountDownLatch(1);
        var cancelledLatch = new java.util.concurrent.CountDownLatch(1);
        when(agents.prepare(anyLong(), anyLong(), anyLong(), anyString(), any(), any(), any(), anyBoolean()))
                .thenAnswer(call -> {
                    cn.ray.domain.agent.service.execution.CancellationSignal sig = call.getArgument(6);
                    sig.onCancel(cancelledLatch::countDown);
                    blocked.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    throw new java.util.concurrent.CancellationException("准备阶段被超时取消");
                });
        var executions = new cn.ray.domain.agent.service.execution.AgentExecutionService(
                new cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher(
                        new cn.ray.domain.agent.service.execution.node.ReactExecutionNode(),
                        new cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode()),
                new cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode(),
                new cn.ray.domain.agent.service.execution.ExecutionLimits(3, 2, java.time.Duration.ofMillis(200)));
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var service = new ChatApplicationService(agents, knowledge, new ChatIntentRouter(), documents, sessions, tags,
                    auth, executions, new FinalizeNode(sessions, usage), worker);
            service.start(command("direct"), output, token);
            assertTrue(cancelledLatch.await(1, java.util.concurrent.TimeUnit.SECONDS), "准备期超限应主动取消底层请求");
            blocked.countDown();
            assertTrue(output.finished.await(2, java.util.concurrent.TimeUnit.SECONDS));

            int summaryIdx = index(ChatEvent.ExecutionSummary.class);
            int errorIdx = index(ChatEvent.Error.class);
            assertTrue(summaryIdx >= 0 && summaryIdx < errorIdx, "超时熔断应在 Error 前下发 ExecutionSummary");
            ChatEvent.ExecutionSummary summary = (ChatEvent.ExecutionSummary) output.events.get(summaryIdx);
            assertEquals("FAILED", summary.status());
            assertEquals("TIME_LIMIT", summary.stopReason());
            assertEquals("TIME_LIMIT", summary.terminalReason());
            ChatEvent.Error error = (ChatEvent.Error) output.events.get(errorIdx);
            assertTrue(error.message().contains("总耗时预算"));
            assertEquals(-1, index(ChatEvent.Done.class));
        } finally {
            blocked.countDown();
            worker.shutdownNow();
        }
    }

    private ChatApplicationService service(Executor executor) {
        return new ChatApplicationService(agents, knowledge, new ChatIntentRouter(), documents, sessions, tags, auth,
                ChatTestSupport.executions(), new FinalizeNode(sessions, usage), executor);
    }
    private ChatCommand command(String mode) { return new ChatCommand(1L, "问题", mode, "7", true); }
    private PreparedAgent.Knowledge prepared(AgentExecutionType type) {
        return new PreparedAgent.Knowledge(type, answers, 1L, type == AgentExecutionType.RAG ? List.of("Java") : null,
                ModelConfig.builder().build(), type == AgentExecutionType.DOCUMENT ? "全文" : null, List.of(), List.of());
    }
    private static MessageEntity message(long id, long user, String role, String status, String text) {
        return MessageEntity.builder().id(id).sessionId(7L).userId(user).role(role).status(status).content(text).build();
    }
    private int index(Class<? extends ChatEvent> type) {
        for (int index = 0; index < output.events.size(); index++) if (type.isInstance(output.events.get(index))) return index;
        return -1;
    }
    private class Output implements ChatOutput {
        final List<ChatEvent> events = new CopyOnWriteArrayList<>();
        final AtomicInteger completed = new AtomicInteger();
        final java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        boolean cancelOnComplete;
        @Override public void onEvent(ChatEvent event) { events.add(event); }
        @Override public void complete() {
            completed.incrementAndGet();
            if (cancelOnComplete) token.cancel();
            finished.countDown();
        }
    }
}
