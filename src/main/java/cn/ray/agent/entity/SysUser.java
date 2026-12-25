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
public class SysUser {
    private Long id;
    private String username;
    private String email;
    private String passwordHash;
    private String status;
    /** 用户自带对话模型配置（BYOK），llmApiKey 为 AES-GCM 密文 */
    private String llmBaseUrl;
    private String llmApiKey;
    private String llmModel;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
