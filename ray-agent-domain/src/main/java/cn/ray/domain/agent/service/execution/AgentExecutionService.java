package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.model.entity.ExecutionContext;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ExecutionResult;
import cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher;
import cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 统一运行入口：绑定生命周期 → 分发 → 返回唯一终态，应用层随后保存消息。 */
public final class AgentExecutionService {
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private final ExecutionDispatcher dispatcher;
    private final ExecutionLifecycleNode lifecycle;
    private final ExecutionLimits limits;
    public AgentExecutionService(ExecutionDispatcher dispatcher, ExecutionLifecycleNode lifecycle) {
        this(dispatcher, lifecycle, ExecutionLimits.defaults());
    }
    public AgentExecutionService(ExecutionDispatcher dispatcher, ExecutionLifecycleNode lifecycle, ExecutionLimits limits) {
        this.dispatcher = dispatcher;
        this.lifecycle = lifecycle;
        this.limits = Objects.requireNonNull(limits);
    }
    public ExecutionControl newControl() { return new ExecutionControl(limits); }
    /** 为准备期（摘要、查询改写等前置调用）挂载与主执行共享同一截止时间的超时守卫。 */
    public java.util.concurrent.ScheduledFuture<?> armDeadline(ExecutionControl control, Runnable onTimeout) {
        Objects.requireNonNull(control);
        Objects.requireNonNull(onTimeout);
        control.activate();
        return DEADLINES.schedule(onTimeout, control.remainingTimeoutMillis(), TimeUnit.MILLISECONDS);
    }
    public CompletableFuture<ExecutionResult> execute(ExecutionRequest request, ExecutionCancellation cancellation,
                                                       Consumer<ExecutionEvent> output) {
        return execute(request, cancellation, output, result -> {});
    }
    /** 分发前登记应用收尾，确保同步检索尚未返回时也能处理超时终态。 */
    public CompletableFuture<ExecutionResult> execute(ExecutionRequest request, ExecutionCancellation cancellation,
                                                       Consumer<ExecutionEvent> output, Consumer<ExecutionResult> completion) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(cancellation);
        Objects.requireNonNull(output);
        Objects.requireNonNull(completion);
        var control = request.control() == null ? newControl() : request.control();
        // 先独占控制器，再登记清理动作，重复提交不能关闭先前请求的 Agent 或修改其记录。
        control.start();
        var context = new ExecutionContext(request, cancellation, output, control);
        context.result().thenAccept(completion);
        lifecycle.start(context);
        if (context.finished()) return context.result();
        long remainingMs = context.control().remainingTimeoutMillis();
        if (remainingMs <= 0) {
            context.timeout();
            return context.result();
        }
        var deadline = DEADLINES.schedule(() -> {
            // timeout 内先冻结失败终态，再取消订阅，避免被取消回调改写为普通用户取消。
            context.timeout();
        }, remainingMs, TimeUnit.MILLISECONDS);
        context.result().whenComplete((result, error) -> deadline.cancel(false));
        try { if (!context.finished()) dispatcher.dispatch(context); }
        catch (Exception failure) { context.fail(null, failure); }
        return context.result();
    }

    private static ScheduledThreadPoolExecutor deadlines() {
        var executor = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "agent-deadline");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
