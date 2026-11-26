package cn.ray.domain.agent.service.armory.node;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.service.armory.ArmoryNode;

import java.util.HashSet;
import java.util.Objects;

public final class RootNode implements ArmoryNode {
    @Override public void apply(ArmoryRequest request, ArmoryContext context) {
        Objects.requireNonNull(request.getType(), "执行类型不能为空");
        Objects.requireNonNull(request.getUserId(), "用户身份不能为空");
        Objects.requireNonNull(request.getModelSettings(), "模型配置不能为空");
        Objects.requireNonNull(request.getPersonaPrompt(), "身份指令不能为空");
        Objects.requireNonNull(request.getOutputInstructions(), "输出指令不能为空");
        Objects.requireNonNull(request.getSummary(), "历史摘要不能为空");
        Objects.requireNonNull(request.getHistory(), "历史不能为空");
        Objects.requireNonNull(request.getDocumentHistory(), "单文档历史不能为空");
        Objects.requireNonNull(request.getMemories(), "记忆列表不能为空");
        Objects.requireNonNull(request.getPluginNames(), "插件列表不能为空");
        if (request.getPluginNames().stream().anyMatch(name -> name == null || name.isBlank())
                || new HashSet<>(request.getPluginNames()).size() != request.getPluginNames().size()) {
            throw new IllegalArgumentException("插件注册名必须非空且不能重复");
        }
        if (request.getType() == AgentExecutionType.REACT) {
            Objects.requireNonNull(request.getModelPort(), "普通 Agent 缺少模型端口");
            if (request.getModelSettings().getMaxTokens() <= 0
                    || request.getContextWindowTokens() <= request.getModelSettings().getMaxTokens()) {
                throw new IllegalArgumentException("上下文预算必须大于有效的输出预算");
            }
            if (request.isMemoryWrite()) {
                if (request.getAuthorizedMemoryContent().isBlank() || request.getMemoryTool() == null
                        || !"memory_save".equals(request.getMemoryTool().name())) {
                    throw new IllegalArgumentException("记忆写入需要明确内容与授权工具");
                }
            } else if (request.getMemoryTool() != null) {
                throw new IllegalArgumentException("未授权的记忆工具不能装配");
            }
            if (request.isRagToolEnabled()) {
                if (!"rag_search".equals(request.getRagTool().name())) {
                    throw new IllegalArgumentException("知识库检索工具名称必须为 rag_search");
                }
                if (request.isSearchEnabled() || request.getWebFetchPort() != null) {
                    throw new IllegalArgumentException("私人知识库检索工具不能与公网搜索工具同时装配");
                }
            }
            if (request.getNeighborTool() != null) {
                if (!request.isRagToolEnabled()) {
                    throw new IllegalArgumentException("邻近分块工具不能脱离 rag_search 单独装配");
                }
                if (!"kb_read_neighbor".equals(request.getNeighborTool().name())) {
                    throw new IllegalArgumentException("邻近分块工具名称必须为 kb_read_neighbor");
                }
                if (request.isSearchEnabled() || request.getWebFetchPort() != null) {
                    throw new IllegalArgumentException("私人知识库检索工具不能与公网搜索工具同时装配");
                }
            }
            if (request.isSearchEnabled() && !request.isMemoryWrite()) {
                Objects.requireNonNull(request.getWebSearchPort(), "搜索能力缺少端口");
            }
            if (request.getScopeTags() != null && !request.isRagToolEnabled()) {
                throw new IllegalArgumentException("普通 Agent 不能隐式装配私人知识库");
            }
        } else {
            if (request.isSearchEnabled() || request.isMemoryWrite() || request.getMemoryTool() != null
                    || request.getRagTool() != null || request.getNeighborTool() != null
                    || request.getWebFetchPort() != null) {
                throw new IllegalArgumentException("知识库应用不能隐式装配搜索或记忆写入工具");
            }
            if (request.getType() == AgentExecutionType.DOCUMENT) {
                Objects.requireNonNull(request.getDocumentPrompt(), "单文档场景指令不能为空");
            }
        }
    }
}
