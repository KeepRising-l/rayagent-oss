package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.message.ModelChunk;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** 单请求控制器。计数与记录同锁，事件有界，记录中只包含阶段、标识、计数和耗时。 */
@Slf4j
public final class ExecutionControl {
    private static final int MAX_EVENTS = 128;
    public enum Reason { MODEL_CALL_LIMIT, TOOL_CALL_LIMIT, TIME_LIMIT }
    public enum Outcome { COMPLETED, RETURNED, FAILED, CANCELLED }
    public record Event(long sequence, long elapsedMs, String stage, String state, String detail,
                        Long durationMs, int modelCalls, int toolCalls, Integer reportedTokens) {}
    public record Snapshot(String requestId, String status, Reason stopReason, String terminalReason, int modelCalls, int toolCalls,
                           int usageCalls, long reportedTotalTokens, boolean truncated, List<Event> events,
                           int maxModelCalls, int maxToolCalls, Integer retrievedChunks, Long retrievalDurationMs) {
        public Snapshot(String requestId, String status, Reason stopReason, String terminalReason, int modelCalls, int toolCalls,
                        int usageCalls, long reportedTotalTokens, boolean truncated, List<Event> events) {
            this(requestId, status, stopReason, terminalReason, modelCalls, toolCalls, usageCalls, reportedTotalTokens,
                    truncated, events, 0, 0, null, null);
        }
    }

    public static final class LimitExceeded extends RuntimeException {
        private final Reason reason;
        public LimitExceeded(Reason reason) {
            super(switch (reason) {
                case MODEL_CALL_LIMIT -> "本次执行已达到模型调用次数上限";
                case TOOL_CALL_LIMIT -> "本次执行已达到工具调用次数上限";
                case TIME_LIMIT -> "本次执行已超过总耗时预算，请缩小问题范围后重试";
            });
            this.reason = reason;
        }
        public Reason reason() { return reason; }
    }

    private final String requestId = UUID.randomUUID().toString();
    private final ExecutionLimits limits;
    private final LongSupplier clock;
    private final long created;
    private final List<Event> events = new ArrayList<>();
    private long runtimeStarted;
    private boolean active;
    private boolean dispatched;
    private boolean finished;
    private long sequence;
    private int modelCalls;
    private int toolCalls;
    private int usageCalls;
    private long reportedTotalTokens;
    private Integer retrievedChunks;
    private Long retrievalDurationMs;
    private boolean truncated;
    private String status = "PREPARING";
    private Reason stopReason;
    private String failureCategory;
    private String terminalReason;

    public ExecutionControl(ExecutionLimits limits) { this(limits, System::nanoTime); }
    ExecutionControl(ExecutionLimits limits, LongSupplier clock) {
        this.limits = java.util.Objects.requireNonNull(limits);
        this.clock = java.util.Objects.requireNonNull(clock);
        created = clock.getAsLong();
    }
    public String requestId() { return requestId; }
    public ExecutionLimits limits() { return limits; }

