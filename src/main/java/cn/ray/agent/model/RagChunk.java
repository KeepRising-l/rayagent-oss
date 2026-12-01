package cn.ray.agent.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * RAG 检索流水线内部流转的知识分块对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagChunk {
    private Long chunkId;
    private Long documentId;
    private String documentTitle;
    private String content;
    private Integer chunkIndex;
    /** 向量余弦相似度 [0, 1] */
    private double similarity;
    /** 校准后的 BM25 关键词置信度 [0, 1] */
    private double keywordScore;
    /** RRF 倒数排名融合得分 */
    private double rrfScore;
    /** 多维重排最终得分 */
    private double rerankScore;
}
