package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.model.valobj.ToolSchema;

import java.util.List;
import java.util.Optional;

/**
 * 工具注册表 - 管理可用工具
 */
public interface ToolRegistry {
    
    /**
     * 注册工具
     */
    void register(Tool tool);
    
    /**
     * 查找工具
     */
    Optional<Tool> lookup(String name);
    
    /**
     * 获取所有工具的 Schema（用于传递给 LLM）
     */
    List<ToolSchema> schemas();
    
    /**
     * 获取所有已注册的工具
     */
    List<Tool> tools();
}