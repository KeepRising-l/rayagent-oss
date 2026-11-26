package cn.ray.application.agent.lifecycle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** 单请求的相对耗时；不记录问题、答案、API Key 或推理原文。 */
public final class ChatLatency {
    private final LongSupplier clock;
    private final long start;
    private final AtomicLong generationStart = new AtomicLong(-1);
    private final AtomicLong firstModelEvent = new AtomicLong(-1);
    private final AtomicLong firstContent = new AtomicLong(-1);
    long routingMs = -1;
    long preparationMs = -1;
    public void routingMs(long value) { routingMs = value; }
    public void preparationMs(long value) { preparationMs = value; }

    public ChatLatency() { this(System::nanoTime); }
    public ChatLatency(LongSupplier clock) { this.clock = clock; this.start = clock.getAsLong(); }

    public long elapsedMs() { return (clock.getAsLong() - start) / 1_000_000; }
    public void generationStarted() { generationStart.compareAndSet(-1, elapsedMs()); }
    public void modelEvent() { firstModelEvent.compareAndSet(-1, elapsedMs()); }
    public void content() { modelEvent(); firstContent.compareAndSet(-1, elapsedMs()); }

    public Map<String, Long> snapshot() {
        Map<String, Long> values = new LinkedHashMap<>();
        values.put("routingMs", routingMs);
        values.put("preparationMs", preparationMs);
        values.put("firstModelEventMs", firstModelEvent.get());
        values.put("firstContentMs", firstContent.get());
        values.put("generationFirstContentMs", firstContent.get() < 0 || generationStart.get() < 0
                ? -1 : firstContent.get() - generationStart.get());
        values.put("totalMs", elapsedMs());
        return values;
    }
}
