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
    private Long ingestVersion;
    private Boolean isDeleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
