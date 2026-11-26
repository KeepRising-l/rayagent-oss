package cn.ray.application.agent.port;

import cn.ray.application.agent.model.ChatEvent;

/** 可由 SSE 等入口适配；断开连接通过独立的取消源通知运行方。 */
public interface ChatOutput {
    void onEvent(ChatEvent event);
    void complete();
}
