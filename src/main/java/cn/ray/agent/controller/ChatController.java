package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.config.ThreadPoolConfig;
import cn.ray.agent.service.chat.ChatService;
import cn.ray.agent.service.chat.SseChatEventSink;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * 核心聊天 SSE 流式入口。
 */
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final ChatService chatService;
    private final ThreadPoolConfig.SseHeartbeatExecutor sseHeartbeatExecutor;

    @Value("${chat.sse-heartbeat-ms:15000}")
    private long sseHeartbeatMs = 15000L;

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody ChatRequest request, HttpServletRequest http) {
        SseChatEventSink sink = SseChatEventSink.create(120_000L, sseHeartbeatExecutor, sseHeartbeatMs);

        if (request == null || request.getMessage() == null || request.getMessage().isBlank()) {
            sink.send(Map.of("error", "提问内容不能为空"));
            sink.complete();
            return sink.emitter();
        }

        long userId = AuthInterceptor.currentUserId(http);
        chatService.streamChat(
                userId,
                request.getSessionId(),
                request.getMode(),
                request.getMessage(),
                request.getScopeTag(),
                request.getSourceChannel(),
                request.getSelectedText(),
                request.getSourceUrl(),
                sink);
        return sink.emitter();
    }

    /**
     * 运行中实时引导：在当前会话仍在流式生成/调用工具时注入纠偏指令。
     */
    @PostMapping("/steer")
    public Result<Map<String, Object>> steer(@RequestBody SteerRequest request, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        if (request == null || request.getMessage() == null || request.getMessage().isBlank()) {
            return Result.fail(400, "引导内容不能为空");
        }
        Long sessionId = parseSessionId(request.getSessionId());
        if (sessionId == null) {
            return Result.success(Map.of("accepted", false));
        }
        boolean accepted = chatService.steerActiveChat(userId, sessionId, request.getMessage().trim());
        return Result.success(Map.of("accepted", accepted));
    }

    private static Long parseSessionId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Data
    public static class SteerRequest {
        private String sessionId;
        private String message;
    }

    @Data
    public static class ChatRequest {
        private String message;
        /** agent（默认，支持 ReAct 联网工具）或 kb（知识库混合检索） */
        private String mode;
        private String sessionId;
        /** 可选：知识库检索标签过滤（如 ALL / redis / jvm） */
        private String scopeTag;
        /** 可选：请求渠道（WEB / EXTENSION） */
        private String sourceChannel;
        /** 可选：浏览器插件划选原文 */
        private String selectedText;
        /** 可选：浏览器当前来源网页 URL */
        private String sourceUrl;
    }
}
