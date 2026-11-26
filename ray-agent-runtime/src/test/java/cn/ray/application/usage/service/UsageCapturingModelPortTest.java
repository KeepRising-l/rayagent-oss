package cn.ray.application.usage.service;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UsageCapturingModelPortTest {
    @Test void missingUsageDiffersFromReportedZeroAndResetClearsTheObservation() {
        var delegate = mock(ModelPort.class);
        var meter = new UsageCapturingModelPort(delegate);
        when(delegate.stream(any(), anyList())).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            public void request(long count) {
                subscriber.onNext(ModelChunk.builder().usage(ModelChunk.TokenUsage.builder().build()).done(true).build());
                subscriber.onComplete();
            }
            public void cancel() {}
        }));
        assertNull(meter.totalUsage());
        meter.stream(ModelConfig.builder().build(), List.of()).subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(1); }
            public void onNext(ModelChunk chunk) {}
            public void onComplete() {}
            public void onError(Throwable failure) { fail(failure); }
        });
        assertNotNull(meter.totalUsage());
        assertEquals(0, meter.totalUsage().getTotalTokens());
        meter.reset();
        assertNull(meter.totalUsage());
    }
}
