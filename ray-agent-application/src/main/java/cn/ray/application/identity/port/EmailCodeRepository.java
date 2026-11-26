package cn.ray.application.identity.port;

import cn.ray.domain.identity.model.EmailCode;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 邮箱验证码仓储接口
 */
public interface EmailCodeRepository {

    EmailCode save(EmailCode code);

    Optional<EmailCode> findById(Long id);

    /**
     * 取该邮箱在指定用途下最近一条未过期未使用的验证码
     *
     * @param purpose REGISTER / RESET，不同用途互不通用
     */
    Optional<EmailCode> findLatestByEmailAndNotExpired(String email, String purpose, LocalDateTime now);

    void markAsUsed(Long codeId);

    /** 新码成功投递后，使同邮箱同用途且 ID 更小的旧码失效。 */
    void invalidatePrevious(String email, String purpose, Long keepId);

    int cleanupExpired(LocalDateTime expiredTime);
}
