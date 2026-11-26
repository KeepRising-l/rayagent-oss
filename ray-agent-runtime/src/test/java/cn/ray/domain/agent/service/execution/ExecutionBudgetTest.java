package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher;
import cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode;
import cn.ray.domain.agent.service.execution.node.ReactExecutionNode;
import cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;
import cn.ray.domain.agent.service.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExecutionBudgetTest {
    @Test void invalidLimitsFailAndZeroToolsIsAllowed() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionLimits(0, 1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionLimits(1, -1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionLimits(1, 1, Duration.ZERO));
        assertEquals(0, new ExecutionLimits(1, 0, Duration.ofSeconds(1)).maxToolCalls());
    }

    @Test void monotonicTimeAndRequestCountersAreIndependent() {
        var clock = new AtomicLong();
        var first = new ExecutionControl(new ExecutionLimits(1, 1, Duration.ofSeconds(1)), clock::get);
        var second = new ExecutionControl(new ExecutionLimits(1, 0, Duration.ofSeconds(1)), clock::get);
        first.start();
        second.start();
        var call = first.beginModel();
        var usage = ModelChunk.TokenUsage.builder().totalTokens(7).build();
        call.end(ExecutionControl.Outcome.COMPLETED, usage);
        call.end(ExecutionControl.Outcome.COMPLETED, usage);
        assertEquals(1, first.snapshot().usageCalls());
        assertEquals(7, first.snapshot().reportedTotalTokens());
        assertEquals(0, second.snapshot().modelCalls());
        assertNotEquals(first.requestId(), second.requestId());
        clock.set(TimeUnit.SECONDS.toNanos(1));
        assertEquals(ExecutionControl.Reason.TIME_LIMIT,
                assertThrows(ExecutionControl.LimitExceeded.class, () -> first.beginTool("count")).reason());
    }

    @Test void concurrentReservationsCannotOverrunTheToolLimit() {
        var control = new ExecutionControl(new ExecutionLimits(1, 3, Duration.ofSeconds(10)));
        control.start();
        var admitted = new AtomicInteger();
        var attempts = java.util.stream.IntStream.range(0, 24).mapToObj(index -> CompletableFuture.runAsync(() -> {
            try { control.beginTool("count").end(ExecutionControl.Outcome.RETURNED, null); admitted.incrementAndGet(); }
            catch (ExecutionControl.LimitExceeded expected) { /* 其余请求被预算拒绝 */ }
        })).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(attempts).join();
        assertEquals(3, admitted.get());
        assertEquals(3, control.snapshot().toolCalls());
    }

    @Test void anExceededBudgetRejectsOtherCallsAndCancellationKeepsItsOwnTerminalReason() {
        var control = new ExecutionControl(new ExecutionLimits(1, 0, Duration.ofSeconds(10)));
        control.start();
        assertThrows(ExecutionControl.LimitExceeded.class, () -> control.beginTool("count"));
        assertEquals(ExecutionControl.Reason.TOOL_CALL_LIMIT,
                assertThrows(ExecutionControl.LimitExceeded.class, control::beginModel).reason());
        assertEquals(0, control.snapshot().modelCalls());
        control.finish(ExecutionStatus.CANCELLED);
        assertEquals("CANCELLED", control.snapshot().terminalReason());
        assertEquals(ExecutionControl.Reason.TOOL_CALL_LIMIT, control.snapshot().stopReason());
    }

    @Test void traceIsBoundedAndSnapshotsRemainImmutableAfterLateCallbacks() {
        var control = new ExecutionControl(ExecutionLimits.defaults());
        control.start();
        var active = control.beginModel();
        for (int index = 0; index < 180; index++) control.queryContext((long) index, true);
        control.finish(ExecutionStatus.CANCELLED);
        var frozen = control.snapshot();
        active.end(ExecutionControl.Outcome.COMPLETED, ModelChunk.TokenUsage.builder().totalTokens(99).build());
        assertEquals(128, frozen.events().size());
        assertTrue(frozen.truncated());
        assertEquals(frozen, control.snapshot());
        assertThrows(UnsupportedOperationException.class, () -> frozen.events().clear());
        assertThrows(java.util.concurrent.CancellationException.class, control::beginModel);
    }

    @Test void aBatchOfToolCallsStopsBeforeTheFirstDisallowedSideEffect() throws Exception {
        var model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder().toolCalls(List.of(
                toolCall("a", "count"), toolCall("b", "count"), toolCall("c", "count"))).done(true).build()));
        var executed = new AtomicInteger();
        var control = new ExecutionControl(new ExecutionLimits(5, 2, Duration.ofSeconds(5)));
        try (var agent = agent(model, tool(executed))) {
            var result = service().execute(request(agent, true, control), new ExecutionCancellation(), event -> {}).get(2, TimeUnit.SECONDS);
            assertEquals(ExecutionStatus.FAILED, result.status());
            assertTrue(result.error().contains("工具调用次数上限"));
            assertEquals(2, executed.get());
            verify(model, times(1)).stream(any(), anyList());
            assertEquals("TOOL_CALL_LIMIT", control.snapshot().terminalReason());
        }
    }

    @Test void completedModelUsageIsRecordedOnceDespiteStreamCleanup() throws Exception {
        var model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder().content("回答")
                .usage(ModelChunk.TokenUsage.builder().promptTokens(3).completionTokens(4).totalTokens(7).build())
                .done(true).build()));
        var control = new ExecutionControl(ExecutionLimits.defaults());
        try (var agent = agent(model, tool(new AtomicInteger()))) {
            assertEquals(ExecutionStatus.COMPLETED, service().execute(request(agent, true, control),
                    new ExecutionCancellation(), event -> {}).get(2, TimeUnit.SECONDS).status());
            assertEquals(1, control.snapshot().modelCalls());
            assertEquals(1, control.snapshot().usageCalls());
            assertEquals(7, control.snapshot().reportedTotalTokens());
            assertEquals(1, control.snapshot().events().stream().filter(event ->
                    event.stage().equals("model") && event.state().equals("COMPLETED")).count());
            assertEquals("COMPLETED", control.snapshot().terminalReason());
        }
    }

    @Test void retrievalMissDoesNotConsumeAModelCall() throws Exception {
        var model = mock(ModelPort.class);
        var retriever = mock(cn.ray.domain.knowledge.service.rag.HybridRetriever.class);
        var answers = new cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService(retriever,
                new cn.ray.domain.knowledge.service.rag.CitationAssembler(), model, 12, 5, .45);
        var prepared = new PreparedAgent.Knowledge(cn.ray.domain.agent.model.enums.AgentExecutionType.RAG,
                answers, 1L, List.of("Java"), ModelConfig.builder().build(), null, List.of(), List.of());
        var control = new ExecutionControl(ExecutionLimits.defaults());
        var result = service().execute(new ExecutionRequest(prepared, "问题", true, List.of(), null, control),
                new ExecutionCancellation(), event -> {}).get(2, TimeUnit.SECONDS);
        assertEquals(ExecutionStatus.COMPLETED, result.status());
        assertEquals(0, control.snapshot().modelCalls());
        assertTrue(control.snapshot().events().stream().anyMatch(event -> event.stage().equals("retrieval")
                && event.detail().equals("chunks_0")));
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void modelLimitFailsEvenWhenUnverifiedContentIsSuppressed(boolean streaming) throws Exception {
        var model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder().content("部分回答")
                .toolCalls(List.of(toolCall("a", "count"))).done(true).build()));
        var control = new ExecutionControl(new ExecutionLimits(1, 5, Duration.ofSeconds(5)));
        var executed = new AtomicInteger();
        try (var agent = agent(model, tool(executed))) {
            var result = service().execute(request(agent, streaming, control), new ExecutionCancellation(), event -> {})
                    .get(2, TimeUnit.SECONDS);
            assertEquals(ExecutionStatus.FAILED, result.status());
            assertTrue(result.error().contains("模型调用次数上限"));
            assertEquals(streaming ? "部分回答" : "", result.text());
            assertEquals(1, executed.get());
            verify(model, times(1)).stream(any(), anyList());
            assertEquals(1, control.snapshot().modelCalls());
        }
    }

    @Test void knowledgeTimeoutRetainsUsageReportedBeforeTheStreamEnds() throws Exception {
        var model = mock(ModelPort.class);
        var cancelled = new CountDownLatch(1);
        when(model.stream(any(), anyList())).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            public void request(long count) {
                subscriber.onNext(ModelChunk.builder().content("部分文档回答")
                        .usage(ModelChunk.TokenUsage.builder().promptTokens(3).completionTokens(4).totalTokens(7).build()).build());
            }
            public void cancel() { cancelled.countDown(); }
        }));
        var retriever = mock(cn.ray.domain.knowledge.service.rag.HybridRetriever.class);
        var answers = new cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService(retriever,
                new cn.ray.domain.knowledge.service.rag.CitationAssembler(), model, 12, 5, .45);
        var prepared = new PreparedAgent.Knowledge(cn.ray.domain.agent.model.enums.AgentExecutionType.DOCUMENT,
                answers, 1L, null, ModelConfig.builder().build(), "资料", List.of(), List.of());
        var control = new ExecutionControl(new ExecutionLimits(2, 1, Duration.ofMillis(300)));
        var result = service().execute(new ExecutionRequest(prepared, "问题", true, List.of(), null, control),
                new ExecutionCancellation(), event -> {}).get(2, TimeUnit.SECONDS);
        assertEquals(ExecutionStatus.FAILED, result.status());
        assertEquals(7, result.usage().getTotalTokens());
        assertEquals(7, control.snapshot().reportedTotalTokens());
        assertEquals(1, control.snapshot().usageCalls());
        assertTrue(cancelled.await(1, TimeUnit.SECONDS));
        verifyNoInteractions(retriever);
    }

    @Test void unknownToolNamesAndArgumentsNeverEnterTheExecutionTrace() throws Exception {
        var model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder()
                .toolCalls(List.of(toolCall("a", "private_name_abcdef"))).done(true).build()));
        var control = new ExecutionControl(new ExecutionLimits(1, 1, Duration.ofSeconds(5)));
        try (var agent = agent(model, tool(new AtomicInteger()))) {
            service().execute(request(agent, true, control), new ExecutionCancellation(), event -> {}).get(2, TimeUnit.SECONDS);
            String trace = control.snapshot().toString();
            assertTrue(trace.contains("unregistered"));
            assertFalse(trace.contains("private_name_abcdef"));
            assertFalse(trace.contains("sensitive_argument_value"));
            assertFalse(trace.contains("private_question_value"));
        }
    }

    @Test void totalDeadlineFreezesPartialOutputCancelsSubscriptionAndIgnoresLateData() throws Exception {
        var model = mock(ModelPort.class);
        var upstream = new AtomicReference<Flow.Subscriber<? super ModelChunk>>();
        var subscribed = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        when(model.stream(any(), anyList())).thenReturn(subscriber -> {
            upstream.set(subscriber);
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long count) { subscriber.onNext(ModelChunk.builder().content("半截").build()); subscribed.countDown(); }
                public void cancel() { cancelled.countDown(); }
            });
        });
        var token = new ExecutionCancellation();
        var tokenCancelled = new CountDownLatch(1);
        token.onCancel(tokenCancelled::countDown);
        var control = new ExecutionControl(new ExecutionLimits(3, 2, Duration.ofMillis(300)));
        var events = new CopyOnWriteArrayList<ExecutionEvent>();
        try (var agent = agent(model, tool(new AtomicInteger()))) {
            var future = service().execute(request(agent, true, control), token, events::add);
            assertTrue(subscribed.await(1, TimeUnit.SECONDS));
            var result = future.get(2, TimeUnit.SECONDS);
            assertEquals(ExecutionStatus.FAILED, result.status());
            assertEquals("半截", result.text());
            assertEquals(ExecutionControl.Reason.TIME_LIMIT, control.snapshot().stopReason());
            assertTrue(cancelled.await(1, TimeUnit.SECONDS));
            assertTrue(tokenCancelled.await(1, TimeUnit.SECONDS));
            var snapshot = control.snapshot();
            upstream.get().onNext(ModelChunk.builder().content("迟到文字").done(true).build());
            upstream.get().onComplete();
            assertEquals(snapshot, control.snapshot());
            assertEquals(1, events.size());
            assertSame(result, future.get());
        }
    }

    @Test void slowCompletionCallbackDoesNotBlockAnotherRequestsDeadline() throws Exception {
        var firstAgent = mock(ReactLoopAgent.class);
        var secondAgent = mock(ReactLoopAgent.class);
        when(firstAgent.send(anyString())).thenReturn(new CompletableFuture<>());
        when(secondAgent.send(anyString())).thenReturn(new CompletableFuture<>());
        var release = new CountDownLatch(1);
        var callbackStarted = new CountDownLatch(1);
        var limits = new ExecutionLimits(2, 1, Duration.ofMillis(200));
        try {
            var first = service().execute(request(firstAgent, true, new ExecutionControl(limits)), new ExecutionCancellation(), event -> {});
            first.thenAccept(result -> {
                callbackStarted.countDown();
                try { release.await(2, TimeUnit.SECONDS); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            });
            var second = service().execute(request(secondAgent, true, new ExecutionControl(limits)), new ExecutionCancellation(), event -> {});
            assertTrue(callbackStarted.await(1, TimeUnit.SECONDS));
            assertEquals(ExecutionStatus.FAILED, second.get(1, TimeUnit.SECONDS).status());
        } finally { release.countDown(); }
    }

    @Test void deadlineReturnsWhileAnExternalSynchronousToolIsStillRunning() throws Exception {
        var model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder()
                .toolCalls(List.of(toolCall("a", "waiting_tool"))).done(true).build()));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Tool waiting = new Tool() {
            public String name() { return "waiting_tool"; }
            public String description() { return "等待外部操作"; }
            public Map<String, Object> parameterSchema() { return Map.of("type", "object"); }
            public String execute(String arguments, ToolContext context) {
                entered.countDown();
                try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("测试工具被中断", failure);
                }
                return "迟到结果";
            }
        };
        var registry = new InMemoryToolRegistry();
        registry.register(waiting);
        var turn = new AtomicReference<CompletableFuture<String>>();
        try (var agent = new ReactLoopAgent("waiting-test", AgentOptions.builder().build(), 1L, model, registry) {
            @Override public CompletableFuture<String> send(String question) {
                var future = super.send(question);
                turn.set(future);
                return future;
            }
        }) {
            var control = new ExecutionControl(new ExecutionLimits(3, 2, Duration.ofMillis(300)));
            try {
                var result = service().execute(request(agent, true, control), new ExecutionCancellation(), event -> {});
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                assertEquals(ExecutionStatus.FAILED, result.get(1, TimeUnit.SECONDS).status());
                assertEquals(1, release.getCount(), "调用方应已收到超时，外部同步工具此时仍在等待");
            } finally { release.countDown(); }
            turn.get().get(1, TimeUnit.SECONDS);
            verify(model, times(1)).stream(any(), anyList());
            assertEquals("TIME_LIMIT", control.snapshot().terminalReason());
        }
    }

    @Test void reusedControlIsRejectedWithoutCancellingItsFirstExecution() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        when(agent.send(anyString())).thenReturn(new CompletableFuture<>());
        var token = new ExecutionCancellation();
        var control = new ExecutionControl(ExecutionLimits.defaults());
        var request = request(agent, true, control);
        var execution = service();
        var first = execution.execute(request, token, event -> {});
        assertThrows(IllegalStateException.class, () -> execution.execute(request, new ExecutionCancellation(), event -> {}));
        assertFalse(first.isDone());
        verify(agent, never()).close();
        token.cancel();
        assertEquals(ExecutionStatus.CANCELLED, first.get().status());
        assertThrows(IllegalStateException.class, () -> execution.execute(request, new ExecutionCancellation(), event -> {}));
        verify(agent, times(1)).close();
    }

    @Test void queryRewriteSharesModelBudgetAndUsageWithDownstreamRagExecution() throws Exception {
        var model = mock(ModelPort.class);
        when(model.generateWithUsage(any(), anyList(), any())).thenReturn(new ModelPort.Generation(
                "ReactLoopAgent 的终止条件有哪些",
                ModelChunk.TokenUsage.builder().promptTokens(12).completionTokens(8).totalTokens(20).build()));
        when(model.stream(any(), anyList())).thenReturn(stream(ModelChunk.builder().content("包含完成、预算超限与取消 [1]")
                .usage(ModelChunk.TokenUsage.builder().promptTokens(30).completionTokens(15).totalTokens(45).build())
                .done(true).build()));
        var retriever = mock(cn.ray.domain.knowledge.service.rag.HybridRetriever.class);
        when(retriever.retrieve(eq("ReactLoopAgent 的终止条件有哪些"), eq(1L), anyCollection(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of(cn.ray.domain.knowledge.model.valobj.KnowledgeChunk.builder()
                        .documentId(9L).chunkId(1L).documentTitle("架构设计").content("终止条件说明").similarity(0.88).build()));

        var rewriter = new cn.ray.application.kb.service.rag.QueryRewriteService(model, true, "test-model");
        var control = new ExecutionControl(new ExecutionLimits(2, 1, Duration.ofSeconds(5)));
        control.activate();
        var token = new ExecutionCancellation();
        token.attachControl(control);

        String rewritten = rewriter.rewrite("它的终止条件有哪些", List.of("ReactLoopAgent 是什么"), null, token);
        assertEquals("ReactLoopAgent 的终止条件有哪些", rewritten);
        assertEquals(1, control.snapshot().modelCalls(), "查询改写必须计入模型调用次数预算");
        assertEquals(20, control.snapshot().reportedTotalTokens());

        var answers = new cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService(
                retriever, new cn.ray.domain.knowledge.service.rag.CitationAssembler(), model, 12, 5, 0.45);
        var prepared = new PreparedAgent.Knowledge(cn.ray.domain.agent.model.enums.AgentExecutionType.RAG,
                answers, 1L, List.of("Java"), ModelConfig.builder().build(), null, List.of(), List.of());
        var result = service().execute(new ExecutionRequest(prepared, "它的终止条件有哪些", true, List.of(), rewritten, control),
                token, event -> {}).get(2, TimeUnit.SECONDS);

        assertEquals(ExecutionStatus.COMPLETED, result.status());
        var snap = control.snapshot();
        assertEquals(2, snap.modelCalls());
        assertEquals(2, snap.usageCalls());
        assertEquals(65, snap.reportedTotalTokens());
        assertEquals(1, snap.retrievedChunks());
    }

    private static AgentExecutionService service() {
        return new AgentExecutionService(new ExecutionDispatcher(new ReactExecutionNode(), new KnowledgeExecutionNode()),
                new ExecutionLifecycleNode());
    }
    private static ExecutionRequest request(ReactLoopAgent agent, boolean stream, ExecutionControl control) {
        return new ExecutionRequest(new PreparedAgent.Chat(agent, List.of()), "private_question_value", stream, List.of(), null, control);
    }
    private static ReactLoopAgent agent(ModelPort model, Tool tool) {
        var registry = new InMemoryToolRegistry();
        registry.register(tool);
        return new ReactLoopAgent("budget-test", AgentOptions.builder().build(), 1L, model, registry);
    }
    private static Tool tool(AtomicInteger executed) {
        return new Tool() {
            public String name() { return "count"; }
            public String description() { return "计数工具"; }
            public Map<String, Object> parameterSchema() { return Map.of("type", "object"); }
            public String execute(String arguments, ToolContext context) { executed.incrementAndGet(); return "ok"; }
        };
    }
    private static ChatMessage.ToolCall toolCall(String id, String name) {
        return ChatMessage.ToolCall.builder().id(id).name(name).arguments("{\"value\":\"sensitive_argument_value\"}").build();
    }
    private static Flow.Publisher<ModelChunk> stream(ModelChunk chunk) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;
            public void request(long count) {
                if (sent) return;
                sent = true;
                subscriber.onNext(chunk);
                subscriber.onComplete();
            }
            public void cancel() {}
        });
    }
}
