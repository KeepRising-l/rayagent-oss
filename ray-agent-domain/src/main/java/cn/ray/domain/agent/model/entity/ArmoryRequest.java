package cn.ray.domain.agent.model.entity;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.agent.service.tool.Tool;
import lombok.Builder;
import lombok.Getter;

import java.util.Collection;
import java.util.List;

/** 应用层提供已授权的输入；不持有应用服务，也不输出含凭据的 toString。 */
@Getter
@Builder
public final class ArmoryRequest {
    private final AgentExecutionType type;
    private final Long userId;
    private final ModelConfig modelSettings;
    private final ModelPort modelPort;
    private final WebSearchPort webSearchPort;
    private final WebFetchPort webFetchPort;
    private final boolean searchEnabled;
    private final boolean roleplay;
    private final String authorizedMemoryContent;
    private final Tool memoryTool;
    private final Tool ragTool;
    private final Tool neighborTool;
    private final boolean fastReply;
    @Builder.Default private final int contextWindowTokens = 16384;
    @Builder.Default private final String personaPrompt = "";
    @Builder.Default private final String outputInstructions = "";
    @Builder.Default private final String summary = "";
    @Builder.Default private final List<String> memories = List.of();
    @Builder.Default private final List<ChatMessage> history = List.of();
    private final Collection<String> scopeTags;
    private final String documentPrompt;
    @Builder.Default private final List<ModelMessage> documentHistory = List.of();
    @Builder.Default private final List<String> pluginNames = List.of();
    @Builder.Default private final CancellationSignal cancellation = CancellationSignal.none();

    public boolean isMemoryWrite() { return authorizedMemoryContent != null; }
    public boolean isRagToolEnabled() { return ragTool != null && !isMemoryWrite(); }
    public boolean isNeighborToolEnabled() { return neighborTool != null && isRagToolEnabled(); }
    public boolean isWebFetchEnabled() { return searchEnabled && webFetchPort != null && !isMemoryWrite(); }
    public boolean isQuickReply() {
        // 响应速度偏好与工具权限独立；自动模式快速回答也允许按需搜索。
        return type == AgentExecutionType.REACT && fastReply && !isMemoryWrite();
    }
}
