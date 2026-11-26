package cn.ray.domain.identity.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 系统用户实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SysUser {

    /**
     * 用户 ID
     */
    private Long id;

    /**
     * 用户名
     */
    private String username;

    /**
     * 邮箱（登录账号）
     */
    private String email;

    /**
     * 密码哈希值
     */
    private String passwordHash;

    /**
     * 用户状态
     */
    private String status;

    /**
     * 用户角色
     */
    private String role;

    /**
     * 昵称（设置页可改；空则前端回退显示用户名）
     */
    private String nickname;

    /**
     * 头像（预设表情字符，由设置页的选择器决定；空则回退首字母）
     */
    private String avatar;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 更新时间
     */
    private LocalDateTime updatedAt;

    /**
     * 最后登录时间
     */
    private LocalDateTime lastLoginAt;

    /**
     * 自带对话模型 API Base URL（BYOK；与 Key、模型名共同构成完整配置）
     */
    private String llmBaseUrl;

    /**
     * 自带对话模型 API Key（BYOK；服务端存库，接口只回脱敏值）
     */
    private String llmApiKey;

    /**
     * 自带对话模型名（BYOK；完整配置时必填）
     */
    private String llmModel;
}
