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
public class DocumentEntity {
    private Long id;
    private Long userId;
    private String title;
    private String fileName;
    private String tag;
    /** PENDING / READY / FAILED */
    private String status;
    private LocalDateTime processingStartedAt;
    private LocalDateTime processingFinishedAt;
    private String errorMessage;
    private String fullText;
    private Integer charCount;
    private Double docWeight;
    private String docType;
    /** 预汇总的有效索引分块数与词频总数，支撑 O(文档数) 获取语料全局统计 */
    @Builder.Default
    private Integer chunkCount = 0;
    @Builder.Default
    private Long totalTokens = 0L;
    private Long ingestVersion;
    private Boolean isDeleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
