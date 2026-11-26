package cn.ray.application.identity.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败限流
 *
 * <p>按「登录账号（邮箱或用户名）+ 客户端 IP」统计连续失败次数：
 * <ul>
 *   <li>达到 {@code auth.login.captcha-after-failures}（默认 3）后，登录必须带图形验证码；</li>
 *   <li>达到 {@code auth.login.max-failures}（默认 5）后锁定 {@code auth.login.lock-minutes}（默认 15）分钟；</li>
 *   <li>登录成功即清零。</li>
 * </ul>
 *
 * <p>内存实现，单实例部署够用；多实例部署应换成 Redis 计数。
 */
@Service
public class LoginAttemptGuard {

    /** 超过该规模才做一次过期清理，避免每次请求都全表扫描 */
    private static final int PURGE_THRESHOLD = 512;

    @Value("${auth.login.max-failures:5}")
    private int maxFailures = 5;

    @Value("${auth.login.lock-minutes:15}")
    private int lockMinutes = 15;

    @Value("${auth.login.captcha-after-failures:3}")
    private int captchaAfterFailures = 3;

    @Value("${auth.login.failure-window-minutes:30}")
    private int failureWindowMinutes = 30;

    private static final class Attempt {
        int failures;
        long lastFailureAt;
        long lockedUntil;
    }

    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();

    /**
     * 锁定期内直接拒绝
     *
     * @throws IllegalArgumentException 锁定中，附带剩余分钟数
     */
    public void assertAllowed(String account, String ip) {
        Attempt a = attempts.get(key(account, ip));
        if (a == null) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (a) {
            if (a.lockedUntil > now) {
                long minutes = Math.max(1, (a.lockedUntil - now + 59_999) / 60_000);
                throw new IllegalArgumentException("登录失败次数过多，请 " + minutes + " 分钟后再试");
            }
        }
    }

    /** 是否需要图形验证码（连续失败达到阈值） */
    public boolean isCaptchaRequired(String account, String ip) {
        Attempt a = attempts.get(key(account, ip));
        if (a == null) {
            return false;
        }
        synchronized (a) {
            return a.failures >= captchaAfterFailures;
        }
    }

    public void onFailure(String account, String ip) {
        purgeIfNeeded();
        Attempt a = attempts.computeIfAbsent(key(account, ip), k -> new Attempt());
        long now = System.currentTimeMillis();
        synchronized (a) {
            // 超出统计窗口则重新计数
            if (a.lastFailureAt > 0 && now - a.lastFailureAt > failureWindowMinutes * 60_000L) {
                a.failures = 0;
            }
            a.failures++;
            a.lastFailureAt = now;
            if (a.failures >= maxFailures) {
                a.lockedUntil = now + lockMinutes * 60_000L;
            }
        }
    }

    public void onSuccess(String account, String ip) {
        attempts.remove(key(account, ip));
    }

    /** 管理员清除指定账号（用户名或邮箱）在所有 IP 下的连续失败与锁定状态 */
    public void clearForAccount(String account) {
        if (account == null || account.isBlank()) return;
        String prefix = account.trim().toLowerCase() + "|";
        attempts.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** 剩余可尝试次数（供前端提示） */
    public int remainingAttempts(String account, String ip) {
        Attempt a = attempts.get(key(account, ip));
        if (a == null) {
            return maxFailures;
        }
        synchronized (a) {
            return Math.max(0, maxFailures - a.failures);
        }
    }

    private void purgeIfNeeded() {
        if (attempts.size() < PURGE_THRESHOLD) {
            return;
        }
        long deadline = System.currentTimeMillis() - failureWindowMinutes * 60_000L;
        attempts.entrySet().removeIf(e -> {
            Attempt a = e.getValue();
            synchronized (a) {
                return a.lockedUntil < System.currentTimeMillis() && a.lastFailureAt < deadline;
            }
        });
    }

    private String key(String account, String ip) {
        return (account == null ? "" : account.trim().toLowerCase()) + "|" + (ip == null ? "unknown" : ip);
    }
}
