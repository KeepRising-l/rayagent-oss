package cn.ray.runtime.trigger.http.interview;

import cn.ray.application.interview.service.InterviewService;
import cn.ray.application.interview.model.InterviewEntity;
import cn.ray.application.session.service.SessionService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模拟面试接口（F-26/27/36/45）
 */
@Slf4j
@RestController
@RequestMapping("/api/interviews")
@RequiredArgsConstructor
public class InterviewController {

    private final InterviewService interviewService;
    private final SessionService sessionService;

    /**
     * 发起面试（若已有进行中则 409，F-36）
     *
     * <p>面试不再是独立模式：这里建一条 <b>KB 模式</b>的会话，把检索作用域锁定到素材文档
     * （{@code scope_tag = document:{id}}），并标记 {@code application_type = interview}。
     * 对话走 KB 模式的单文档全文管线（不走检索），前端在聊天页据 applicationType 显示面试横幅。
     */
    @PostMapping("/start")
    public Result<Map<String, Object>> start(@RequestBody StartRequest req,
                                             jakarta.servlet.http.HttpServletRequest http) {
        long userId = AuthAttributes.currentUserId(http, req.getUserId());
        var inProgress = interviewService.findInProgress(userId);
        if (inProgress.isPresent()) {
            InterviewEntity ongoing = inProgress.get();
            if (ongoing.getSessionId() == null || sessionService.getSession(ongoing.getSessionId(), userId).isEmpty()) {
                log.info("[Interview] 进行中面试 id={} 关联会话 sessionId={} 已删除，自动收口后放行新建",
                        ongoing.getId(), ongoing.getSessionId());
                interviewService.complete(ongoing.getId(), userId, "");
            } else {
                return Result.fail(409, "您当前存在正在进行的面试，请先结束当前面试后再新建");
            }
        }

        Long sessionId = req.getSessionId();
        if (sessionId == null) {
            // 新建面试才需要素材文档 —— 传了 sessionId 时是复用已有会话，不要求再传
            if (req.getDocumentId() == null) {
                return Result.fail(400, "请先选择一篇文档作为面试素材");
            }
            String title = req.getDocumentTitle() == null || req.getDocumentTitle().isBlank()
                    ? "模拟面试"
                    : "模拟面试 · " + req.getDocumentTitle();
            sessionId = sessionService.createSession(
                    userId, "kb", "document:" + req.getDocumentId(), title).getId();
            sessionService.setApplicationType(sessionId, "interview");
        } else if (sessionService.getSession(sessionId, userId).isEmpty()) {
            return Result.fail(404, "面试会话不存在或无权访问");
        }

        InterviewEntity e = interviewService.start(userId, sessionId,
                req.getDocumentId(), req.getDocumentTitle());
        return Result.success(toDto(e));
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(defaultValue = "1") Long userId,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        List<InterviewEntity> entities = interviewService.list(uid).stream()
                .map(e -> {
                    if ("IN_PROGRESS".equalsIgnoreCase(e.getStatus())
                            && (e.getSessionId() == null || sessionService.getSession(e.getSessionId(), uid).isEmpty())) {
                        return interviewService.complete(e.getId(), uid, "");
                    }
                    return e;
                })
                .toList();
        return Result.success(entities.stream().map(this::toDto).toList());
    }

    @GetMapping("/{id}")
    public Result<Map<String, Object>> get(@PathVariable Long id,
                                           @RequestParam(defaultValue = "1") Long userId,
                                           jakarta.servlet.http.HttpServletRequest http) {
        return interviewService.get(id, AuthAttributes.currentUserId(http, userId))
                .map(e -> Result.success(toDto(e)))
                .orElseGet(() -> Result.fail(404, "面试不存在"));
    }

    /**
     * 结束面试并写报告
     */
    @PostMapping("/{id}/complete")
    public Result<Map<String, Object>> complete(@PathVariable Long id,
                                                @RequestParam(defaultValue = "1") Long userId,
                                                @RequestBody Map<String, String> body,
                                                jakarta.servlet.http.HttpServletRequest http) {
        try {
            InterviewEntity e = interviewService.complete(id, AuthAttributes.currentUserId(http, userId),
                    body.get("report"));
            return Result.success(toDto(e));
        } catch (IllegalArgumentException e) {
            return Result.fail(404, e.getMessage());
        }
    }

    /**
     * 重新生成报告（F-45）
     */
    @PostMapping("/{id}/report")
    public Result<Map<String, Object>> updateReport(@PathVariable Long id,
                                                    @RequestParam(defaultValue = "1") Long userId,
                                                    @RequestBody Map<String, String> body,
                                                    jakarta.servlet.http.HttpServletRequest http) {
        try {
            InterviewEntity e = interviewService.updateReport(id, AuthAttributes.currentUserId(http, userId),
                    body.get("report"));
            return Result.success(toDto(e));
        } catch (IllegalArgumentException e) {
            return Result.fail(404, e.getMessage());
        }
    }

    /**
     * 删除历史面试记录
     */
    @DeleteMapping("/{id}")
    public Result<Map<String, Object>> delete(@PathVariable Long id,
                                              @RequestParam(defaultValue = "1") Long userId,
                                              jakarta.servlet.http.HttpServletRequest http) {
        try {
            boolean deleted = interviewService.delete(id, AuthAttributes.currentUserId(http, userId));
            return Result.success(Map.of("id", id, "deleted", deleted));
        } catch (IllegalArgumentException e) {
            return Result.fail(404, e.getMessage());
        }
    }

    private Map<String, Object> toDto(InterviewEntity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("sessionId", e.getSessionId());
        m.put("documentId", e.getDocumentId());
        m.put("documentTitle", e.getDocumentTitle());
        m.put("status", e.getStatus());
        m.put("reportStatus", e.getReportStatus());
        m.put("report", e.getReport());
        m.put("createdAt", e.getCreatedAt() == null ? null : e.getCreatedAt().toString());
        m.put("finishedAt", e.getFinishedAt() == null ? null : e.getFinishedAt().toString());
        return m;
    }

    @lombok.Data
    public static class StartRequest {
        private Long userId;
        private Long sessionId;
        private Long documentId;
        private String documentTitle;
    }
}
