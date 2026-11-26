package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.runtime.trigger.http.chat.sse.SseChatOutput;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** HTTP/SSE 入口；会话、路由、Agent 执行和消息保存由应用用例协调。 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {
    private final ChatApplicationService chats;

    public ChatController(ChatApplicationService chats) {
        this.chats = chats;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody ChatRequest request, jakarta.servlet.http.HttpServletRequest http) {
        SseEmitter emitter = new SseEmitter(120000L) {
            @Override protected void extendResponse(org.springframework.http.server.ServerHttpResponse response) {
                super.extendResponse(response);
                response.getHeaders().set("X-Accel-Buffering", "no");
                response.getHeaders().setCacheControl("no-cache, no-transform");
            }
        };
        ExecutionCancellation cancellation = new ExecutionCancellation();
        var output = new SseChatOutput(emitter, cancellation);
        emitter.onCompletion(cancellation::cancel);
        emitter.onTimeout(cancellation::cancel);
        emitter.onError(error -> cancellation.cancel());
        if (request.getMessage() == null || request.getMessage().isBlank()) {
            output.onEvent(new cn.ray.application.agent.model.ChatEvent.Error("message 不能为空"));
            output.complete();
            return emitter;
        }
        long userId = AuthAttributes.currentUserId(http, request.getUserId());
        var command = new ChatCommand(userId, request.getMessage(), request.getMode(), request.getSessionId(), request.isFastReply(), request.getAttachmentIds());
        chats.start(command, output, cancellation);
        return emitter;
    }

    @lombok.Data
    public static class ChatRequest {
        private String message;
        private String mode;
        private String sessionId;
        /** 默认快速直答；工具权限和知识库能力不受此开关影响。 */
        private boolean fastReply = true;
        private Long userId;
        private java.util.List<String> attachmentIds;
    }
}
