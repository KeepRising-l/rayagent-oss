package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.service.chat.ChatService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 核心聊天 SSE 流式入口。
 */
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final ChatService chatService;

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody ChatRequest request, HttpServletRequest http) {
        // 为什么要关掉 X-Accel-Buffering？
        // 如果上线后前面挂了 Nginx，Nginx 默认会把后端吐出的小数据包攒够一整块缓冲区再发给浏览器，
        // 导致前端打字机效果失效（卡十几秒后突然整段蹦出来）。加上该响应头即可强制逐块实时透传。
        SseEmitter emitter = new SseEmitter(120_000L) {
            @Override
            protected void extendResponse(ServerHttpResponse outputMessage) {
                super.extendResponse(outputMessage);
                outputMessage.getHeaders().set("X-Accel-Buffering", "no");
                outputMessage.getHeaders().setCacheControl("no-cache, no-transform");
            }
        };

        // 用一个最基础的 AtomicBoolean 贯穿整条链路：前端断开、超时、报错全部第一时间置 true
        AtomicBoolean cancelled = new AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        emitter.onError(err -> cancelled.set(true));

        if (request == null || request.getMessage() == null || request.getMessage().isBlank()) {
            try {
                emitter.send(SseEmitter.event().data(Map.of("error", "提问内容不能为空")));
            } catch (Exception ignored) {
            }
            emitter.complete();
            return emitter;
        }

        long userId = AuthInterceptor.currentUserId(http);
        chatService.streamChat(userId, request.getSessionId(), request.getMode(), request.getMessage(), emitter, cancelled);
        return emitter;
    }

    @Data
    public static class ChatRequest {
        private String message;
        /** agent（默认，支持 ReAct 联网工具）或 kb（知识库混合检索） */
        private String mode;
        private String sessionId;
    }
}
