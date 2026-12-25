package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DailyReviewReportEntity {
    private Long id;
    private Long userId;
    private LocalDate reportDate;
    private Integer totalSessions;
    private Integer newWikiCount;
    private Integer mergedWikiCount;
    private Integer blindSpotHitCount;
    private Integer gapResolvedCount;
    private String summaryMd;
    private String quizJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
