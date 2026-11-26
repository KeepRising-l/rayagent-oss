package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.model.valobj.ToolContext;
import java.util.Map;

/**
 * 工具接口 - Agent 可调用的工具
 */
public interface Tool {
    String name();
    String description();
    Map<String, Object> parameterSchema();
    String execute(String arguments, ToolContext context);
}