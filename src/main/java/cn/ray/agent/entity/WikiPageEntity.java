package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 统一认知层实体：将“自进化 Wiki 主题页”与“顽固盲区知识卡片”合二为一。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WikiPageEntity {
    private Long id;
    private Long userId;
    private String slug;
    private String title;
    private String domain;
    private String summary;
    private String contentMd;
    /** 1024 维摘要向量字面量，仅写入时使用 */
    private String summaryEmbeddingText;
    private String linksJson;
    private String tagsJson;
    /** CAS 乐观锁版本号 */
    private Integer version;
    /** 反复提问/盲区命中次数 */
    private Integer askCount;
    /** LEARNING / MASTERED */
    private String masteryStatus;
    private String sourceDocIds;
    private String sourceSessionIds;
    private LocalDateTime lastAskedAt;
    private LocalDateTime lastReviewedAt;
    private Boolean isDeleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    /** 非持久化：语义检索返回余弦相似度 */
    private Double similarity;
}
