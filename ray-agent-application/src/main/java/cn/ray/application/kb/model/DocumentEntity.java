package cn.ray.application.kb.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 文档实体 - 对应 document 表
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocumentEntity {

    private Long id;

    private Long userId;

    private String title;

    private String fileName;

    /**
     * 用户自定义标签（领域）；标题与标签分离（F-53）；空则默认取文件名
     */
    private String tag;

    /**
     * 状态：PENDING / PARSING / READY / FAILED
     */
    private String status;

    /** 本次异步处理开始时间；覆盖上传时旧文档仍保持 READY。 */
    private LocalDateTime processingStartedAt;

    /** 本次异步处理结束时间（成功或失败）。 */
    private LocalDateTime processingFinishedAt;

    /** 最近一次处理失败原因；成功开始/完成新任务时清空。 */
    private String errorMessage;

    private Boolean isDeleted;

    /**
     * 完整文档正文（RAG V2 分层存储）：面试/导出场景直接读全文，不必从分块拼接。
     */
    private String fullText;

    /** 字数统计（中文按字符计） */
    private Integer wordCount;

    /** 字符数统计 */
    private Integer charCount;

    /**
     * 文档权重（1.0~2.0），重排序时作为整体乘数：简历 &gt; 随手笔记。
     */
    private Double docWeight;

    /** 文档类型：MARKDOWN / PLAIN_TEXT / CODE / FAQ，决定自适应分块策略 */
    private String docType;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
