package cn.ray.application.agent.lifecycle;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class ChatLatencyTest {
    @Test void distinguishesPreparationFirstModelEventAndFirstAnswerWithoutOverwritingFirstTimes() {
        AtomicLong nanos = new AtomicLong();
        ChatLatency timing = new ChatLatency(nanos::get);
        assertEquals(-1L, timing.snapshot().get("firstContentMs"));
        nanos.set(10_000_000); timing.generationStarted();
        nanos.set(100_000_000); timing.modelEvent();
        nanos.set(500_000_000); timing.content();
        nanos.set(900_000_000); timing.modelEvent(); timing.content();
        assertEquals(100L, timing.snapshot().get("firstModelEventMs"));
        assertEquals(500L, timing.snapshot().get("firstContentMs"));
        assertEquals(490L, timing.snapshot().get("generationFirstContentMs"));
        assertEquals(900L, timing.snapshot().get("totalMs"));
    }
}
