package cn.ray.domain.agent.service.armory.factory;

import cn.ray.domain.agent.service.armory.ArmoryNode;
import cn.ray.domain.agent.service.armory.node.*;
import cn.ray.domain.agent.service.plugin.AgentPlugin;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;

import java.util.List;
import java.util.Map;

/** 节点无请求状态，可复用；知识库组件可缺省，此时只支持普通 Agent 装配。 */
public final class DefaultArmoryFactory {
    private final List<ArmoryNode> nodes;
    public DefaultArmoryFactory(KnowledgeAnswerService answers, Map<String, AgentPlugin> plugins) {
        nodes = List.of(new RootNode(), new ModelNode(), new ToolNode(), new RagNode(answers),
                new PromptNode(), new AgentNode(answers), new RunnerNode(plugins));
    }
    public List<ArmoryNode> nodes() { return nodes; }
}
