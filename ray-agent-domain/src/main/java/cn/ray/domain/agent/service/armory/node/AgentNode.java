package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.service.armory.ArmoryNode;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class AgentNode implements ArmoryNode {
    private final KnowledgeAnswerService answers;
    public AgentNode(KnowledgeAnswerService answers) { this.answers = answers; }
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        if (request.getType() == AgentExecutionType.REACT) {
            ReactLoopAgent agent = new ReactLoopAgent(UUID.randomUUID().toString(), context.getOptions(),
                    request.getUserId(), request.getModelPort(), context.getTools());
            context.setAgent(agent);
            agent.restoreHistory(request.getHistory());
        } else {
            boolean rag = request.getType() == AgentExecutionType.RAG;
            context.setKnowledge(new PreparedAgent.Knowledge(request.getType(), rag ? context.getRagAnswers()
                    : Objects.requireNonNull(answers, "未配置单文档回答能力"), request.getUserId(),
                    rag ? context.getScopeTags() : null, context.getModelSettings(),
                    rag ? null : request.getDocumentPrompt(), rag ? List.of() : request.getDocumentHistory(), List.of()));
        }
    }
}
