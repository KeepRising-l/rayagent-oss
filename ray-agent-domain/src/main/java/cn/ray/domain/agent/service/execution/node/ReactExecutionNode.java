package cn.ray.domain.agent.service.execution.node;

import cn.ray.domain.agent.model.entity.ExecutionContext;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.event.ExecutionEvent;

/** 仅适配现有 ReAct 的 send 与回调；模型/工具循环仍完全由原内核负责。 */
public final class ReactExecutionNode {
    public void execute(ExecutionContext context) {
        var agent = ((PreparedAgent.Chat) context.request().prepared()).agent();
        agent.setExecutionControl(context.control());
        agent.setStreamDeltaSink(text -> {
            if (context.request().streamContent()) context.emit(new ExecutionEvent.Content(text));
        });
        agent.setStreamPhaseSink(phase -> context.emit(new ExecutionEvent.Phase(phase)));
        agent.setStreamToolCallSink(call -> context.emit(new ExecutionEvent.ToolCall(call.getName())));
        var answerFuture = context.request().imageUrls().isEmpty() ? agent.send(context.request().question())
                : agent.send(context.request().question(), context.request().imageUrls());
        answerFuture.whenComplete((answer, error) -> {
            if (error != null) context.fail(null, error);
            else if (context.control().stopReason() != null) {
                var failure = new cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded(context.control().stopReason());
                context.fail(failure.getMessage(), failure);
            }
            else if (context.request().streamContent() && answer != null && answer.startsWith("错误: ")) {
                context.fail(answer.substring("错误: ".length()), null);
            } else context.complete(answer);
        });
    }
}
