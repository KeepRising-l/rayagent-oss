package cn.ray.application.identity.port;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 登录令牌仓储端口。
 *
 * <p>只接触令牌的 SHA-256 哈希，仓储层从不见到令牌原文。
 */
public interface LoginTokenRepository {

    /** 令牌记录：归属用户 + 过期时间 */
    record TokenRecord(Long userId, LocalDateTime expiresAt) {
    }

    void save(String tokenHash, Long userId, LocalDateTime expiresAt);

    Optional<TokenRecord> findByHash(String tokenHash);

    void updateExpiry(String tokenHash, LocalDateTime expiresAt);

    void deleteByHash(String tokenHash);

    /** @return 被删除的令牌数 */
    int deleteByUserId(Long userId);

    /** 删除 {@code expires_at <= now} 的记录 @return 被删除的令牌数 */
    int deleteExpired(LocalDateTime now);
}
