package cn.ray.application.agent.context;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.agent.model.LlmOverride;
import cn.ray.application.session.service.SessionService;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationContextServiceTest {
    private final SessionService sessions = mock(SessionService.class);
    private final ContextSummaryRepository repository = mock(ContextSummaryRepository.class);
    private final ModelPort model = mock(ModelPort.class);
    private final ConversationContextService service = new ConversationContextService(sessions, repository, model);
    private final LlmOverride llm = new LlmOverride("https://example.test", "test", "test");

    @BeforeEach void setUp() {
        when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder().id(7L).userId(1L).build()));
        when(repository.find(1L, 7L)).thenReturn(Optional.empty());
        when(repository.advance(anyLong(), anyLong(), any())).thenReturn(true);
    }

    @Test void summaryAdvancesOnceAndOriginalMessagesRemainUnchanged() {
        List<MessageEntity> original = history(20);
        when(sessions.listMessages(7L)).thenReturn(original);
        when(model.generate(any(), anyList(), any())).thenReturn("用户正在学习Java，要求解释调用关系。");

        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());

        assertEquals(12, prepared.history().size());
        assertEquals(20, original.size());
        assertEquals("消息1", original.get(0).getContent());
        ArgumentCaptor<ContextSummaryRepository.Summary> saved = ArgumentCaptor.forClass(ContextSummaryRepository.Summary.class);
        verify(repository).advance(eq(1L), eq(7L), saved.capture());
        assertEquals(8, saved.getValue().coveredMessageId());
        when(repository.find(1L, 7L)).thenReturn(Optional.of(saved.getValue()));

        var again = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());

        assertEquals(prepared.summary(), again.summary());
        assertEquals(prepared.history().stream().map(m -> m.getContent()).toList(),
                again.history().stream().map(m -> m.getContent()).toList());
        verify(model, times(1)).generate(any(), anyList(), any());
    }

    @Test void failedSummaryPreservesRawHistoryAndCoveragePosition() {
        when(sessions.listMessages(7L)).thenReturn(history(20));
        when(model.generate(any(), anyList(), any())).thenThrow(new IllegalStateException("暂不可用"));

        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());

        assertEquals(20, prepared.history().size());
        assertEquals("", prepared.summary());
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void fastReplyReusesStoredSummaryWithoutSynchronousModelCalls() {
        when(sessions.listMessages(7L)).thenReturn(history(30));
        when(repository.find(1L, 7L)).thenReturn(Optional.of(new ContextSummaryRepository.Summary(8, "已保存摘要")));

        var prepared = service.prepare(1, 7, 31, 12000, llm, CancellationSignal.none(), false);

        assertEquals("已保存摘要", prepared.summary());
        assertEquals(22, prepared.history().size());
        assertEquals("消息9", prepared.history().get(0).getContent());
        verifyNoInteractions(model);
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void cancelledAnswersCurrentMessageAndOtherUserMessagesAreExcluded() {
        List<MessageEntity> messages = new ArrayList<>(history(2));
        messages.add(MessageEntity.builder().id(3L).userId(1L).role("ASSISTANT").status("CANCELLED").content("半句话").build());
        messages.add(MessageEntity.builder().id(4L).userId(2L).role("USER").status("DONE").content("其他用户").build());
        messages.add(MessageEntity.builder().id(5L).userId(1L).role("USER").status("DONE").content("当前问题").build());
        when(sessions.listMessages(7L)).thenReturn(messages);

        var prepared = service.prepare(1, 7, 5, 12000, llm, CancellationSignal.none());

        assertEquals(2, prepared.history().size());
        verifyNoInteractions(model);
    }

    @Test void anotherUsersSessionCannotBeReadOrSummarized() {
        assertThrows(IllegalArgumentException.class,
                () -> service.prepare(2, 7, 21, 12000, llm, CancellationSignal.none()));
        verify(sessions, never()).listMessages(anyLong());
    }

    @Test void shortHistoryDoesNotTriggerSummary() {
        when(sessions.listMessages(7L)).thenReturn(history(12));
        assertEquals(12, service.prepare(1, 7, 13, 12000, llm, CancellationSignal.none()).history().size());
        verifyNoInteractions(model);
    }

    @Test void longFirstMessageIsSplitWithoutDroppingAnyCharacters() {
        var original = history(20);
        String text = "长😀文".repeat(220);
        original.get(0).setContent(text.repeat(3));
        when(sessions.listMessages(7L)).thenReturn(original);
        when(model.generate(any(), anyList(), any())).thenReturn("完整事实摘要");
        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());
        assertEquals(12, prepared.history().size());
        ArgumentCaptor<List<ModelMessage>> inputs = ArgumentCaptor.forClass(List.class);
        verify(model, times(3)).generate(any(), inputs.capture(), any());
        String first = inputs.getAllValues().get(0).get(0).getContent();
        String second = inputs.getAllValues().get(1).get(0).getContent();
        assertEquals("USER: " + text.repeat(3), first + second);
        assertFalse(Character.isHighSurrogate(first.charAt(first.length() - 1)));
        assertFalse(Character.isLowSurrogate(second.charAt(0)));
        assertEquals(text.repeat(3), original.get(0).getContent());
    }

    @Test void oneOrTwoLongMessagesCanBeSummarizedEvenBelowCountThreshold() {
        for (int count : List.of(1, 2)) {
            reset(model);
            var original = history(count);
            original.get(0).setContent("长".repeat(3000));
            when(sessions.listMessages(7L)).thenReturn(original);
            when(model.generate(any(), anyList(), any())).thenReturn("长消息的事实摘要");
            var prepared = service.prepare(1, 7, count + 1, 4200, llm, CancellationSignal.none());
            assertEquals(count - 1, prepared.history().size());
            assertEquals("长消息的事实摘要", prepared.summary());
            verify(model, times(3)).generate(any(), anyList(), any());
        }
    }

    @Test void oversizeMessageBeyondCallCapKeepsRawHistoryAndDoesNotPersistPartialSummary() {
        var original = history(20);
        original.get(0).setContent("长".repeat(10000));
        when(sessions.listMessages(7L)).thenReturn(original);
        var prepared = service.prepare(1, 7, 21, 4200, llm, CancellationSignal.none());
        assertEquals(20, prepared.history().size());
        assertEquals(original.get(0).getContent(), prepared.history().get(0).getContent());
        verifyNoInteractions(model);
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void summaryModelCallsConsumeExecutionBudgetAndRethrowWhenModelLimitExceeded() {
        when(sessions.listMessages(7L)).thenReturn(history(24));
        var original = history(24);
        original.get(0).setContent("长".repeat(2600));
        when(sessions.listMessages(7L)).thenReturn(original);
        when(model.generate(any(), anyList(), any())).thenReturn("分段摘要");

        var control = new cn.ray.domain.agent.service.execution.ExecutionControl(
                new cn.ray.domain.agent.service.execution.ExecutionLimits(1, 2, java.time.Duration.ofSeconds(10)));
        control.activate();
        var cancellation = new cn.ray.domain.agent.service.execution.ExecutionCancellation();
        cancellation.attachControl(control);

        var exceeded = assertThrows(cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded.class,
                () -> service.prepare(1, 7, 25, 4200, llm, cancellation));
        assertEquals(cn.ray.domain.agent.service.execution.ExecutionControl.Reason.MODEL_CALL_LIMIT, exceeded.reason());
        assertEquals(1, control.snapshot().modelCalls());
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void failureInLaterSegmentDoesNotCoverAnyPartOfTheMessage() {
        var original = history(20);
        original.get(0).setContent("长".repeat(2000));
        when(sessions.listMessages(7L)).thenReturn(original);
        when(model.generate(any(), anyList(), any())).thenReturn("局部摘要")
                .thenThrow(new java.util.concurrent.CompletionException(new java.util.concurrent.TimeoutException()));
        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());
        assertEquals("", prepared.summary());
        assertEquals(20, prepared.history().size());
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void emptyOversizeOrCancelledSummaryNeverAdvancesCoverage() {
        when(sessions.listMessages(7L)).thenReturn(history(20));
        for (String invalid : new String[] {null, "", "字".repeat(1000)}) {
            when(model.generate(any(), anyList(), any())).thenReturn(invalid);
            assertEquals(20, service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none()).history().size());
        }
        var cancellation = new cn.ray.domain.agent.service.execution.ExecutionCancellation();
        when(model.generate(any(), anyList(), any())).thenAnswer(call -> { cancellation.cancel(); return "迟到摘要"; });
        assertEquals(20, service.prepare(1, 7, 21, 12000, llm, cancellation).history().size());
        verify(repository, never()).advance(anyLong(), anyLong(), any());
    }

    @Test void rejectedAdvanceReloadsWinningSummaryAndRecalculatesHistory() {
        when(sessions.listMessages(7L)).thenReturn(history(20));
        when(repository.find(1, 7)).thenReturn(Optional.empty(), Optional.of(new ContextSummaryRepository.Summary(12, "获胜摘要")));
        when(repository.advance(anyLong(), anyLong(), any())).thenReturn(false);
        when(model.generate(any(), anyList(), any())).thenReturn("未落库摘要");
        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());
        assertEquals("获胜摘要", prepared.summary());
        assertEquals("13", prepared.history().get(0).getId());
        assertEquals(8, prepared.history().size());
    }

    @Test void concurrentSummaryCoveringFutureMessagesCannotLeakIntoCurrentRequest() {
        when(sessions.listMessages(7L)).thenReturn(history(30));
        when(repository.find(1, 7)).thenReturn(Optional.of(new ContextSummaryRepository.Summary(8, "原有摘要")),
                Optional.of(new ContextSummaryRepository.Summary(35, "未来请求的摘要")));
        when(repository.advance(anyLong(), anyLong(), any())).thenReturn(false);
        when(model.generate(any(), anyList(), any())).thenReturn("未落库摘要");
        var prepared = service.prepare(1, 7, 31, 12000, llm, CancellationSignal.none());
        assertEquals("原有摘要", prepared.summary());
        assertEquals("9", prepared.history().get(0).getId());
    }

    @Test void summaryCannotAdvanceToCancelledOrForeignMessageBoundary() {
        var original = history(20);
        original.get(9).setStatus("CANCELLED");
        when(sessions.listMessages(7L)).thenReturn(original);
        when(repository.find(1, 7)).thenReturn(Optional.empty(), Optional.of(new ContextSummaryRepository.Summary(10, "无效覆盖")));
        when(repository.advance(anyLong(), anyLong(), any())).thenReturn(false);
        when(model.generate(any(), anyList(), any())).thenReturn("候选摘要");
        var prepared = service.prepare(1, 7, 21, 12000, llm, CancellationSignal.none());
        assertEquals("", prepared.summary());
        assertEquals(19, prepared.history().size());
    }

    @Test void twoConcurrentRequestsUseWinningPersistedSummaryWhenOlderGenerationFinishesLast() throws Exception {
        var state = new java.util.concurrent.atomic.AtomicReference<ContextSummaryRepository.Summary>();
        var olderEntered = new java.util.concurrent.CountDownLatch(1);
        var winnerStored = new java.util.concurrent.CountDownLatch(1);
        ContextSummaryRepository monotonic = new ContextSummaryRepository() {
            public Optional<Summary> find(long userId, long sessionId) { return Optional.ofNullable(state.get()); }
            public boolean advance(long userId, long sessionId, Summary value) {
                for (;;) {
                    Summary previous = state.get();
                    if (previous != null && previous.coveredMessageId() >= value.coveredMessageId()) return false;
                    if (state.compareAndSet(previous, value)) { winnerStored.countDown(); return true; }
                }
            }
        };
        when(sessions.listMessages(7L)).thenReturn(history(24));
        when(model.generate(any(), anyList(), any())).thenAnswer(call -> {
            List<ModelMessage> input = call.getArgument(1);
            if (input.get(0).getContent().split("\n").length == 8) {
                olderEntered.countDown();
                assertTrue(winnerStored.await(5, java.util.concurrent.TimeUnit.SECONDS));
                return "迟到摘要";
            }
            return "获胜摘要";
        });
        var concurrent = new ConversationContextService(sessions, monotonic, model);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var older = executor.submit(() -> concurrent.prepare(1, 7, 21, 12000, llm, CancellationSignal.none()));
            assertTrue(olderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var newer = executor.submit(() -> concurrent.prepare(1, 7, 25, 12000, llm, CancellationSignal.none()));
            assertEquals("获胜摘要", newer.get(5, java.util.concurrent.TimeUnit.SECONDS).summary());
            var result = older.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(12, state.get().coveredMessageId());
            assertEquals("获胜摘要", result.summary());
            assertEquals("13", result.history().get(0).getId());
            assertTrue(result.history().stream().allMatch(item -> Long.parseLong(item.getId()) < 21));
        } finally { winnerStored.countDown(); executor.shutdownNow(); }
    }

    private static List<MessageEntity> history(int count) {
        List<MessageEntity> result = new ArrayList<>();
        for (long i = 1; i <= count; i++) result.add(MessageEntity.builder().id(i).userId(1L)
                .role(i % 2 == 1 ? "USER" : "ASSISTANT").status("DONE").content("消息" + i).build());
        return result;
    }
}
