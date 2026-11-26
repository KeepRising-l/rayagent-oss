package cn.ray.application.agent.model;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 应用输出：运行事件之外，还包含会话、落库消息和收尾通知。 */
public sealed interface ChatEvent {
    record Session(long id) implements ChatEvent {}
    /** 请求标识用于关联服务器执行记录，客户端可按需保留。 */
    record Request(String id) implements ChatEvent {}
    record UserMessage(long id, String content, List<cn.ray.application.attachment.ChatAttachmentStore.Info> attachments) implements ChatEvent {}
    record Status(String value) implements ChatEvent {}
    record Route(String route, String reason) implements ChatEvent {}
    record Content(String text) implements ChatEvent {}
    record ToolCall(String name) implements ChatEvent {}
    record Citations(List<CitationAssembler.Citation> values) implements ChatEvent {
        public Citations { values = List.copyOf(values); }
    }
    record Miss() implements ChatEvent {}
    record Message(long id, String content) implements ChatEvent {}
    record ExecutionSummary(String status, String stopReason, String terminalReason,
                            int modelCalls, int maxModelCalls,
                            int toolCalls, int maxToolCalls,
                            int usageCalls, long reportedTotalTokens,
                            Integer retrievedChunks, Long retrievalMs,
                            boolean truncated) implements ChatEvent {
        public static ExecutionSummary from(ExecutionControl.Snapshot snapshot, ModelChunk.TokenUsage fallbackTokens) {
            long tokens = snapshot.reportedTotalTokens();
            int usageCalls = snapshot.usageCalls();
            if (usageCalls == 0 && fallbackTokens != null && fallbackTokens.getTotalTokens() > 0) {
                tokens = fallbackTokens.getTotalTokens();
                usageCalls = 1;
            }
            return new ExecutionSummary(
                    snapshot.status(),
                    snapshot.stopReason() == null ? null : snapshot.stopReason().name(),
                    snapshot.terminalReason(),
                    snapshot.modelCalls(),
                    snapshot.maxModelCalls(),
                    snapshot.toolCalls(),
                    snapshot.maxToolCalls(),
                    usageCalls,
                    tokens,
                    snapshot.retrievedChunks(),
                    snapshot.retrievalDurationMs(),
                    snapshot.truncated());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("status", status);
            if (stopReason != null) values.put("stopReason", stopReason);
            if (terminalReason != null) values.put("terminalReason", terminalReason);
            values.put("modelCalls", modelCalls);
            values.put("maxModelCalls", maxModelCalls);
            values.put("toolCalls", toolCalls);
            values.put("maxToolCalls", maxToolCalls);
            values.put("usageCalls", usageCalls);
            values.put("reportedTotalTokens", reportedTotalTokens);
            if (retrievedChunks != null) values.put("retrievedChunks", retrievedChunks);
            if (retrievalMs != null) values.put("retrievalMs", retrievalMs);
            values.put("truncated", truncated);
            return values;
        }
    }
    record Metrics(Map<String, Long> values) implements ChatEvent {
        public Metrics { values = Map.copyOf(values); }
    }
    record Error(String message) implements ChatEvent {}
    record Done() implements ChatEvent {}
}
