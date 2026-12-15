package cn.ray.agent.service.chat;

import cn.ray.agent.common.BizException;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.config.ThreadPoolConfig;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentToolContext;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.session.SessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 聊天总编排服务（把原先 9 层异步状态机和 FinalizeNode 拍平成一目了然的 3 步直白流程）：
 *
 * 第 1 步（请求线程同步执行）：校验会话 -> 先把用户的提问插入 chat_message 表拿到自增 ID。
 * 第 2 步（投递 chatExecutor 异步线程）：按 mode 分发给 ReActAgentService 或 RagChatService，实时往 SseEmitter 推增量文本。
 * 第 3 步（异步收尾）：把生成的完整回复和引用 JSON 存入 chat_message 表 -> 推送 message/done 事件并关闭 SseEmitter。
 */
@Slf4j
@Service
public class ChatService {

    private final SessionService sessionService;
    private final ReActAgentService reActAgentService;
    private final RagChatService ragChatService;
    private final Executor chatExecutor;
    private final ThreadPoolConfig.SseHeartbeatExecutor sseHeartbeatExecutor;
    private final RateLimitService rateLimitService;
    private final MeterRegistry meterRegistry;
    private final AtomicInteger activeSseConnections = new AtomicInteger(0);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${chat.sse-heartbeat-ms:15000}")
    private long sseHeartbeatMs = 15000L;

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor) {
        this(sessionService, reActAgentService, ragChatService, chatExecutor, null, null, null);
    }

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ThreadPoolConfig.SseHeartbeatExecutor sseHeartbeatExecutor) {
        this(sessionService, reActAgentService, ragChatService, chatExecutor, sseHeartbeatExecutor, null, null);
    }

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ThreadPoolConfig.SseHeartbeatExecutor sseHeartbeatExecutor,
                       RateLimitService rateLimitService) {
        this(sessionService, reActAgentService, ragChatService, chatExecutor, sseHeartbeatExecutor, rateLimitService, null);
    }

    @Autowired
    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ThreadPoolConfig.SseHeartbeatExecutor sseHeartbeatExecutor,
                       RateLimitService rateLimitService,
                       MeterRegistry meterRegistry) {
        this.sessionService = sessionService;
        this.reActAgentService = reActAgentService;
        this.ragChatService = ragChatService;
        this.chatExecutor = chatExecutor;
        this.sseHeartbeatExecutor = sseHeartbeatExecutor;
        this.rateLimitService = rateLimitService;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        Gauge.builder("chat.sse.active", activeSseConnections, AtomicInteger::get)
                .description("Current active SSE chat connections")
                .register(this.meterRegistry);
    }

    public void streamChat(Long userId,
                           String sessionIdStr,
                           String mode,
                           String question,
                           SseEmitter emitter,
                           AtomicBoolean cancelled) {
        streamChat(userId, sessionIdStr, mode, question, emitter, new StreamCancelToken(cancelled));
    }

    public void streamChat(Long userId,
                           String sessionIdStr,
                           String mode,
                           String question,
                           SseEmitter emitter,
                           StreamCancelToken cancelToken) {
        StreamCancelToken token = cancelToken == null ? new StreamCancelToken() : cancelToken;
        Object emitterLock = new Object();

        // 0. Redis Lua 原子滑动窗口 + 日额度 Token 前置拦截：在写入会话与提交线程池前快速拒绝限流请求
        if (rateLimitService != null) {
            try {
                rateLimitService.checkAndAcquire(userId);
            } catch (BizException rateLimited) {
                sendEvent(emitter, emitterLock, token, Map.of("error", rateLimited.getMessage()));
                synchronized (emitterLock) {
                    completeQuietly(emitter);
                }
                return;
            }
        }

        // 1. 同步准备会话与用户消息落库（为什么在进异步池前就落库 USER 消息？
        //    第一，参数或越权问题能立刻快速失败；第二，拿到明确的 userMsg.id 作为本轮历史查询上界，并发提问绝不串台）
        ChatSession session = sessionService.getOrCreateSession(userId, sessionIdStr, mode);
        sessionService.ensureTitleFromFirstQuestion(session.getId(), question);
        ChatMessageEntity userMsg = sessionService.saveMessage(
                session.getId(), userId, "USER", question.trim(), "DONE", null);

        sendEvent(emitter, emitterLock, token, Map.of("session_id", session.getId()));
        sendEvent(emitter, emitterLock, token, Map.of("status", "thinking"));

        String effectiveMode = (mode != null && !mode.isBlank()) ? mode : session.getMode();

        // 2. 交给专用线程池异步执行耗时的大模型流式调用，立即释放 Tomcat 容器线程
        activeSseConnections.incrementAndGet();
        AtomicBoolean sseReleased = new AtomicBoolean(false);
        Runnable releaseSse = () -> {
            if (sseReleased.compareAndSet(false, true)) {
                activeSseConnections.decrementAndGet();
            }
        };
        try {
            chatExecutor.execute(() -> runAsyncChat(userId, session, userMsg.getId(), effectiveMode, question.trim(), emitter, emitterLock, token, releaseSse));
        } catch (RejectedExecutionException busy) {
            releaseSse.run();
            log.warn("[Chat] 聊天线程池已满，拒绝请求 sessionId={}", session.getId());
            sendEvent(emitter, emitterLock, token, Map.of("error", "当前提问人数较多，请稍后再试"));
            synchronized (emitterLock) {
                completeQuietly(emitter);
            }
        }
    }

    private void runAsyncChat(Long userId,
                              ChatSession session,
                              Long currentUserMsgId,
                              String mode,
                              String question,
                              SseEmitter emitter,
                              Object emitterLock,
                              StreamCancelToken token,
                              Runnable releaseSse) {
        String answerText = "";
        List<LlmMessage.CitationItem> citations = List.of();
        int consumedTokens = 0;
        ScheduledFuture<?> heartbeatTask = startHeartbeat(session.getId(), emitter, emitterLock, token);
        try {
            if ("kb".equalsIgnoreCase(mode)) {
                sendEvent(emitter, emitterLock, token, Map.of("status", "retrieving"));
                RagChatService.RagReply ragReply = ragChatService.answer(
                        userId, session.getId(), currentUserMsgId, session.getScopeTag(), question,
                        delta -> sendEvent(emitter, emitterLock, token, Map.of("content", delta)),
                        token);
                answerText = ragReply.content();
                citations = ragReply.citations();
                consumedTokens = ragReply.totalTokens();
                if (ragReply.missed()) {
                    sendEvent(emitter, emitterLock, token, Map.of("miss", true));
                }
            } else {
                sendEvent(emitter, emitterLock, token, Map.of("status", "generating"));
                AgentToolContext toolContext = new AgentToolContext(userId, session.getId(), session.getScopeTag());
                ReActAgentService.AgentReply agentReply = reActAgentService.chat(
                        session.getId(), currentUserMsgId, question,
                        delta -> sendEvent(emitter, emitterLock, token, Map.of("content", delta)),
                        toolName -> sendEvent(emitter, emitterLock, token, Map.of("tool_call", toolName)),
                        token,
                        toolContext);
                answerText = agentReply.content();
                citations = agentReply.citations();
                consumedTokens = agentReply.totalTokens();
            }

            if (consumedTokens > 0) {
                String modeTag = "kb".equalsIgnoreCase(mode) ? "kb" : "agent";
                meterRegistry.counter("llm.tokens", "mode", modeTag).increment(consumedTokens);
                if (rateLimitService != null) {
                    rateLimitService.recordTokenUsage(userId, consumedTokens);
                }
            }

            // 3. 落库 ASSISTANT 消息：如果用户中途点了“停止生成”，保留已生成的半截内容并标记为 CANCELLED
            if (!answerText.isBlank()) {
                String msgStatus = token.isCancelled() ? "CANCELLED" : "DONE";
                String citationsJson = serializeCitations(citations);
                ChatMessageEntity saved = sessionService.saveMessage(
                        session.getId(), userId, "ASSISTANT", answerText, msgStatus, citationsJson);

                if (!token.isCancelled()) {
                    if (!citations.isEmpty()) {
                        sendEvent(emitter, emitterLock, token, Map.of("citations", citations));
                    }
                    sendEvent(emitter, emitterLock, token, Map.of("message", Map.of(
                            "id", saved.getId(),
                            "content", saved.getContent()
                    )));
                    sendEvent(emitter, emitterLock, token, Map.of("done", true));
                }
            } else if (!token.isCancelled()) {
                sendEvent(emitter, emitterLock, token, Map.of("done", true));
            }
        } catch (BizException e) {
            if (!token.isCancelled()) {
                sendEvent(emitter, emitterLock, token, Map.of("error", e.getMessage()));
            }
        } catch (Exception e) {
            if (!token.isCancelled()) {
                log.error("[Chat] 异步问答处理异常 sessionId={}", session.getId(), e);
                sendEvent(emitter, emitterLock, token, Map.of("error", "对话处理失败，请稍后重试"));
            }
        } finally {
            if (heartbeatTask != null) {
                heartbeatTask.cancel(false);
            }
            synchronized (emitterLock) {
                completeQuietly(emitter);
            }
            releaseSse.run();
        }
    }

    private ScheduledFuture<?> startHeartbeat(Long sessionId,
                                             SseEmitter emitter,
                                             Object emitterLock,
                                             StreamCancelToken token) {
        if (sseHeartbeatExecutor == null || sseHeartbeatMs <= 0) {
            return null;
        }
        return sseHeartbeatExecutor.scheduleAtFixedRate(() -> {
            if (token.isCancelled()) {
                return;
            }
            synchronized (emitterLock) {
                if (token.isCancelled()) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (Exception clientDisconnected) {
                    log.debug("[Chat] SSE 心跳写入失败，客户端已断开，立即关闭上游流 sessionId={}", sessionId);
                    token.cancel();
                    completeQuietly(emitter);
                }
            }
        }, sseHeartbeatMs, sseHeartbeatMs, TimeUnit.MILLISECONDS);
    }

    private void sendEvent(SseEmitter emitter, Object emitterLock, StreamCancelToken token, Object payload) {
        if (token.isCancelled()) {
            return;
        }
        synchronized (emitterLock) {
            if (token.isCancelled()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().data(payload));
            } catch (Exception clientDisconnected) {
                // 客户端浏览器已主动断开 SSE 连接：立即置位并同步 close() 底层上游流句柄
                token.cancel();
                completeQuietly(emitter);
            }
        }
    }

    private void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }

    private String serializeCitations(List<LlmMessage.CitationItem> citations) {
        if (citations == null || citations.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (Exception e) {
            log.warn("[Chat] 引用序列化失败", e);
            return null;
        }
    }
}
