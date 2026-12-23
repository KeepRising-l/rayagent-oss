package cn.ray.agent.service.chat;

import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.config.ThreadPoolConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HTTP SSE 流式输出适配器：集中管理 Nginx 防缓冲响应头、emitter 写锁、静默期注释心跳探活与断连主动取消。
 */
@Slf4j
public final class SseChatEventSink implements ChatEventSink {

    private final SseEmitter emitter;
    private final StreamCancelToken cancelToken;
    private final ThreadPoolConfig.SseHeartbeatExecutor heartbeatExecutor;
    private final long heartbeatMs;
    private final Object emitterLock = new Object();
    private final AtomicReference<ScheduledFuture<?>> heartbeatTaskRef = new AtomicReference<>();

    public SseChatEventSink(SseEmitter emitter,
                            StreamCancelToken cancelToken,
                            ThreadPoolConfig.SseHeartbeatExecutor heartbeatExecutor,
                            long heartbeatMs) {
        this.emitter = emitter;
        this.cancelToken = cancelToken == null ? new StreamCancelToken() : cancelToken;
        this.heartbeatExecutor = heartbeatExecutor;
        this.heartbeatMs = heartbeatMs;
        this.emitter.onCompletion(this.cancelToken::cancel);
        this.emitter.onTimeout(this.cancelToken::cancel);
        this.emitter.onError(err -> this.cancelToken.cancel());
    }

    /**
     * 创建标准 SSE 输出会话：禁用 Nginx X-Accel-Buffering 缓冲并绑定 StreamCancelToken。
     */
    public static SseChatEventSink create(long timeoutMs,
                                          ThreadPoolConfig.SseHeartbeatExecutor heartbeatExecutor,
                                          long heartbeatMs) {
        SseEmitter emitter = new SseEmitter(timeoutMs) {
            @Override
            protected void extendResponse(ServerHttpResponse outputMessage) {
                super.extendResponse(outputMessage);
                outputMessage.getHeaders().set("X-Accel-Buffering", "no");
                outputMessage.getHeaders().setCacheControl("no-cache, no-transform");
            }
        };
        return new SseChatEventSink(emitter, new StreamCancelToken(), heartbeatExecutor, heartbeatMs);
    }

    public SseEmitter emitter() {
        return emitter;
    }

    @Override
    public StreamCancelToken cancelToken() {
        return cancelToken;
    }

    @Override
    public void send(Object payload) {
        if (cancelToken.isCancelled()) {
            return;
        }
        synchronized (emitterLock) {
            if (cancelToken.isCancelled()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().data(payload));
            } catch (Exception clientDisconnected) {
                // 客户端浏览器已主动断开 SSE 连接：立即置位并同步 close() 底层上游流句柄
                cancelToken.cancel();
                completeQuietly();
            }
        }
    }

    @Override
    public void startHeartbeat(long sessionId) {
        if (heartbeatExecutor == null || heartbeatMs <= 0) {
            return;
        }
        ScheduledFuture<?> future = heartbeatExecutor.scheduleAtFixedRate(() -> {
            if (cancelToken.isCancelled()) {
                return;
            }
            synchronized (emitterLock) {
                if (cancelToken.isCancelled()) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (Exception clientDisconnected) {
                    log.debug("[Chat] SSE 心跳写入失败，客户端已断开，立即关闭上游流 sessionId={}", sessionId);
                    cancelToken.cancel();
                    completeQuietly();
                }
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> previous = heartbeatTaskRef.getAndSet(future);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    @Override
    public void complete() {
        ScheduledFuture<?> future = heartbeatTaskRef.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
        synchronized (emitterLock) {
            completeQuietly();
        }
    }

    private void completeQuietly() {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }
}
