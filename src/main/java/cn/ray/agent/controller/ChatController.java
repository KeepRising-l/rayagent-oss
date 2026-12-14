package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.StreamCancelToken;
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

        // StreamCancelToken 串联 SSE 连接状态与底层 HttpClient 流句柄，断连/超时触发时毫秒级主动 close() 上游流
        StreamCancelToken cancelToken = new StreamCancelToken();
        emitter.onCompletion(cancelToken::cancel);
        emitter.onTimeout(cancelToken::cancel);
        emitter.onError(err -> cancelToken.cancel());

        if (request == null || request.getMessage() == null || request.getMessage().isBlank()) {
            try {
                emitter.send(SseEmitter.event().data(Map.of("error", "提问内容不能为空")));
            } catch (Exception ignored) {
            }
            emitter.complete();
            return emitter;
        }

        long userId = AuthInterceptor.currentUserId(http);
        chatService.streamChat(userId, request.getSessionId(), request.getMode(), request.getMessage(), emitter, cancelToken);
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
