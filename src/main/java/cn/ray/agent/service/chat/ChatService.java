package cn.ray.agent.service.chat;

import cn.ray.agent.common.BizException;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.session.SessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor) {
        this.sessionService = sessionService;
        this.reActAgentService = reActAgentService;
        this.ragChatService = ragChatService;
        this.chatExecutor = chatExecutor;
    }

    public void streamChat(Long userId,
                           String sessionIdStr,
                           String mode,
                           String question,
                           SseEmitter emitter,
                           AtomicBoolean cancelled) {
        // 1. 同步准备会话与用户消息落库（为什么在进异步池前就落库 USER 消息？
        //    第一，参数或越权问题能立刻快速失败；第二，拿到明确的 userMsg.id 作为本轮历史查询上界，并发提问绝不串台）
        ChatSession session = sessionService.getOrCreateSession(userId, sessionIdStr, mode);
        sessionService.ensureTitleFromFirstQuestion(session.getId(), question);
        ChatMessageEntity userMsg = sessionService.saveMessage(
                session.getId(), userId, "USER", question.trim(), "DONE", null);

        sendEvent(emitter, cancelled, Map.of("session_id", session.getId()));
        sendEvent(emitter, cancelled, Map.of("status", "thinking"));

        String effectiveMode = (mode != null && !mode.isBlank()) ? mode : session.getMode();

        // 2. 交给专用线程池异步执行耗时的大模型流式调用，立即释放 Tomcat 容器线程
        try {
            chatExecutor.execute(() -> runAsyncChat(userId, session, userMsg.getId(), effectiveMode, question.trim(), emitter, cancelled));
        } catch (RejectedExecutionException busy) {
            log.warn("[Chat] 聊天线程池已满，拒绝请求 sessionId={}", session.getId());
            sendEvent(emitter, cancelled, Map.of("error", "当前提问人数较多，请稍后再试"));
            completeQuietly(emitter);
        }
    }

    private void runAsyncChat(Long userId,
                              ChatSession session,
                              Long currentUserMsgId,
                              String mode,
                              String question,
                              SseEmitter emitter,
                              AtomicBoolean cancelled) {
        String answerText = "";
        List<LlmMessage.CitationItem> citations = List.of();
        try {
            if ("kb".equalsIgnoreCase(mode)) {
                sendEvent(emitter, cancelled, Map.of("status", "retrieving"));
                RagChatService.RagReply ragReply = ragChatService.answer(
                        userId, session.getId(), currentUserMsgId, session.getScopeTag(), question,
                        delta -> sendEvent(emitter, cancelled, Map.of("content", delta)),
                        cancelled);
                answerText = ragReply.content();
                citations = ragReply.citations();
                if (ragReply.missed()) {
                    sendEvent(emitter, cancelled, Map.of("miss", true));
                }
            } else {
                sendEvent(emitter, cancelled, Map.of("status", "generating"));
                ReActAgentService.AgentReply agentReply = reActAgentService.chat(
                        session.getId(), currentUserMsgId, question,
                        delta -> sendEvent(emitter, cancelled, Map.of("content", delta)),
                        toolName -> sendEvent(emitter, cancelled, Map.of("tool_call", toolName)),
                        cancelled);
                answerText = agentReply.content();
                citations = agentReply.citations();
            }

            // 3. 落库 ASSISTANT 消息：如果用户中途点了“停止生成”，保留已生成的半截内容并标记为 CANCELLED
            if (!answerText.isBlank()) {
                String msgStatus = cancelled.get() ? "CANCELLED" : "DONE";
                String citationsJson = serializeCitations(citations);
                ChatMessageEntity saved = sessionService.saveMessage(
                        session.getId(), userId, "ASSISTANT", answerText, msgStatus, citationsJson);

                if (!cancelled.get()) {
                    if (!citations.isEmpty()) {
                        sendEvent(emitter, cancelled, Map.of("citations", citations));
                    }
                    sendEvent(emitter, cancelled, Map.of("message", Map.of(
                            "id", saved.getId(),
                            "content", saved.getContent()
                    )));
                    sendEvent(emitter, cancelled, Map.of("done", true));
                }
            } else if (!cancelled.get()) {
                sendEvent(emitter, cancelled, Map.of("done", true));
            }
        } catch (BizException e) {
            if (!cancelled.get()) {
                sendEvent(emitter, cancelled, Map.of("error", e.getMessage()));
            }
        } catch (Exception e) {
            if (!cancelled.get()) {
                log.error("[Chat] 异步问答处理异常 sessionId={}", session.getId(), e);
                sendEvent(emitter, cancelled, Map.of("error", "对话处理失败，请稍后重试"));
            }
        } finally {
            completeQuietly(emitter);
        }
    }

    private void sendEvent(SseEmitter emitter, AtomicBoolean cancelled, Object payload) {
        if (cancelled.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().data(payload));
        } catch (Exception clientDisconnected) {
            // 客户端浏览器已主动断开 SSE 连接：立即置位 cancelled，让底层 LlmClient 停止读流
            cancelled.set(true);
            completeQuietly(emitter);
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
