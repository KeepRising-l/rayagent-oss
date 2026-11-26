package cn.ray.domain.agent.model.entity;

import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import lombok.Getter;
import lombok.Setter;

import java.util.Collection;

/** 仅在一次装配调用内传递中间产物，不注册为单例。 */
@Getter
@Setter
public final class ArmoryContext {
    private ModelConfig modelSettings;
    private AgentOptions options;
    private InMemoryToolRegistry tools;
    private KnowledgeAnswerService ragAnswers;
    private Collection<String> scopeTags;
    private ReactLoopAgent agent;
    private PreparedAgent.Knowledge knowledge;
    private PreparedAgent result;
}
