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
public class ChatMessageEntity {
    private Long id;
    private Long sessionId;
    private Long userId;
    /** USER / ASSISTANT */
    private String role;
    private String content;
    /** DONE / CANCELLED */
    private String status;
    /** 引用来源 JSON 字符串（PG 中为 JSONB） */
    private String citations;
    private LocalDateTime createdAt;
}
