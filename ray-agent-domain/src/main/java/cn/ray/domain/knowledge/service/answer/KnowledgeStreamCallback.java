package cn.ray.domain.knowledge.service.answer;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;

import java.util.List;

/** 核心回答输出契约，不包含 HTTP、消息保存或用量仓储。 */
public interface KnowledgeStreamCallback {
    void onDelta(String content);

    void onCitations(List<CitationAssembler.Citation> citations);

    default void onMiss() {}

    /** 原始模型用量交给调用方处理；核心服务不做持久化。 */
    default void onUsage(ModelChunk.TokenUsage usage) {}

    void onComplete();

    default void onError(String message) {
        onComplete();
    }
}
