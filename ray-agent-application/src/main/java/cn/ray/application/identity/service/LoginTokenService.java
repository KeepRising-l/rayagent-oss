package cn.ray.application.identity.service;

import cn.ray.application.identity.port.LoginTokenRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * 登录令牌服务（数据库持久化版，取代原内存版 {@code LoginTokenStore}）
 *
 * <p>登录成功签发 token，前端通过 {@code X-User-Token} 请求头携带；
 * 有效期 7 天，命中后滑动续期；改密 / 禁用账号时可
 * {@link #revokeAllForUser(Long)} 一次性踢下线。
 *
 * <p>与内存版相比：
 * <ul>
 *   <li>重启不掉线，也可多实例共享；</li>
 *   <li>库里只存令牌的 SHA-256 哈希，数据库泄露拿不到可用令牌；</li>
 *   <li>续期只在剩余有效期不足一半时才写库，避免每个请求多一次 UPDATE。</li>
 * </ul>
 */
@Service
public class LoginTokenService {

    /** 令牌有效期：7 天（滑动续期） */
    public static final long TTL_MILLIS = 7L * 24 * 60 * 60 * 1000;

    private static final Duration TTL = Duration.ofMillis(TTL_MILLIS);

    private final LoginTokenRepository repository;
    private final Clock clock;

    @Autowired
    public LoginTokenService(LoginTokenRepository repository) {
        this(repository, Clock.systemDefaultZone());
    }

    /** 测试用：注入可控时钟 */
    LoginTokenService(LoginTokenRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** 签发新令牌，返回令牌原文（只此一次，库里只存哈希） */
    public String issue(Long userId) {
        String token = UUID.randomUUID().toString().replace("-", "");
        repository.save(hash(token), userId, LocalDateTime.now(clock).plus(TTL));
        return token;
    }

    /**
     * 解析令牌；过期即失效并清理，命中且剩余有效期不足一半则续期
     */
    public Optional<Long> resolve(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = hash(token.trim());
        Optional<LoginTokenRepository.TokenRecord> record = repository.findByHash(tokenHash);
        if (record.isEmpty()) {
            return Optional.empty();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime expiresAt = record.get().expiresAt();
        if (!expiresAt.isAfter(now)) {
            repository.deleteByHash(tokenHash);
            return Optional.empty();
        }
        if (Duration.between(now, expiresAt).compareTo(TTL.dividedBy(2)) < 0) {
            repository.updateExpiry(tokenHash, now.plus(TTL));
        }
        return Optional.of(record.get().userId());
    }

    public void revoke(String token) {
        if (token != null && !token.isBlank()) {
            repository.deleteByHash(hash(token.trim()));
        }
    }

    /**
     * 踢掉某用户全部令牌（改密 / 禁用账号时调用）
     *
     * @return 被吊销的令牌数
     */
    public int revokeAllForUser(Long userId) {
        if (userId == null) {
            return 0;
        }
        return repository.deleteByUserId(userId);
    }

    /** 令牌剩余有效期（秒）；无效或已过期返回 0 */
    public long remainingSeconds(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        return repository.findByHash(hash(token.trim()))
                .map(r -> Math.max(0, Duration.between(LocalDateTime.now(clock), r.expiresAt()).getSeconds()))
                .orElse(0L);
    }

    /** 清理已过期的令牌记录（定时任务调用），避免表无界增长 */
    public int purgeExpired() {
        return repository.deleteExpired(LocalDateTime.now(clock));
    }

    private static String hash(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 规定必须提供的算法，走到这里说明运行环境本身有问题
            throw new IllegalStateException("JDK 不支持 SHA-256", e);
        }
    }
}
