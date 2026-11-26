package cn.ray.runtime.trigger.http.usage;

import cn.ray.application.usage.port.UsageRepository;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 管理端用量看板（REQ-V2 §5.5 / F-23）
 *
 * <p>只读统计：按日聚合、按用户排行、汇总（token + 问答次数 + 活跃用户）。
 * <p>鉴权：{@code /api/admin/**} 由 AuthTokenInterceptor 强制 ADMIN 角色
 * （非 ADMIN 一律 403），下方「MVP 未接鉴权」的说法已过时（2026-10-04 回填）。
 */
@RestController
@RequestMapping("/api/admin/usage")
@RequiredArgsConstructor
public class AdminUsageController {

    private final UsageRepository usageRepository;

    /**
     * 平台汇总：总 token、问答次数、活跃用户数
     *
     * @param days 自然日统计窗口（默认 7，1 表示今天，允许 1~90）
     */
    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestParam(defaultValue = "7") int days) {
        return Result.success(usageRepository.summary(normalizeDays(days)));
    }

    /**
     * 按日聚合
     */
    @GetMapping("/daily")
    public Result<List<Map<String, Object>>> daily(@RequestParam(defaultValue = "7") int days) {
        return Result.success(usageRepository.dailyAggregate(normalizeDays(days)));
    }

    /**
     * 按用户排行
     */
    @GetMapping("/by-user")
    public Result<List<Map<String, Object>>> byUser(@RequestParam(defaultValue = "7") int days) {
        return Result.success(usageRepository.byUser(normalizeDays(days)));
    }

    /**
     * 统计窗口：默认 7 天，允许 1~90 天（前端提供今天、7/14/30 天）
     *
     * <p>原来只认 7 与 30，导致前端选「近 14 天」时静默返回 7 天数据；
     * 现在按区间收敛，非法值回落到 7，避免"选了半天不生效"的隐性错误。
     */
    private int normalizeDays(int days) {
        if (days <= 0) {
            return 7;
        }
        return Math.min(days, 90);
    }
}
