package cn.ray.application.kb.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 向量分块实体 - 对应 document_chunk 表
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocumentChunkEntity {

    private Long id;

    private Long documentId;

    private Long userId;

    private String content;

    private float[] embedding;

    private int chunkIndex;

    /**
     * 在文档全文中的起始字符下标（含）；RAG V2 用于前端引用精确定位与高亮。
     */
    private Integer startOffset;

    /**
     * 在文档全文中的结束字符下标（不含）
     */
    private Integer endOffset;

    /**
     * 分块类型：section / qa / code / paragraph
     */
    private String chunkType;

    /**
     * 元数据 JSON（章节标题、层级、面包屑等），可空
     */
    private String metadata;
}
