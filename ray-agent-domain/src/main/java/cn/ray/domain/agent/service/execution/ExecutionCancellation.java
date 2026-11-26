package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.model.message.ModelChunk;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/** 单请求取消源。登记、取消与撤销使用同一把锁，每个清理动作最多执行一次。 */
public class ExecutionCancellation implements CancellationSignal {
    private boolean cancelled;
    private final Map<Object, Runnable> actions = new LinkedHashMap<>();
    private Flow.Subscription subscription;
    private volatile ExecutionControl control;
    private volatile Consumer<ModelChunk.TokenUsage> usageListener;

    public void attachControl(ExecutionControl control) { this.control = control; }
    public void attachUsageListener(Consumer<ModelChunk.TokenUsage> usageListener) { this.usageListener = usageListener; }
    @Override public ExecutionControl executionControl() { return control; }
    @Override public Consumer<ModelChunk.TokenUsage> usageListener() { return usageListener; }

    @Override public synchronized boolean isCancelled() { return cancelled; }

    public void cancel() {
        ArrayList<Runnable> pending;
        Flow.Subscription active;
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
            pending = new ArrayList<>(actions.values());
            actions.clear();
            active = subscription;
            subscription = null;
        }
        if (active != null) safely(active::cancel);
        pending.forEach(ExecutionCancellation::safely);
    }

    @Override public void onCancel(Runnable action) { register(action); }

    /** 返回撤销登记的动作；正常完成后可释放取消回调持有的运行对象。 */
    public Runnable register(Runnable action) {
        Objects.requireNonNull(action);
        Object key = new Object();
        synchronized (this) {
            if (!cancelled) {
                actions.put(key, action);
                return () -> { synchronized (this) { actions.remove(key); } };
            }
        }
        safely(action);
        return () -> {};
    }

    public void bind(Flow.Subscription active) {
        synchronized (this) {
            if (!cancelled) { subscription = active; return; }
        }
        safely(active::cancel);
    }
    public synchronized void unbind(Flow.Subscription active) {
        if (subscription == active) subscription = null;
    }
    private static void safely(Runnable action) {
        try { action.run(); } catch (RuntimeException ignored) { /* 继续清理其他资源 */ }
    }
}
