package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.service.session.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/sessions")
@RequiredArgsConstructor
public class SessionController {

    private final SessionService sessionService;

    @PostMapping
    public Result<ChatSession> create(@RequestBody CreateSessionRequest req, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(sessionService.createSession(userId, req.getMode(), req.getScopeTag(), req.getTitle()));
    }

    @GetMapping
    public Result<List<ChatSession>> list(@RequestParam(required = false) String mode, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(sessionService.listSessions(userId, mode));
    }

    @GetMapping("/{id}")
    public Result<ChatSession> get(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(sessionService.requireSession(id, userId));
    }

    @GetMapping("/{id}/messages")
    public Result<List<ChatMessageEntity>> messages(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        sessionService.requireSession(id, userId);
        return Result.success(sessionService.listMessages(id));
    }

    @PatchMapping("/{id}")
    public Result<ChatSession> rename(@PathVariable Long id, @RequestBody RenameRequest req, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(sessionService.rename(id, userId, req == null ? null : req.getTitle()));
    }

    @DeleteMapping("/{id}")
    public Result<Boolean> delete(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        sessionService.deleteSession(id, userId);
        return Result.success(true);
    }

    @Data
    public static class CreateSessionRequest {
        private String mode;
        private String scopeTag;
        private String title;
    }

    @Data
    public static class RenameRequest {
        private String title;
    }
}
