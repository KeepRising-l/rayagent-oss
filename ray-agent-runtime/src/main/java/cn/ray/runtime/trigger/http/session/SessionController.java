package cn.ray.runtime.trigger.http.session;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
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
 * 会话控制器 - 会话列表 / 新建 / 历史消息 / 归档 / 删除
 *
 * <p>userId 一律由 {@code AuthTokenInterceptor} + {@code UserIdEnforcingFilter} 按令牌归位，
 * 客户端传入的 userId 不生效（C 方案鉴权改造）。
 */
@Slf4j
@RestController
@RequestMapping("/api/sessions")
@RequiredArgsConstructor
public class SessionController {

    private final SessionService sessionService;

    @PostMapping("/{id}/messages/{messageId}/quiz")
    public Result<SessionService.QuizSubmission> submitQuiz(@PathVariable Long id, @PathVariable Long messageId,
            @RequestBody QuizRequest body, jakarta.servlet.http.HttpServletRequest http) {
        try {
            if (body.blockId() == null || body.blockId().length() > 90 || body.optionId() == null || body.optionId().length() > 64)
                return Result.fail(400, "题目参数不合法");
            return Result.success(sessionService.submitQuiz(id, AuthAttributes.currentUserId(http, null), messageId, body.blockId(), body.optionId()));
        } catch (IllegalArgumentException e) { return Result.fail(400, e.getMessage()); }
    }
    public record QuizRequest(String blockId, String optionId) {}

    /**
     * 新建会话
     */
    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody CreateRequest req,
                                              jakarta.servlet.http.HttpServletRequest http) {
        SessionEntity s = sessionService.createSession(
                AuthAttributes.currentUserId(http, req.getUserId()),
                req.getMode(),
                req.getScopeTag(),
                req.getTitle());
        return Result.success(toDto(s));
    }

    /**
     * 我的会话列表（含归档，不含删除），按更新时间倒序
     *
     * @param mode 可选，按模式过滤（kb / agent）——会话列表按模式分开用
     */
    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(defaultValue = "1") Long userId,
                                                  @RequestParam(required = false) String mode,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        List<SessionEntity> sessions = (mode == null || mode.isBlank())
                ? sessionService.listSessions(uid)
                : sessionService.listSessionsByMode(uid, mode);
        return Result.success(sessions.stream().map(this::toDto).toList());
    }

    /**
     * 会话详情：前端在聊天页需要知道 applicationType（是否面试会话）
     */
    @GetMapping("/{id}")
    public Result<Map<String, Object>> get(@PathVariable Long id,
                                           @RequestParam(defaultValue = "1") Long userId,
                                           jakarta.servlet.http.HttpServletRequest http) {
        return sessionService.getSession(id, AuthAttributes.currentUserId(http, userId))
                .map(s -> Result.success(toDto(s)))
                .orElseGet(() -> Result.fail(404, "会话不存在"));
    }

    /**
     * 会话历史消息
     */
    @GetMapping("/{id}/messages")
    public Result<List<Map<String, Object>>> messages(@PathVariable Long id,
                                                      @RequestParam(defaultValue = "1") Long userId,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        if (sessionService.getSession(id, uid).isEmpty()) {
            return Result.fail(404, "会话不存在");
        }
        List<Map<String, Object>> list = sessionService.listMessages(id).stream()
                .map(this::msgDto)
                .toList();
        return Result.success(list);
    }

    @PostMapping("/{id}/archive")
    public Result<Boolean> archive(@PathVariable Long id,
                                   @RequestParam(defaultValue = "1") Long userId,
                                   jakarta.servlet.http.HttpServletRequest http) {
        sessionService.archiveSession(id, AuthAttributes.currentUserId(http, userId));
        return Result.success(true);
    }

    @PostMapping("/{id}/unarchive")
    public Result<Boolean> unarchive(@PathVariable Long id,
                                     @RequestParam(defaultValue = "1") Long userId,
                                     jakarta.servlet.http.HttpServletRequest http) {
        sessionService.unarchiveSession(id, AuthAttributes.currentUserId(http, userId));
        return Result.success(true);
    }

    @PatchMapping("/{id}")
    public Result<Map<String, Object>> rename(@PathVariable Long id,
                                              @RequestParam(defaultValue = "1") Long userId,
                                              @RequestBody RenameRequest req,
                                              jakarta.servlet.http.HttpServletRequest http) {
        try {
            return sessionService.renameSession(id, AuthAttributes.currentUserId(http, userId),
                            req == null ? null : req.title())
                    .map(s -> Result.success(toDto(s)))
                    .orElseGet(() -> Result.fail(404, "会话不存在"));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    public record RenameRequest(String title) {}

    @DeleteMapping("/{id}")
    public Result<Boolean> delete(@PathVariable Long id,
                                  @RequestParam(defaultValue = "1") Long userId,
                                  jakarta.servlet.http.HttpServletRequest http) {
        sessionService.deleteSession(id, AuthAttributes.currentUserId(http, userId));
        return Result.success(true);
    }

    private Map<String, Object> toDto(SessionEntity s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("mode", s.getMode());
        m.put("title", s.getTitle());
        m.put("scopeTag", s.getScopeTag());
        m.put("applicationType", s.getApplicationType());
        m.put("status", s.getStatus());
        m.put("createdAt", s.getCreatedAt() == null ? null : s.getCreatedAt().toString());
        m.put("updatedAt", s.getUpdatedAt() == null ? null : s.getUpdatedAt().toString());
        return m;
    }

    private Map<String, Object> msgDto(MessageEntity msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", msg.getId());
        m.put("role", msg.getRole());
        m.put("content", msg.getContent());
        m.put("status", msg.getStatus());
        m.put("citations", msg.getCitationsJson());
        m.put("attachments", msg.getAttachmentsJson());
        m.put("createdAt", msg.getCreatedAt() == null ? null : msg.getCreatedAt().toString());
        return m;
    }

    @lombok.Data
    public static class CreateRequest {
        private Long userId;
        /** kb / agent / interview */
        private String mode;
        /** 检索作用域标签；空 = 全库 */
        private String scopeTag;
        private String title;
    }
}
