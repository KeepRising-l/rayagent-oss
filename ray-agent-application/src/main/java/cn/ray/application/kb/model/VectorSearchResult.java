package cn.ray.application.kb.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 向量检索结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class VectorSearchResult {
    
    /**
     * 分块ID
     */
    private Long chunkId;
    
    /**
     * 文档ID
     */
    private Long documentId;
    
    /**
     * 文档标题
     */
    private String documentTitle;
    
    /**
     * 分块内容
     */
    private String content;
    
    /**
     * 相似度分数
     */
    private double similarity;

    /**
     * 分块在原文中的序号（F-50 相邻合并用；null 表示来源不携带序号，不参与合并）
     */
    private Integer chunkIndex;
}
