package cn.ray.domain.agent.model.valobj;

import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import java.util.List;

/** 唯一终态的快照；应用层决定保存与通知顺序，domain 不发送 done。 */
public record ExecutionResult(ExecutionStatus status, String text,
                              List<CitationAssembler.Citation> citations,
                              ModelChunk.TokenUsage usage, String error, Throwable cause) {
    public ExecutionResult {
        text = text == null ? "" : text;
        citations = List.copyOf(citations);
    }
    public static ExecutionResult cancelled() {
        return new ExecutionResult(ExecutionStatus.CANCELLED, "", List.of(), null, null, null);
    }
}
