package cn.ray.agent.service.chat;

import cn.ray.agent.common.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于 Redis Lua 的原子滑动窗口频率限流 + 用户日额度 Token 限流服务。
 *
 * 工程关键设计：
 * 1. 使用 Hash Tag `{userId}` 保证 QPM 滑动窗口 Key 与日额度 Key 在 Redis Cluster 下落到同一槽位，确保多 Key Lua 原子性；
 * 2. 两段核销：请求前原子校验 QPM + 已用日额度是否超限，响应流结束后原子累加真实/估算 Token；
 * 3. 本地/单测无 Redis 时使用并发安全的内存滑动窗口与日额度账本兜底；线上连 Redis 若短暂异常则 Fail-Open 降级放行不误杀主链路。
 */
@Slf4j
@Service
public class RateLimitService {

    /**
     * 原子检查：清理过期滑动窗口元素 -> 校验 QPM -> 校验日 Token 余量 -> 记录本次请求并续期窗口 TTL。
     * 返回值：1=放行，-1=触发分钟级频率限流，-2=今日 Token 额度已耗尽。
     */
    static final DefaultRedisScript<Long> ACQUIRE_LUA_SCRIPT = new DefaultRedisScript<>(
            "redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, tonumber(ARGV[1]) - tonumber(ARGV[2]))\n"
                    + "local reqCount = redis.call('ZCARD', KEYS[1])\n"
                    + "if reqCount >= tonumber(ARGV[3]) then\n"
                    + "    return -1\n"
                    + "end\n"
                    + "local usedTokens = tonumber(redis.call('GET', KEYS[2]) or '0')\n"
                    + "if usedTokens >= tonumber(ARGV[5]) then\n"
                    + "    return -2\n"
                    + "end\n"
                    + "redis.call('ZADD', KEYS[1], tonumber(ARGV[1]), ARGV[4])\n"
                    + "redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]))\n"
                    + "return 1\n",
            Long.class
    );

    /**
     * 原子记账：流结束核销真实 Token 并仅在首次设置当日过期时间。
     */
    static final DefaultRedisScript<Long> CONSUME_TOKENS_LUA_SCRIPT = new DefaultRedisScript<>(
            "local total = redis.call('INCRBY', KEYS[1], tonumber(ARGV[1]))\n"
                    + "if redis.call('TTL', KEYS[1]) < 0 then\n"
                    + "    redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))\n"
                    + "end\n"
                    + "return total\n",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    /** 无 Redis 环境下（如单测/本地单机调试）使用的内存等价限流状态 */
    private final ConcurrentHashMap<Long, Deque<Long>> localWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> localDailyTokens = new ConcurrentHashMap<>();

    @Value("${ray.rate-limit.qpm-limit:20}")
    private int qpmLimit = 20;

    @Value("${ray.rate-limit.window-seconds:60}")
    private int windowSeconds = 60;

    @Value("${ray.rate-limit.daily-token-quota:200000}")
    private long dailyTokenQuota = 200000L;

    @Autowired
    public RateLimitService(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(redisTemplateProvider == null ? null : redisTemplateProvider.getIfAvailable());
    }

    public RateLimitService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void checkAndAcquire(Long userId) {
        if (userId == null || qpmLimit <= 0 || dailyTokenQuota <= 0) {
            return;
        }
        String day = LocalDate.now().toString();
        String qpmKey = buildQpmKey(userId);
        String tokenKey = buildDailyTokenKey(userId, day);
        long nowMs = System.currentTimeMillis();
        long windowMs = Math.max(1, windowSeconds) * 1000L;

        if (redisTemplate != null) {
            Long code;
            try {
                code = redisTemplate.execute(
                        ACQUIRE_LUA_SCRIPT,
                        List.of(qpmKey, tokenKey),
                        String.valueOf(nowMs),
                        String.valueOf(windowMs),
                        String.valueOf(qpmLimit),
                        nowMs + ":" + UUID.randomUUID(),
                        String.valueOf(dailyTokenQuota)
                );
            } catch (Exception e) {
                log.warn("[RateLimit] Redis Lua 执行异常，已降级放行 userId={}: {}", userId, e.getMessage());
                return;
            }
            if (Long.valueOf(-1L).equals(code)) {
                throw new BizException(429, "提问过于频繁，请稍后再试（触发分钟级滑动限流）");
            }
            if (Long.valueOf(-2L).equals(code)) {
                throw new BizException(429, "今日 Token 额度已用完，请明日再试");
            }
            return;
        }

        // 无 Redis 内存兜底实现
        Deque<Long> timestamps = localWindows.computeIfAbsent(userId, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            long cutoff = nowMs - windowMs;
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= qpmLimit) {
                throw new BizException(429, "提问过于频繁，请稍后再试（触发分钟级滑动限流）");
            }
            long used = localDailyTokens.getOrDefault(tokenKey, new AtomicLong(0)).get();
            if (used >= dailyTokenQuota) {
                throw new BizException(429, "今日 Token 额度已用完，请明日再试");
            }
            timestamps.addLast(nowMs);
        }
    }

    public void recordTokenUsage(Long userId, int totalTokens) {
        if (userId == null || totalTokens <= 0) {
            return;
        }
        String day = LocalDate.now().toString();
        String tokenKey = buildDailyTokenKey(userId, day);
        if (redisTemplate != null) {
            try {
                long ttlSec = secondsUntilEndOfDay();
                redisTemplate.execute(
                        CONSUME_TOKENS_LUA_SCRIPT,
                        List.of(tokenKey),
                        String.valueOf(totalTokens),
                        String.valueOf(ttlSec)
                );
            } catch (Exception e) {
                log.warn("[RateLimit] 记录日额度 Token 失败 userId={}: {}", userId, e.getMessage());
            }
            return;
        }
        localDailyTokens.computeIfAbsent(tokenKey, k -> new AtomicLong(0)).addAndGet(totalTokens);
    }

    public long getUsedDailyTokens(Long userId) {
        if (userId == null) {
            return 0L;
        }
        String tokenKey = buildDailyTokenKey(userId, LocalDate.now().toString());
        if (redisTemplate != null) {
            try {
                String raw = redisTemplate.opsForValue().get(tokenKey);
                return (raw == null || raw.isBlank()) ? 0L : Long.parseLong(raw.trim());
            } catch (Exception e) {
                return 0L;
            }
        }
        return localDailyTokens.getOrDefault(tokenKey, new AtomicLong(0)).get();
    }

    public void resetLocalState() {
        localWindows.clear();
        localDailyTokens.clear();
    }

    static String buildQpmKey(Long userId) {
        return "rayagent:rl:{" + userId + "}:qpm";
    }

    static String buildDailyTokenKey(Long userId, String day) {
        return "rayagent:rl:{" + userId + "}:tokens:" + day;
    }

    private static long secondsUntilEndOfDay() {
        LocalDateTime now = LocalDateTime.now(ZoneId.systemDefault());
        LocalDateTime endOfDay = LocalDateTime.of(now.toLocalDate().plusDays(1), LocalTime.MIDNIGHT);
        return Math.max(60L, Duration.between(now, endOfDay).getSeconds());
    }
}