    public synchronized void accepted(long sessionId, long messageId) {
        event("request", "accepted", "session_" + sessionId + "_message_" + messageId, null, null);
    }
    public synchronized void route(String value) {
        if (!Set.of("DIRECT", "AUTO", "AGENT", "KNOWLEDGE", "CLARIFY").contains(value)) {
            throw new IllegalArgumentException("不支持的路由记录");
        }
        event("route", "selected", value, null, null);
    }
    public synchronized void queryContext(Long anchorId, boolean expanded) {
        event("query_context", expanded ? "expanded" : "original", anchorId == null ? "none" : "message_" + anchorId, null, null);
    }
    public synchronized void retrieved(int count, long durationMs) {
        this.retrievedChunks = count;
        this.retrievalDurationMs = durationMs;
        event("retrieval", "returned", "chunks_" + count, durationMs, null);
    }
    /** 激活准备期预算与总耗时起点（摘要、查询改写等前置调用共用同一计时起点，重复调用幂等）。 */
    public synchronized void activate() {
        if (finished) throw new IllegalStateException("同一执行控制器不能重复启动");
        if (!active) {
            active = true;
            runtimeStarted = clock.getAsLong();
            event("runtime", "preparing", "none", null, null);
        }
    }
    public synchronized void start() {
        if (dispatched || finished) throw new IllegalStateException("同一执行控制器不能重复启动");
        dispatched = true;
        if (!active) {
            active = true;
            runtimeStarted = clock.getAsLong();
        }
        status = "RUNNING";
        event("runtime", "started", "none", null, null);
    }
    public synchronized long remainingTimeoutMillis() {
        if (!active) return limits.timeout().toMillis();
        long remainingNanos = limits.timeout().toNanos() - (clock.getAsLong() - runtimeStarted);
        return remainingNanos <= 0 ? 0L : Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }
    public synchronized Reason stopReason() { return stopReason; }
    public synchronized void failure(String category) {
        if (finished || stopReason != null || failureCategory != null) return;
        failureCategory = Set.of("TIMEOUT", "STREAM_ERROR", "CONTEXT_LIMIT", "STEP_ERROR").contains(category)
                ? category : "EXECUTION_ERROR";
        event("failure", "recorded", failureCategory, null, null);
    }
    public synchronized Call beginModel() {
        check();
        if (modelCalls >= limits.maxModelCalls()) throw exceeded(Reason.MODEL_CALL_LIMIT);
        modelCalls++;
        event("model", "started", "call_" + modelCalls, null, null);
        return new Call("model", "call_" + modelCalls);
    }
    public synchronized Call beginTool(String name) {
        check();
        if (toolCalls >= limits.maxToolCalls()) throw exceeded(Reason.TOOL_CALL_LIMIT);
        toolCalls++;
        String safeName = name != null && name.matches("[A-Za-z0-9_.:-]{1,80}") ? name : "invalid";
        event("tool", "started", safeName, null, null);
        return new Call("tool", safeName);
    }
    private void check() {
        if (finished) throw new java.util.concurrent.CancellationException("执行已结束");
        if (!active) throw new IllegalStateException("执行控制器尚未启动");
        if (stopReason != null) throw new LimitExceeded(stopReason);
        if (clock.getAsLong() - runtimeStarted >= limits.timeout().toNanos()) throw exceeded(Reason.TIME_LIMIT);
    }
    private LimitExceeded exceeded(Reason reason) {
        noteLimit(reason);
        return new LimitExceeded(reason);
    }
    public synchronized void noteLimit(Reason reason) {
        if (finished || stopReason != null) return;
        stopReason = reason;
        event("budget", "exceeded", reason.name(), null, null);
    }
    public synchronized void finish(ExecutionStatus terminal) {
        if (finished) return;
        status = terminal.name();
        terminalReason = status;
        if (terminal == ExecutionStatus.FAILED) {
            terminalReason = stopReason != null ? stopReason.name()
                    : failureCategory != null ? failureCategory : status;
        }
        event("runtime", "finished", status, null, null);
        finished = true;
        log.info("[ExecutionSummary] requestId={} status={} reason={} modelCalls={} toolCalls={} usageCalls={} reportedTokens={} truncated={}",
                requestId, status, terminalReason, modelCalls, toolCalls, usageCalls, reportedTotalTokens, truncated);
    }
    public synchronized Snapshot snapshot() {
        return new Snapshot(requestId, status, stopReason, terminalReason, modelCalls, toolCalls, usageCalls,
                reportedTotalTokens, truncated, List.copyOf(events),
                limits.maxModelCalls(), limits.maxToolCalls(), retrievedChunks, retrievalDurationMs);
    }
    private void event(String stage, String state, String detail, Long duration, Integer tokens) {
        if (finished) return;
        var value = new Event(++sequence, elapsed(created), stage, state, detail, duration, modelCalls, toolCalls, tokens);
        if (events.size() < MAX_EVENTS) events.add(value);
        else truncated = true;
        log.info("[ExecutionTrace] requestId={} seq={} stage={} state={} detail={} elapsedMs={} durationMs={} modelCalls={} toolCalls={} reportedTokens={}",
                requestId, value.sequence(), stage, state, detail, value.elapsedMs(), duration, modelCalls, toolCalls, tokens);
    }
    private long elapsed(long start) { return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - start); }

    /** 单次调用只终结一次，取消后的迟到完成不能重复累计用量。 */
    public final class Call {
        private final String stage;
        private final String detail;
        private final long start = clock.getAsLong();
        private final AtomicBoolean ended = new AtomicBoolean();
        private Call(String stage, String detail) { this.stage = stage; this.detail = detail; }
        public void end(Outcome outcome, ModelChunk.TokenUsage usage) {
            if (!ended.compareAndSet(false, true)) return;
            synchronized (ExecutionControl.this) {
                if (finished) return;
                if (usage != null) { usageCalls++; reportedTotalTokens += usage.getTotalTokens(); }
                event(stage, outcome.name(), detail, elapsed(start), usage == null ? null : usage.getTotalTokens());
            }
        }
    }
}
