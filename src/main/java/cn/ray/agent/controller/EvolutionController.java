package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.DailyReviewReportEntity;
import cn.ray.agent.entity.EvolutionTaskEntity;
import cn.ray.agent.service.evolution.EvolutionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 后台异步复盘、Wiki 进化任务调度与每日复盘日报接口。
 */
@RestController
@RequiredArgsConstructor
public class EvolutionController {

    private final EvolutionService evolutionService;

    @PostMapping("/api/evolution/review/trigger")
    public Result<EvolutionTaskEntity> triggerReview(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.triggerSessionReview(userId, "MANUAL"));
    }

    @PostMapping("/api/evolution/lint/trigger")
    public Result<EvolutionTaskEntity> triggerLint(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.triggerWikiLint(userId, "MANUAL"));
    }

    @GetMapping("/api/evolution/tasks")
    public Result<List<EvolutionTaskEntity>> listTasks(@RequestParam(defaultValue = "20") int limit,
                                                       HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.listTasks(userId, limit));
    }

    @GetMapping("/api/evolution/tasks/{id}")
    public Result<EvolutionTaskEntity> getTask(@PathVariable String id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.requireTask(userId, id));
    }

    @GetMapping("/api/evolution/budget")
    public Result<Map<String, Object>> budget(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.getBudgetStatus(userId));
    }

    @GetMapping("/api/reports/daily")
    public Result<DailyReviewReportEntity> getDailyReport(@RequestParam(required = false) String date,
                                                          HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        LocalDate parsed = (date == null || date.isBlank()) ? LocalDate.now() : LocalDate.parse(date.trim());
        return Result.success(evolutionService.getDailyReport(userId, parsed));
    }

    @GetMapping("/api/reports/recent")
    public Result<List<DailyReviewReportEntity>> listRecentReports(@RequestParam(defaultValue = "14") int limit,
                                                                   HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(evolutionService.listRecentReports(userId, limit));
    }
}
