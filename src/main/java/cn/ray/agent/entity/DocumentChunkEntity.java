package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocumentChunkEntity {
    private Long id;
    private Long documentId;
    private Long userId;
    private String content;
    /** pgvector 字面量格式，如 "[0.012,-0.034,...]" */
    private String embeddingText;
    private Integer chunkIndex;
    private Integer startOffset;
    private Integer endOffset;
    private String chunkType;
    private String metadata;
    private LocalDateTime createdAt;

    /** 向量检索联表返回字段 */
    private String documentTitle;
    private Double similarity;
}
