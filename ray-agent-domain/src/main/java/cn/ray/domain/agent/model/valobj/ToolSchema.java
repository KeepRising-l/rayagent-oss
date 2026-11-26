package cn.ray.domain.agent.model.valobj;

import cn.ray.domain.agent.service.tool.Tool;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 工具 Schema - 用于传递给 LLM
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ToolSchema {
    
    private String name;
    private String description;
    private Map<String, Object> parameters;
    
    /**
     * 从 Tool 创建 ToolSchema
     * 是给发给模型的工具说明
     */
    public static ToolSchema from(cn.ray.domain.agent.service.tool.Tool tool) {
        return ToolSchema.builder()
                .name(tool.name())
                .description(tool.description())
                .parameters(tool.parameterSchema())
                .build();
    }
}