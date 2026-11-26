package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.service.armory.ArmoryNode;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;

import java.util.List;
import java.util.Objects;

/** 仅绑定已配置的检索回答组件与本次范围，不调用检索、Embedding 或模型。 */
public final class RagNode implements ArmoryNode {
    private final KnowledgeAnswerService answers;
    public RagNode(KnowledgeAnswerService answers) { this.answers = answers; }
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        if (request.getType() != AgentExecutionType.RAG) return;
        context.setRagAnswers(Objects.requireNonNull(answers, "未配置知识库回答能力"));
        context.setScopeTags(request.getScopeTags() == null ? null : List.copyOf(request.getScopeTags()));
    }
}
