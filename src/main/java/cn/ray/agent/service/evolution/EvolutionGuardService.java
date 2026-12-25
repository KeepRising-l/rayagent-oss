package cn.ray.agent.service.evolution;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台自进化与复盘护栏服务：
 * 1. 分布式并发锁（Redis SET NX EX + Lua 原子释放；单机/测试无 Redis 时自动退化为本地内存锁）；
 * 2. 后台 LLM 每日 Token 成本上限（默认 50,000 tokens/天），防止凌晨复盘与文档编译意外烧光配额。
 */
@Slf4j
@Service
public class EvolutionGuardService {

    private static final String LOCK_PREFIX = "rayagent:evo:lock:";
    private static final String BUDGET_PREFIX = "rayagent:evo:budget:";
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final ConcurrentHashMap<String, String> localLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> localBudgets = new ConcurrentHashMap<>();

    @Value("${evolution.daily-token-budget:50000}")
    private int dailyTokenBudget = 50000;

    @Autowired
    public EvolutionGuardService(ObjectProvider<StringRedisTemplate> redisProvider) {
        this(redisProvider == null ? null : redisProvider.getIfAvailable());
    }

    public EvolutionGuardService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public int getDailyTokenBudget() {
        return dailyTokenBudget;
    }

    public String tryAcquireUserLock(Long userId, String scope, Duration ttl) {
        String key = LOCK_PREFIX + scope + ":" + userId;
        String token = UUID.randomUUID().toString();
        if (redisTemplate != null) {
            try {
                Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, token, ttl);
                return Boolean.TRUE.equals(ok) ? token : null;
            } catch (Exception e) {
                log.warn("[EvoGuard] Redis 抢锁失败，降级本地锁 key={}: {}", key, e.getMessage());
            }
        }
        return localLocks.putIfAbsent(key, token) == null ? token : null;
    }

    public void releaseUserLock(Long userId, String scope, String token) {
        if (token == null) return;
        String key = LOCK_PREFIX + scope + ":" + userId;
        if (redisTemplate != null) {
            try {
                redisTemplate.execute(UNLOCK_SCRIPT, List.of(key), token);
                return;
            } catch (Exception e) {
                log.warn("[EvoGuard] Redis 释放锁异常 key={}: {}", key, e.getMessage());
            }
        }
        localLocks.remove(key, token);
    }

    public boolean hasRemainingBudget(Long userId) {
        return getUsedTokensToday(userId) < Math.max(1000, dailyTokenBudget);
    }

    public int getUsedTokensToday(Long userId) {
        String key = budgetKey(userId);
        if (redisTemplate != null) {
            try {
                String raw = redisTemplate.opsForValue().get(key);
                return raw == null ? 0 : Integer.parseInt(raw);
            } catch (Exception e) {
                log.debug("[EvoGuard] 读取 Redis 预算失败: {}", e.getMessage());
            }
        }
        AtomicInteger local = localBudgets.get(key);
        return local == null ? 0 : local.get();
    }

    public int recordTokensUsed(Long userId, int tokens) {
        if (tokens <= 0) return getUsedTokensToday(userId);
        String key = budgetKey(userId);
        if (redisTemplate != null) {
            try {
                Long after = redisTemplate.opsForValue().increment(key, tokens);
                if (after != null && after == tokens) {
                    redisTemplate.expire(key, Duration.ofHours(36));
                }
                return after == null ? tokens : after.intValue();
            } catch (Exception e) {
                log.debug("[EvoGuard] 写入 Redis 预算失败: {}", e.getMessage());
            }
        }
        return localBudgets.computeIfAbsent(key, k -> new AtomicInteger(0)).addAndGet(tokens);
    }

    private static String budgetKey(Long userId) {
        return BUDGET_PREFIX + userId + ":" + LocalDate.now().format(DATE_FMT);
    }
}
