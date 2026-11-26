package cn.ray.domain.knowledge.model.valobj;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 知识检索命中片段
 *
 * 一次 rag_search 的单条结果：来自哪个文档的哪个分块、相似度多少。
 * 引用溯源（CitationAssembler）将以此为基础装配。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeChunk {

    /**
     * 分块 ID
     */
    private Long chunkId;

    /**
     * 所属文档 ID
     */
    private Long documentId;

    /**
     * 所属文档标题
     */
    private String documentTitle;

    /**
     * 分块正文
     */
    private String content;

    /**
     * 相似度得分（余弦相似度，0~1，越大越相关）
     *
     * <p>只由语义（向量）检索填充。关键词召回命中的分块这里保持 0 —— BM25 分数量纲与余弦
     * 相似度完全不同，不能塞进同一字段，否则"相似度是否够高"的判断会失真。
     */
    private double similarity;

    /**
     * 关键词检索（BM25）相关度，0~1，按本次结果集内的最高分归一化
     *
     * <p>与 {@link #similarity} 分开存的原因：归一化后 keyword 一路的头部恒为 1.0，
     * 若混进 similarity，前端靠"相似度是否都低于阈值"判断未命中就会永远判不出来
     * （实际表现为：检索明明没命中，却因为一张卡显示 100% 相似度而不给用户跳转出口）。
     */
    private double keywordScore;

    /**
     * 排序/展示用的综合相关度：语义与关键词取较大者
     *
     * <p>任一路命中都算数，避免"只有关键词命中"的分块被判成完全不相关而被重排序埋掉。
     */
    public double effectiveScore() {
        return Math.max(similarity, keywordScore);
    }

    /**
     * 分块在原文中的序号（F-50 相邻合并用；null 表示来源不携带序号，不参与合并）
     */
    private Integer chunkIndex;

    /**
     * RRF 融合得分（混合检索用）
     * <p>由 HybridRetriever 设置，范围 [0, ∞)，通常在 [0, 0.5] 之间
     * <p>不与 similarity/keywordScore 混淆
     */
    private Double rrfScore;

    /**
     * 分块类型（section/paragraph/qa_pair/code_block 等）
     * <p>由 AdaptiveChunker 设置，用于前端高亮和重排序
     */
    private String chunkType;

    /**
     * 元数据（JSON，含章节标题、层级等）
     * <p>由 AdaptiveChunker 填充，前端用于显示面包屑
     */
    private java.util.Map<String, Object> metadata;

    /**
     * 在原文中的起始位置（字符偏移）
     * <p>用于前端精确跳转和高亮
     */
    private Integer startOffset;

    /**
     * 在原文中的结束位置（字符偏移）
     * <p>用于前端精确跳转和高亮
     */
    private Integer endOffset;

    /**
     * 分块最后更新时间（用于重排序中的新鲜度计算）
     */
    private java.time.LocalDateTime updatedAt;
}
