package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.ArmoryNode;

public final class ModelNode implements ArmoryNode {
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        ModelConfig input = request.getModelSettings();
        context.setModelSettings(ModelConfig.builder().model(input.getModel()).baseUrl(input.getBaseUrl())
                .apiKey(input.getApiKey()).temperature(input.getTemperature()).maxTokens(input.getMaxTokens())
                .fastReply(request.isQuickReply()).build());
        if (request.getType() == AgentExecutionType.REACT) {
            context.setOptions(AgentOptions.builder().model(input.getModel()).baseUrl(input.getBaseUrl())
                    .apiKey(input.getApiKey()).temperature(input.getTemperature()).maxTokens(input.getMaxTokens())
                    .maxStepsPerTurn(request.isMemoryWrite() ? 3 : request.isSearchEnabled() ? 10 : 5)
                    .historyMessageLimit(request.isRoleplay() ? 64 : 20)
                    .contextWindowTokens(request.getContextWindowTokens()).fastReply(request.isQuickReply()).build());
        }
    }
}
