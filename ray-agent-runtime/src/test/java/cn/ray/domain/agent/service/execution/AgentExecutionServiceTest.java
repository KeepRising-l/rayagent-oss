package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback;
import cn.ray.runtime.support.ChatTestSupport;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionServiceTest {
    @Test void reactEventsAndFinalResultUseExistingAgentAndCloseOnlyOnce() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        var response = new CompletableFuture<String>();
        when(agent.send("问题")).thenReturn(response);
        AtomicReference<Consumer<String>> content = new AtomicReference<>();
        doAnswer(call -> { content.set(call.getArgument(0)); return null; }).when(agent).setStreamDeltaSink(any());
        var token = new ExecutionCancellation();
        var events = new CopyOnWriteArrayList<ExecutionEvent>();
        var result = ChatTestSupport.executions().execute(chat(agent, true), token, events::add);
        content.get().accept("增量");
        response.complete("完整回答");
        assertEquals(ExecutionStatus.COMPLETED, result.get(1, TimeUnit.SECONDS).status());
        assertEquals("完整回答", result.get().text());
        token.cancel();
        content.get().accept("迟到片段");
        assertEquals(List.of(new ExecutionEvent.Content("增量")), events);
        verify(agent).send("问题");
        verify(agent).close();
    }

    @Test void cancellationFreezesPartialTextAndIgnoresLateCompletion() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        var response = new CompletableFuture<String>();
        when(agent.send(anyString())).thenReturn(response);
        AtomicReference<Consumer<String>> content = new AtomicReference<>();
        doAnswer(call -> { content.set(call.getArgument(0)); return null; }).when(agent).setStreamDeltaSink(any());
        var token = new ExecutionCancellation();
        var events = new CopyOnWriteArrayList<ExecutionEvent>();
        var result = ChatTestSupport.executions().execute(chat(agent, true), token, events::add);
        content.get().accept("半截");
        token.cancel();
        response.completeExceptionally(new IllegalStateException("迟到错误"));
        content.get().accept("迟到文字");
        assertEquals(ExecutionStatus.CANCELLED, result.get(1, TimeUnit.SECONDS).status());
        assertEquals("半截", result.get().text());
        assertEquals(1, events.size());
        verify(agent).close();
    }

    @Test void cancellingReturnedFutureAlsoCancelsAndClosesTheAgent() {
        var agent = mock(ReactLoopAgent.class);
        when(agent.send(anyString())).thenReturn(new CompletableFuture<>());
        var token = new ExecutionCancellation();
        var result = ChatTestSupport.executions().execute(chat(agent, true), token, event -> {});
        result.cancel(false);
        assertTrue(token.isCancelled());
        verify(agent).close();
    }

    @Test void alreadyCancelledRequestClosesPreparedAgentWithoutSending() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        var token = new ExecutionCancellation();
        token.cancel();
        var result = ChatTestSupport.executions().execute(chat(agent, true), token, event -> fail("不应输出"));
        assertEquals(ExecutionStatus.CANCELLED, result.get().status());
        verify(agent, never()).send(anyString());
        verify(agent).close();
    }

    @Test void memoryConfirmationCanSuppressUnverifiedModelText() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        doAnswer(call -> { Consumer<String> sink = call.getArgument(0); sink.accept("模型口头承诺"); return null; })
                .when(agent).setStreamDeltaSink(any());
        when(agent.send(anyString())).thenReturn(CompletableFuture.completedFuture("模型最终文本"));
        var events = new CopyOnWriteArrayList<ExecutionEvent>();
        var result = ChatTestSupport.executions().execute(chat(agent, false), new ExecutionCancellation(), events::add).get();
        assertTrue(events.isEmpty());
        assertEquals("模型最终文本", result.text());
    }

    @Test void encodedModelFailureIsATerminalErrorWithoutASecondExecution() throws Exception {
        var agent = mock(ReactLoopAgent.class);
        when(agent.send(anyString())).thenReturn(CompletableFuture.completedFuture("错误: 上游失败"));
        var result = ChatTestSupport.executions().execute(chat(agent, true), new ExecutionCancellation(), event -> {}).get();
        assertEquals(ExecutionStatus.FAILED, result.status());
        assertEquals("上游失败", result.error());
        verify(agent).send("问题");
        verify(agent).close();
    }

    @Test void ragDispatchCarriesUsageAndSuppressesDuplicateTerminalCallbacks() throws Exception {
        var answers = mock(KnowledgeAnswerService.class);
        doAnswer(call -> {
            KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onMiss();
            callback.onDelta("回答");
            callback.onUsage(ModelChunk.TokenUsage.builder().totalTokens(9).build());
            callback.onComplete();
            callback.onComplete();
            callback.onError("迟到错误");
            callback.onDelta("迟到文字");
            return null;
        }).when(answers).answer(anyString(), eq(7L), eq(List.of("Java")), any(), any(), any());
        var prepared = knowledge(answers, AgentExecutionType.RAG);
        var events = new CopyOnWriteArrayList<ExecutionEvent>();
        var result = ChatTestSupport.executions().execute(new ExecutionRequest(prepared, "问题", true),
                new ExecutionCancellation(), events::add).get();
        assertEquals(ExecutionStatus.COMPLETED, result.status());
        assertEquals("回答", result.text());
        assertEquals(9, result.usage().getTotalTokens());
        assertEquals(List.of(new ExecutionEvent.Miss(), new ExecutionEvent.Content("回答")), events);
        verify(answers, never()).answerDocument(any(), any(), any(), any(), any(), any());
    }

    @Test void documentDispatchDoesNotInvokeRetrievalAnswer() throws Exception {
        var answers = mock(KnowledgeAnswerService.class);
        doAnswer(call -> { KnowledgeStreamCallback callback = call.getArgument(5); callback.onDelta("全文回答"); callback.onComplete(); return null; })
                .when(answers).answerDocument(eq("问题"), eq("全文"), eq(List.of()), any(), any(), any());
        var result = ChatTestSupport.executions().execute(new ExecutionRequest(knowledge(answers, AgentExecutionType.DOCUMENT),
                "问题", true), new ExecutionCancellation(), event -> {}).get();
        assertEquals("全文回答", result.text());
        verify(answers, never()).answer(any(), any(), any(), any(), any(), any());
    }

    @Test void cancellationActionsAndSubscriptionAreIsolatedAndRunOnceEvenWhenOneThrows() throws Exception {
        var token = new ExecutionCancellation();
        Flow.Subscription subscription = mock(Flow.Subscription.class);
        AtomicInteger calls = new AtomicInteger();
        token.bind(subscription);
        token.onCancel(() -> { throw new IllegalStateException("单个资源清理失败"); });
        token.onCancel(calls::incrementAndGet);
        var other = new ExecutionCancellation();
        CompletableFuture.allOf(CompletableFuture.runAsync(token::cancel), CompletableFuture.runAsync(token::cancel)).get();
        token.onCancel(calls::incrementAndGet);
        assertEquals(2, calls.get());
        assertFalse(other.isCancelled());
        verify(subscription).cancel();
    }

    @Test void racingRegistrationAndCancellationNeverExecutesAnActionTwice() {
        for (int index = 0; index < 50; index++) {
            var token = new ExecutionCancellation();
            var calls = new AtomicInteger();
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> token.onCancel(calls::incrementAndGet)),
                    CompletableFuture.runAsync(token::cancel)).join();
            assertEquals(1, calls.get());
        }
    }

    @Test void racingCompletionAndCancellationProducesOneImmutableResultAndOneCleanup() throws Exception {
        for (int index = 0; index < 30; index++) {
            var agent = mock(ReactLoopAgent.class);
            var response = new CompletableFuture<String>();
            when(agent.send(anyString())).thenReturn(response);
            var token = new ExecutionCancellation();
            var result = ChatTestSupport.executions().execute(chat(agent, true), token, event -> {});
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> response.complete("完成")),
                    CompletableFuture.runAsync(token::cancel)).get(2, TimeUnit.SECONDS);
            var snapshot = result.get();
            assertTrue(snapshot.status() == ExecutionStatus.COMPLETED || snapshot.status() == ExecutionStatus.CANCELLED);
            assertSame(snapshot, result.get());
            verify(agent).close();
        }
    }

    private static ExecutionRequest chat(ReactLoopAgent agent, boolean stream) {
        return new ExecutionRequest(new PreparedAgent.Chat(agent, List.of()), "问题", stream);
    }
    private static PreparedAgent.Knowledge knowledge(KnowledgeAnswerService answers, AgentExecutionType type) {
        return new PreparedAgent.Knowledge(type, answers, 7L, type == AgentExecutionType.RAG ? List.of("Java") : null,
                ModelConfig.builder().build(), type == AgentExecutionType.DOCUMENT ? "全文" : null, List.of(), List.of());
    }
}
