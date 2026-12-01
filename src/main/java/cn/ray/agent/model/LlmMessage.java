package cn.ray.agent.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 直通 OpenAI Chat Completions 协议的消息结构（零多余领域对象转换）。
 *
 * OpenAI Function Calling 多轮对话要求严格配对四类角色：
 * 1. system    : 系统指令
 * 2. user      : 用户提问
 * 3. assistant : 模型回复（如果决定调工具，则携带 toolCalls 列表，每个元素有唯一 id）
 * 4. tool      : 工具执行结果（必须携带与上面对应的 toolCallId，否则大模型直接报 400 协议错误）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmMessage {

    private String role;
    private String content;
    private List<ToolCall> toolCalls;
    private String toolCallId;

    public static LlmMessage user(String content) {
        return LlmMessage.builder().role("user").content(content).build();
    }

    public static LlmMessage assistant(String content, List<ToolCall> toolCalls) {
        return LlmMessage.builder()
                .role("assistant")
                .content(content)
                .toolCalls(toolCalls == null || toolCalls.isEmpty() ? null : toolCalls)
                .build();
    }

    public static LlmMessage toolResult(String toolCallId, String content) {
        return LlmMessage.builder()
                .role("tool")
                .toolCallId(toolCallId)
                .content(content)
                .build();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ToolCall {
        private String id;
        private String name;
        private String arguments;
    }

    /**
     * 统一的引用来源数据结构（知识库分块引用 & 联网搜索网页链接共用同一套 JSON 字段）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CitationItem {
        private Integer index;
        private Long documentId;
        private Long chunkId;
        private String title;
        private String url;
        private String content;
        private Double similarity;
    }
}
