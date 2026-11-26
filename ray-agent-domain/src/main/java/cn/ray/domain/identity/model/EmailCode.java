package cn.ray.domain.identity.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 邮箱验证码实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmailCode {

    /**
     * 记录 ID
     */
    private Long id;

    /**
     * 邮箱地址
     */
    private String email;

    /**
     * 验证码（6 位数字）
     */
    private String code;

    /**
     * 用途：REGISTER 注册 / RESET 重置密码
     *
     * <p>同邮箱的注册码与重置码互不通用，避免重置码被拿去注册或反之。
     */
    private String purpose;

    /**
     * 是否已使用
     */
    private Boolean used;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 过期时间
     */
    private LocalDateTime expiredAt;
}
