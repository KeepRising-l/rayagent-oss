package cn.ray.runtime.trigger.http.chat.sse;

import cn.ray.application.agent.model.ChatEvent;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SseChatOutputTest {
    @Test void failedSendCancelsTheRunAndCompletesTransportOnlyOnce() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IOException("client disconnected")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        var cancellation = new ExecutionCancellation();
        var cleanup = new AtomicInteger();
        cancellation.onCancel(cleanup::incrementAndGet);
        var output = new SseChatOutput(emitter, cancellation);
        output.onEvent(new ChatEvent.Content("片段"));
        output.onEvent(new ChatEvent.Done());
        output.complete();
        cancellation.cancel();
        assertTrue(cancellation.isCancelled());
        assertEquals(1, cleanup.get());
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
    }

    @Test void normalCompletionIsIdempotentAndStopsFurtherSends() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        var output = new SseChatOutput(emitter, new ExecutionCancellation());
        output.onEvent(new ChatEvent.Done());
        output.complete();
        output.complete();
        output.onEvent(new ChatEvent.Content("迟到"));
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
    }

    @Test void normalCloseRacingWithSendFailureStillCompletesTransportOnlyOnce() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(2, TimeUnit.SECONDS));
            throw new IOException("late send failure");
        }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        var token = new ExecutionCancellation();
        var output = new SseChatOutput(emitter, token);
        var sending = CompletableFuture.runAsync(() -> output.onEvent(new ChatEvent.Content("片段")));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        output.complete();
        release.countDown();
        sending.get(2, TimeUnit.SECONDS);
        assertTrue(token.isCancelled());
        verify(emitter).complete();
    }
}
