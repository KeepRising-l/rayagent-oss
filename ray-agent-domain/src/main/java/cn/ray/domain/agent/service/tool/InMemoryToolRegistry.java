package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.model.valobj.ToolSchema;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存工具注册表
 */
public class InMemoryToolRegistry implements ToolRegistry {
    
    private final Map<String, Tool> tools = new ConcurrentHashMap<>();
    
    @Override
    public void register(Tool tool) {
        tools.put(tool.name(), tool);
    }
    
    @Override
    public Optional<Tool> lookup(String name) {
        return Optional.ofNullable(tools.get(name));
    }
    
    @Override
    public List<ToolSchema> schemas() {
        return tools.values().stream()
                .map(ToolSchema::from)
                .toList();
    }
    
    @Override
    public List<Tool> tools() {
        return new ArrayList<>(tools.values());
    }
}