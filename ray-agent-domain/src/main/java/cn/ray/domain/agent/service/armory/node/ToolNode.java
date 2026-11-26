package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.service.armory.ArmoryNode;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;
import cn.ray.domain.agent.service.tool.WebFetchTool;
import cn.ray.domain.agent.service.tool.WebSearchTool;

public final class ToolNode implements ArmoryNode {
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        InMemoryToolRegistry tools = new InMemoryToolRegistry();
        if (request.getType() == AgentExecutionType.REACT) {
            if (request.isMemoryWrite()) {
                tools.register(request.getMemoryTool());
            } else {
                if (request.isSearchEnabled()) {
                    tools.register(new WebSearchTool(request.getWebSearchPort()));
                    if (request.isWebFetchEnabled()) {
                        tools.register(new WebFetchTool(request.getWebFetchPort()));
                    }
                }
                if (request.isRagToolEnabled()) {
                    tools.register(request.getRagTool());
                    if (request.isNeighborToolEnabled()) {
                        tools.register(request.getNeighborTool());
                    }
                }
            }
        }
        context.setTools(tools);
    }
}
