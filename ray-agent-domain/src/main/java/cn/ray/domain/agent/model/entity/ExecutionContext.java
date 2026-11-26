package cn.ray.domain.agent.model.entity;

import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ExecutionResult;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import cn.ray.domain.agent.service.execution.ExecutionLimits;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** 单次执行状态。事件与终结互斥，取消/失败之后的迟到事件不能改写结果。 */
public final class ExecutionContext {
    private final ExecutionRequest request;
    private final ExecutionCancellation cancellation;
    private final Consumer<ExecutionEvent> output;
    private final ExecutionControl control;
    private final CompletableFuture<ExecutionResult> result = new CompletableFuture<>();
    private final StringBuilder partial = new StringBuilder();
    private List<CitationAssembler.Citation> citations = List.of();
    private ModelChunk.TokenUsage usage;
    private boolean finished;
    private Runnable cleanup = () -> {};

    public ExecutionContext(ExecutionRequest request, ExecutionCancellation cancellation, Consumer<ExecutionEvent> output) {
        this(request, cancellation, output, new ExecutionControl(ExecutionLimits.defaults()));
    }
    public ExecutionContext(ExecutionRequest request, ExecutionCancellation cancellation, Consumer<ExecutionEvent> output,
                            ExecutionControl control) {
        this.request = request;
        this.cancellation = cancellation;
        this.output = output;
        this.control = control;
    }
    public ExecutionControl control() { return control; }
    public ExecutionRequest request() { return request; }
    public ExecutionCancellation cancellation() { return cancellation; }
    public CompletableFuture<ExecutionResult> result() { return result; }
    public synchronized boolean finished() { return finished; }
    public synchronized void cleanup(Runnable action) { cleanup = action; }

    public synchronized void emit(ExecutionEvent event) {
        if (finished || cancellation.isCancelled()) return;
        if (event instanceof ExecutionEvent.Content content) partial.append(content.text());
        if (event instanceof ExecutionEvent.Citations refs) citations = refs.values();
        output.accept(event);
    }
    public synchronized void usage(ModelChunk.TokenUsage value) { if (!finished) usage = value; }
    public void complete(String text) { finish(ExecutionStatus.COMPLETED, text, null, null); }
    public void fail(String message, Throwable cause) { finish(ExecutionStatus.FAILED, null, message, cause); }
    public void cancel() { finish(ExecutionStatus.CANCELLED, null, null, null); }
    public boolean timeout() {
        var failure = new ExecutionControl.LimitExceeded(ExecutionControl.Reason.TIME_LIMIT);
        return finish(ExecutionStatus.FAILED, null, failure.getMessage(), failure, true);
    }
    private boolean finish(ExecutionStatus status, String text, String error, Throwable cause) {
        return finish(status, text, error, cause, false);
    }
    private boolean finish(ExecutionStatus status, String text, String error, Throwable cause, boolean asyncCompletion) {
        ExecutionResult snapshot;
        Runnable release;
        synchronized (this) {
            if (finished) return false;
            finished = true;
            if (cancellation.isCancelled()) status = ExecutionStatus.CANCELLED;
            if (status == ExecutionStatus.FAILED && cause instanceof ExecutionControl.LimitExceeded failure) {
                control.noteLimit(failure.reason());
            }
            if (status == ExecutionStatus.FAILED) control.failure("EXECUTION_ERROR");
            snapshot = new ExecutionResult(status,
                    status == ExecutionStatus.COMPLETED && text != null ? text : partial.toString(),
                    citations, usage, error, cause);
            release = cleanup;
        }
        try {
            release.run();
            // 终态已冻结，取消回调只能清理资源，同时让模型调用记录在汇总前结算已知用量。
            if (asyncCompletion) cancellation.cancel();
        }
        finally {
            control.finish(snapshot.status());
            // 超时调度线程只冻结与取消执行，后续消息保存等回调交给完成线程，避免阻塞其他请求的计时器。
            if (asyncCompletion) result.completeAsync(() -> snapshot);
            else result.complete(snapshot);
        }
        return true;
    }
}
