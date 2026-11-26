package cn.ray.domain.agent.service.execution.dispatcher;

import cn.ray.domain.agent.model.entity.ExecutionContext;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.service.execution.node.ReactExecutionNode;
import cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode;

/** 分发一次外层执行，不调度 ReAct 内部的每个模型/工具步骤。 */
public final class ExecutionDispatcher {
    private final ReactExecutionNode react;
    private final KnowledgeExecutionNode knowledge;
    public ExecutionDispatcher(ReactExecutionNode react, KnowledgeExecutionNode knowledge) {
        this.react = react;
        this.knowledge = knowledge;
    }
    public void dispatch(ExecutionContext context) {
        if (context.request().prepared() instanceof PreparedAgent.Chat) react.execute(context);
        else knowledge.execute(context);
    }
}
