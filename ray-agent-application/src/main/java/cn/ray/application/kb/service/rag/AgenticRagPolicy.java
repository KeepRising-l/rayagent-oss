package cn.ray.application.kb.service.rag;

import java.util.regex.Pattern;

/**
 * Agentic RAG 自适应启用策略：
 *
 * <p>普通单主题知识库提问继续走低延迟单跳 {@code KnowledgeAnswerService}；
 * 当检测到对比、跨文档、多主题拆解等复合提问时，切换为 ReAct 多跳 {@code rag_search} + {@code kb_read_neighbor}。
 */
public final class AgenticRagPolicy {

    private static final int MIN_QUESTION_LENGTH = 10;
    private static final Pattern MULTI_HOP_PATTERN = Pattern.compile(
            "(对比|比较|区别|差异|异同|优缺点|"
                    + "\\bvs\\b|\\bversus\\b|"
                    + "分别.*(?:介绍|说明|总结|列出|分析|阐述)|"
                    + "结合.*(?:和|与|以及|两|多)|"
                    + "同时.*(?:分析|说明|总结|比较)|"
                    + "从.*(?:和|与).*两个方面|"
                    + "以及.*的区别)",
            Pattern.CASE_INSENSITIVE
    );

    private AgenticRagPolicy() {
    }

    public static boolean shouldUseAgenticRag(String question) {
        if (question == null) {
            return false;
        }
        String normalized = question.strip();
        if (normalized.length() < MIN_QUESTION_LENGTH) {
            return false;
        }
        return MULTI_HOP_PATTERN.matcher(normalized).find();
    }
}
