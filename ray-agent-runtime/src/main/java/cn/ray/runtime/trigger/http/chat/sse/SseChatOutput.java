package cn.ray.runtime.trigger.http.chat.sse;

import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** 只负责现有事件字段的 SSE 编码；发送失败立即取消底层执行。 */
public final class SseChatOutput implements ChatOutput {
    private final SseEmitter emitter;
    private final ExecutionCancellation cancellation;
    private final AtomicBoolean closed = new AtomicBoolean();
    public SseChatOutput(SseEmitter emitter, ExecutionCancellation cancellation) {
        this.emitter = emitter;
        this.cancellation = cancellation;
    }
    @Override public void onEvent(ChatEvent event) {
        if (closed.get()) return;
        Object payload;
        if (event instanceof ChatEvent.Session session) payload = Map.of("session_id", session.id());
        else if (event instanceof ChatEvent.Request request) payload = Map.of("request_id", request.id());
        else if (event instanceof ChatEvent.UserMessage message) payload = Map.of("user_message", Map.of("id",message.id(),"content",message.content(),"attachments",message.attachments()));
        else if (event instanceof ChatEvent.Status status) payload = Map.of("status", status.value());
        else if (event instanceof ChatEvent.Route route) payload = Map.of("route", route.route(), "reason", route.reason());
        else if (event instanceof ChatEvent.Content content) payload = Map.of("content", content.text());
        else if (event instanceof ChatEvent.ToolCall call) payload = Map.of("tool_call", call.name());
        else if (event instanceof ChatEvent.Citations refs) payload = Map.of("citations", refs.values());
        else if (event instanceof ChatEvent.Miss) payload = Map.of("miss", true);
        else if (event instanceof ChatEvent.Message message) payload = Map.of("message", Map.of("id", message.id(), "content", message.content()));
        else if (event instanceof ChatEvent.ExecutionSummary summary) payload = Map.of("execution", summary.toMap());
        else if (event instanceof ChatEvent.Metrics metrics) payload = Map.of("metrics", metrics.values());
        else if (event instanceof ChatEvent.Error error) payload = Map.of("error", error.message());
        else payload = Map.of("done", true);
        try {
            String id = event instanceof ChatEvent.ToolCall ? "tool-" + System.currentTimeMillis()
                    : event instanceof ChatEvent.Error ? "error" : String.valueOf(System.currentTimeMillis());
            emitter.send(SseEmitter.event().data(payload).id(id));
        } catch (Exception failure) {
            // 连接已断：先冻结执行，再尽力关闭传输；关闭本身也可能失败，不能让它冒到上层。
            if (closed.compareAndSet(false, true)) {
                cancellation.cancel();
                completeQuietly();
            } else cancellation.cancel();
        }
    }
    @Override public void complete() { if (closed.compareAndSet(false, true)) completeQuietly(); }

    private void completeQuietly() {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // 响应已不可写，交给容器回收；这里再抛只会污染日志
        }
    }
}
