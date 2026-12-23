package cn.ray.agent.service.chat;

import cn.ray.agent.common.StreamCancelToken;

/**
 * 聊天流式事件输出接缝：隔离 HTTP SSE 传输/加锁/心跳细节与对话业务编排。
 * 生产环境使用 SseChatEventSink，单测环境可直接传入轻量内存收集器。
 */
public interface ChatEventSink {

    StreamCancelToken cancelToken();

    void send(Object payload);

    default void startHeartbeat(long sessionId) {
    }

    void complete();
}
