package cn.ray.domain.agent.service.execution.node;

import cn.ray.domain.agent.model.entity.ExecutionContext;
import cn.ray.domain.agent.model.entity.PreparedAgent;

/** 登记取消并在唯一终态释放运行资源。正常完成同样关闭本次 Agent。 */
public final class ExecutionLifecycleNode {
    public void start(ExecutionContext context) {
        if (context.request().prepared() instanceof PreparedAgent.Chat chat) {
            context.cleanup(chat.agent()::close);
        }
        Runnable unregister = context.cancellation().register(context::cancel);
        context.result().whenComplete((result, error) -> {
            if (context.result().isCancelled()) context.cancellation().cancel();
            unregister.run();
        });
    }
}
