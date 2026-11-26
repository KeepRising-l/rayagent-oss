package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.service.armory.ArmoryNode;
import cn.ray.domain.agent.service.plugin.AgentPlugin;

import java.util.ArrayList;
import java.util.Map;

/** 绑定运行对象与已注册插件，不执行回答或插件运行回调。 */
public final class RunnerNode implements ArmoryNode {
    private final Map<String, AgentPlugin> plugins;
    public RunnerNode(Map<String, AgentPlugin> plugins) { this.plugins = Map.copyOf(plugins); }
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        var selected = new ArrayList<AgentPlugin>();
        for (String name : request.getPluginNames()) {
            AgentPlugin plugin = plugins.get(name);
            if (plugin == null) throw new IllegalArgumentException("未注册的插件：" + name);
            selected.add(plugin);
        }
        if (request.getType() == AgentExecutionType.REACT) {
            request.getCancellation().onCancel(context.getAgent()::cancel);
            context.setResult(new PreparedAgent.Chat(context.getAgent(), selected));
        } else {
            PreparedAgent.Knowledge plan = context.getKnowledge();
            context.setResult(new PreparedAgent.Knowledge(plan.type(), plan.answers(), plan.userId(),
                    plan.scopeTags(), plan.settings(), plan.documentPrompt(), plan.history(), selected));
        }
    }
}
