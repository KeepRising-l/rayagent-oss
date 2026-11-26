package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 主备联网搜索路由器 - 以 Tavily 为主源、Bocha 为兜底源，带轻量熔断冷却与半开自动恢复。
 *
 * <p>策略：
 * <ul>
 *   <li>主源正常时零消耗备用源；</li>
 *   <li>管理员停用 {@code web_search} 时立即失败，绝不切换备用源；</li>
 *   <li>主源遇到 401/402/429/未配置 立即熔断冷却，普通连续故障达到阈值后进入冷却，期间直连备用源；</li>
 *   <li>冷却期满后允许半开探测主源，成功即自动切回并清零失败计数。</li>
 * </ul>
 */
@Slf4j
@Primary
@Component
public class FailoverWebSearchAdapter implements WebSearchPort {

    private static final String ADMIN_DISABLED_MSG = "已被管理员停用";

    private final WebSearchPort primary;
    private final WebSearchPort secondary;
    private final BooleanSupplier secondaryConfigured;
    private final SystemConfigService systemConfigService;
    private final int failureThreshold;
    private final long cooldownMs;
    private final LongSupplier clockMs;

    private final AtomicInteger consecutivePrimaryFailures = new AtomicInteger(0);
    private final AtomicLong primaryOpenUntilMs = new AtomicLong(0L);

    @Autowired
    public FailoverWebSearchAdapter(
            TavilySearchAdapter primary,
            BochaSearchAdapter secondary,
            @Autowired(required = false) SystemConfigService systemConfigService,
            @Value("${search.failover.failure-threshold:3}") int failureThreshold,
            @Value("${search.failover.cooldown-seconds:300}") long cooldownSeconds) {
        this(
                primary,
                secondary,
                secondary::isConfigured,
                systemConfigService,
                failureThreshold,
                Math.max(0L, cooldownSeconds) * 1000L,
                System::currentTimeMillis
        );
    }

    FailoverWebSearchAdapter(
            WebSearchPort primary,
            WebSearchPort secondary,
            BooleanSupplier secondaryConfigured,
            SystemConfigService systemConfigService,
            int failureThreshold,
            long cooldownMs,
            LongSupplier clockMs) {
        this.primary = Objects.requireNonNull(primary, "primary search port must not be null");
        this.secondary = Objects.requireNonNull(secondary, "secondary search port must not be null");
        this.secondaryConfigured = Objects.requireNonNull(secondaryConfigured, "secondaryConfigured must not be null");
        this.systemConfigService = systemConfigService;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.cooldownMs = Math.max(0L, cooldownMs);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs must not be null");
    }

    @Override
    public List<WebSearchHit> search(String query, int maxResults) {
        return search(query, maxResults, false).results();
    }

    @Override
    public SearchResult search(String query, int maxResults, boolean includeImages) {
        if (query == null || query.isBlank()) {
            return new SearchResult(List.of(), List.of());
        }
        if (systemConfigService != null && !systemConfigService.isToolEnabled("web_search")) {
            throw new IllegalStateException("联网搜索工具已被管理员停用");
        }

        long now = clockMs.getAsLong();
        long openUntil = primaryOpenUntilMs.get();
        if (openUntil > now && secondaryConfigured.getAsBoolean()) {
            return secondary.search(query, maxResults, includeImages);
        }

        try {
            SearchResult result = primary.search(query, maxResults, includeImages);
            consecutivePrimaryFailures.set(0);
            primaryOpenUntilMs.set(0L);
            if (openUntil > 0L) {
                log.info("[SearchFailover] 主搜索源 Tavily 半开探测恢复，已切回主源");
            }
            return result;
        } catch (RuntimeException primaryEx) {
            if (isAdminDisabled(primaryEx)) {
                throw primaryEx;
            }
            recordPrimaryFailure(primaryEx);
            if (!secondaryConfigured.getAsBoolean()) {
                throw primaryEx;
            }
            try {
                SearchResult fallbackResult = secondary.search(query, maxResults, includeImages);
                log.warn("[SearchFailover] 主搜索源异常，已自动切换至 Bocha 兜底: primaryReason={}",
                        summarizeError(primaryEx));
                return fallbackResult;
            } catch (RuntimeException secondaryEx) {
                if (isAdminDisabled(secondaryEx)) {
                    throw secondaryEx;
                }
                log.error("[SearchFailover] 主备搜索源均失败: primary={}, secondary={}",
                        summarizeError(primaryEx), summarizeError(secondaryEx));
                throw new IllegalStateException("主备联网搜索均不可用（主源: "
                        + summarizeError(primaryEx) + "；备用源: " + summarizeError(secondaryEx) + "）");
            }
        }
    }

    boolean isPrimaryCircuitOpen() {
        return primaryOpenUntilMs.get() > clockMs.getAsLong();
    }

    int consecutivePrimaryFailures() {
        return consecutivePrimaryFailures.get();
    }

    private void recordPrimaryFailure(RuntimeException primaryEx) {
        int failures = consecutivePrimaryFailures.incrementAndGet();
        if (cooldownMs > 0L && (isImmediateCooldownFailure(primaryEx) || failures >= failureThreshold)) {
            primaryOpenUntilMs.set(clockMs.getAsLong() + cooldownMs);
        }
    }

    private static boolean isAdminDisabled(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null && msg.contains(ADMIN_DISABLED_MSG)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isImmediateCooldownFailure(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null && (msg.contains("未配置")
                    || msg.contains("返回 401") || msg.contains(" 401")
                    || msg.contains("返回 402") || msg.contains(" 402")
                    || msg.contains("返回 429") || msg.contains(" 429"))) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static String summarizeError(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        String msg = ex.getMessage();
        if ((msg == null || msg.isBlank()) && ex.getCause() != null) {
            msg = ex.getCause().getMessage();
        }
        if (msg == null || msg.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        String clean = msg.replaceAll("\\s+", " ").trim();
        return clean.length() <= 120 ? clean : clean.substring(0, 120) + "...";
    }
}
