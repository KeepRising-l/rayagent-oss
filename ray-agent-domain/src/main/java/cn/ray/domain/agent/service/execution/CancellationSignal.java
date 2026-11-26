package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.model.message.ModelChunk;
import java.util.function.Consumer;

/** 跨层取消信号：调用方可注册底层 HTTP 取消动作，并可选携带本次请求的执行预算控制器。 */
public interface CancellationSignal {

    boolean isCancelled();

    void onCancel(Runnable action);

    default ExecutionControl executionControl() {
        return null;
    }

    default Consumer<ModelChunk.TokenUsage> usageListener() {
        return null;
    }

    static CancellationSignal none() {
        return new CancellationSignal() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void onCancel(Runnable action) {
            }
        };
    }
}
