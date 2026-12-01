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
public class ChatSession {
    private Long id;
    private Long userId;
    /** agent 或 kb */
    private String mode;
    private String title;
    private String scopeTag;
    /** ACTIVE / ARCHIVED / DELETED */
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
