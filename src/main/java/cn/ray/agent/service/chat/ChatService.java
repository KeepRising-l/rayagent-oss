package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmRuntimeContext;
import cn.ray.agent.common.BizException;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentToolContext;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.llm.UserLlmConfigService;
import cn.ray.agent.service.session.SessionService;
import cn.ray.agent.service.wiki.WikiService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 聊天总编排服务（把原先 9 层异步状态机和 FinalizeNode 拍平成一目了然的 3 步直白流程）：
 *
 * 第 1 步（请求线程同步执行）：校验会话 -> 先把用户的提问插入 chat_message 表拿到自增 ID。
 * 第 2 步（投递 chatExecutor 异步线程）：按 mode 分发给 ReActAgentService 或 RagChatService，通过 ChatEventSink 实时推增量事件。
 * 第 3 步（异步收尾）：把生成的完整回复和引用 JSON 存入 chat_message 表 -> 推送 message/done 事件并关闭输出会话。
 */
@Slf4j
@Service
public class ChatService {

    private final SessionService sessionService;
    private final ReActAgentService reActAgentService;
    private final RagChatService ragChatService;
    private final Executor chatExecutor;
    private final MeterRegistry meterRegistry;
    private final WikiService wikiService;
    private UserLlmConfigService userLlmConfigService;
    private ChatSteeringRegistry steeringRegistry;
    private final AtomicInteger activeSseConnections = new AtomicInteger(0);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       MeterRegistry meterRegistry,
                       ObjectProvider<WikiService> wikiServiceProvider,
                       ObjectProvider<UserLlmConfigService> userLlmConfigProvider,
                       ObjectProvider<ChatSteeringRegistry> steeringRegistryProvider) {
        this(sessionService, reActAgentService, ragChatService, chatExecutor, meterRegistry,
                wikiServiceProvider == null ? null : wikiServiceProvider.getIfAvailable());
        this.userLlmConfigService = userLlmConfigProvider == null ? null : userLlmConfigProvider.getIfAvailable();
        this.steeringRegistry = steeringRegistryProvider == null ? null : steeringRegistryProvider.getIfAvailable();
    }

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       Executor chatExecutor,
                       MeterRegistry meterRegistry) {
        this(sessionService, reActAgentService, ragChatService, chatExecutor, meterRegistry, (WikiService) null);
    }

    public ChatService(SessionService sessionService,
                       ReActAgentService reActAgentService,
                       RagChatService ragChatService,
                       Executor chatExecutor,
                       MeterRegistry meterRegistry,
                       WikiService wikiService) {
        this.sessionService = sessionService;
        this.reActAgentService = reActAgentService;
        this.ragChatService = ragChatService;
        this.chatExecutor = chatExecutor;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        this.wikiService = wikiService;
        Gauge.builder("chat.sse.active", activeSseConnections, AtomicInteger::get)
                .description("Current active SSE chat connections")
                .register(this.meterRegistry);
    }

    public void streamChat(Long userId,
                           String sessionIdStr,
                           String mode,
                           String question,
                           ChatEventSink sink) {
        streamChat(userId, sessionIdStr, mode, question, null, "WEB", null, null, sink);
    }

    public void streamChat(Long userId,
                           String sessionIdStr,
                           String mode,
                           String question,
                           String scopeTag,
                           String sourceChannel,
                           String selectedText,
                           String sourceUrl,
                           ChatEventSink sink) {
        String cleanQuestion = question == null ? "" : question.trim();
        String cleanSelected = (selectedText == null || selectedText.isBlank()) ? null : selectedText.trim();
        String cleanUrl = (sourceUrl == null || sourceUrl.isBlank()) ? null : sourceUrl.trim();
        String effectiveChannel = (sourceChannel != null && !sourceChannel.isBlank())
                ? sourceChannel
                : (cleanSelected != null ? "EXTENSION" : "WEB");

        // 1. 同步准备会话与用户消息落库（保持标题干净，不被长划选原文污染；普通 WEB 请求保持 3 参签名兼容单测 Mock）
        ChatSession session = (scopeTag == null && cleanSelected == null && cleanUrl == null
                && "WEB".equalsIgnoreCase(effectiveChannel))
                ? sessionService.getOrCreateSession(userId, sessionIdStr, mode)
                : sessionService.getOrCreateSession(
                        userId, sessionIdStr, mode, scopeTag, effectiveChannel, cleanSelected, cleanUrl);
        sessionService.ensureTitleFromFirstQuestion(session.getId(), cleanQuestion);
        ChatMessageEntity userMsg = sessionService.saveMessage(
                session.getId(), userId, "USER", cleanQuestion, "DONE", null);

        sink.send(Map.of("session_id", session.getId()));
        sink.send(Map.of("status", "thinking"));

        String effectiveMode = (mode != null && !mode.isBlank()) ? mode : session.getMode();
        String effectiveScopeTag = (scopeTag != null && !scopeTag.isBlank()) ? scopeTag.trim() : session.getScopeTag();
        String effectiveSelected = cleanSelected != null ? cleanSelected : session.getSelectedText();
        String effectiveUrl = cleanUrl != null ? cleanUrl : session.getSourceUrl();

        // 2. 交给专用线程池异步执行耗时的大模型流式调用，立即释放 Tomcat 容器线程
        activeSseConnections.incrementAndGet();
        AtomicBoolean sseReleased = new AtomicBoolean(false);
        Runnable releaseSse = () -> {
            if (sseReleased.compareAndSet(false, true)) {
                activeSseConnections.decrementAndGet();
            }
        };
        try {
            chatExecutor.execute(() -> runAsyncChat(
                    userId, session, userMsg.getId(), effectiveMode, effectiveScopeTag,
                    cleanQuestion, effectiveSelected, effectiveUrl, sink, releaseSse));
        } catch (RejectedExecutionException busy) {
            releaseSse.run();
            log.warn("[Chat] 聊天线程池已满，拒绝请求 sessionId={}", session.getId());
            sink.send(Map.of("error", "当前提问人数较多，请稍后再试"));
            sink.complete();
        }
    }

    public boolean steerActiveChat(Long userId, Long sessionId, String message) {
        if (steeringRegistry == null || userId == null || sessionId == null || message == null || message.isBlank()) {
            return false;
        }
        return steeringRegistry.submitSteer(userId, sessionId, message);
    }

    private void runAsyncChat(Long userId,
                              ChatSession session,
                              Long currentUserMsgId,
                              String mode,
                              String scopeTag,
                              String question,
                              String selectedText,
                              String sourceUrl,
                              ChatEventSink sink,
                              Runnable releaseSse) {
        StreamCancelToken token = sink.cancelToken();
        String answerText = "";
        List<LlmMessage.CitationItem> citations = List.of();
        int consumedTokens = 0;
        ChatSteeringRegistry.ActiveRun activeRun = steeringRegistry == null
                ? null
                : steeringRegistry.register(userId, session.getId(), token);
        ChatSteeringRegistry.SteerBridge steerBridge = activeRun == null
                ? null
                : createSteerBridge(userId, session.getId(), activeRun, sink);
        sink.startHeartbeat(session.getId());
        try {
            // 绑定当前用户的 BYOK 模型配置到本线程，整条 ReAct / RAG / 指代改写链路统一生效
            LlmRuntimeContext.set(userLlmConfigService == null ? null : userLlmConfigService.resolveOverride(userId));
            if ("kb".equalsIgnoreCase(mode)) {
                sink.send(Map.of("status", "retrieving"));
                String ragQuestion = buildRagQuestionWithSelection(question, selectedText);
                RagChatService.RagReply ragReply = steerBridge == null
                        ? ragChatService.answer(
                                userId, session.getId(), currentUserMsgId, scopeTag, ragQuestion,
                                delta -> sink.send(Map.of("content", delta)),
                                token)
                        : ragChatService.answer(
                                userId, session.getId(), currentUserMsgId, scopeTag, ragQuestion,
                                delta -> sink.send(Map.of("content", delta)),
                                token,
                                steerBridge);
                answerText = ragReply.content();
                citations = ragReply.citations();
                consumedTokens = ragReply.totalTokens();
                if (!token.isCancelled() && ragReply.wikiHits() != null && !ragReply.wikiHits().isEmpty()) {
                    sink.send(Map.of("wiki_hits", ragReply.wikiHits()));
                }
                if (ragReply.missed()) {
                    sink.send(Map.of("miss", true));
                    if (wikiService != null) {
                        String reason = answerText.contains("没有检索到") ? "ZERO_HIT" : "REFUSAL";
                        wikiService.recordGapQuietly(userId, session.getId(), question, selectedText, reason);
                    }
                }
            } else {
                sink.send(Map.of("status", "generating"));
                // 前台 Agent 回答前静默探测相关个人盲区/Wiki 卡片并推送给前端做联动提醒
                if (wikiService != null && !token.isCancelled()) {
                    List<WikiService.WikiHit> preHits = wikiService.searchRelevantPages(
                            userId, buildRagQuestionWithSelection(question, selectedText), 2);
                    if (!preHits.isEmpty()) {
                        sink.send(Map.of("wiki_hits", preHits));
                    }
                }
                String agentQuestion = buildAgentPromptWithSelection(question, selectedText, sourceUrl);
                AgentToolContext toolContext = new AgentToolContext(userId, session.getId(), scopeTag);
                ReActAgentService.AgentReply agentReply = steerBridge == null
                        ? reActAgentService.chat(
                                session.getId(), currentUserMsgId, agentQuestion,
                                delta -> sink.send(Map.of("content", delta)),
                                toolName -> sink.send(Map.of("tool_call", toolName)),
                                token,
                                toolContext)
                        : reActAgentService.chat(
                                session.getId(), currentUserMsgId, agentQuestion,
                                delta -> sink.send(Map.of("content", delta)),
                                toolName -> sink.send(Map.of("tool_call", toolName)),
                                token,
                                toolContext,
                                steerBridge);
                answerText = agentReply.content();
                citations = agentReply.citations();
                consumedTokens = agentReply.totalTokens();
            }

            if (consumedTokens > 0) {
                String modeTag = "kb".equalsIgnoreCase(mode) ? "kb" : "agent";
                meterRegistry.counter("llm.tokens", "mode", modeTag).increment(consumedTokens);
            }

            // 3. 落库 ASSISTANT 消息：如果用户中途点了“停止生成”，保留已生成的半截内容并标记为 CANCELLED
            if (!answerText.isBlank()) {
                String msgStatus = token.isCancelled() ? "CANCELLED" : "DONE";
                String citationsJson = serializeCitations(citations);
                ChatMessageEntity saved = sessionService.saveMessage(
                        session.getId(), userId, "ASSISTANT", answerText, msgStatus, citationsJson);

                if (!token.isCancelled()) {
                    if (!citations.isEmpty()) {
                        sink.send(Map.of("citations", citations));
                    }
                    sink.send(Map.of("message", Map.of(
                            "id", saved.getId(),
                            "content", saved.getContent()
                    )));
                    sink.send(Map.of("done", true));
                }
            } else if (!token.isCancelled()) {
                log.warn("[Chat] 模型返回空内容 sessionId={} mode={}", session.getId(), mode);
                sink.send(Map.of("error", "模型本次未生成有效正文，请重试或检查模型服务状态"));
                sink.send(Map.of("done", true));
            }
        } catch (BizException e) {
            if (!token.isCancelled()) {
                sink.send(Map.of("error", e.getMessage()));
            }
        } catch (Exception e) {
            if (!token.isCancelled()) {
                log.error("[Chat] 异步问答处理异常 sessionId={}", session.getId(), e);
                sink.send(Map.of("error", "对话处理失败，请稍后重试"));
            }
        } finally {
            if (steeringRegistry != null && activeRun != null) {
                steeringRegistry.unregister(userId, session.getId(), activeRun);
            }
            LlmRuntimeContext.clear();
            sink.complete();
            releaseSse.run();
        }
    }

    private ChatSteeringRegistry.SteerBridge createSteerBridge(Long userId,
                                                               Long sessionId,
                                                               ChatSteeringRegistry.ActiveRun activeRun,
                                                               ChatEventSink sink) {
        return new ChatSteeringRegistry.SteerBridge() {
            @Override
            public ChatSteeringRegistry.StepHandle beginLlmStep() {
                return activeRun.beginLlmStep();
            }

            @Override
            public List<String> consumePendingSteers(String partialAssistantContent,
                                                     List<LlmMessage.CitationItem> currentCitations) {
                List<String> steers = activeRun.drainPending();
                if (steers.isEmpty()) {
                    return List.of();
                }
                boolean split = partialAssistantContent != null && !partialAssistantContent.isBlank();
                Map<String, Object> previousMessage = null;
                if (split) {
                    ChatMessageEntity savedPart = sessionService.saveMessage(
                            sessionId, userId, "ASSISTANT", partialAssistantContent, "DONE",
                            serializeCitations(currentCitations));
                    previousMessage = Map.of(
                            "id", savedPart.getId(),
                            "content", savedPart.getContent());
                }
                List<Map<String, Object>> steerMessages = new ArrayList<>(steers.size());
                for (String steerText : steers) {
                    ChatMessageEntity savedSteer = sessionService.saveMessage(
                            sessionId, userId, "USER", steerText, "DONE", null);
                    steerMessages.add(Map.of(
                            "id", savedSteer.getId(),
                            "content", savedSteer.getContent()));
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("split", split);
                if (previousMessage != null) {
                    payload.put("previousMessage", previousMessage);
                }
                payload.put("steerMessages", steerMessages);
                sink.send(Map.of("steer_applied", payload));
                sink.send(Map.of("status", "steering"));
                log.info("[Chat] 已受理运行中实时引导 sessionId={} split={} count={}", sessionId, split, steers.size());
                return steers;
            }
        };
    }

    static String buildAgentPromptWithSelection(String question, String selectedText, String sourceUrl) {
        if (selectedText == null || selectedText.isBlank()) {
            return question;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("【当前网页划选内容】\n").append(selectedText.trim()).append("\n");
        if (sourceUrl != null && !sourceUrl.isBlank()) {
            sb.append("【来源网页】").append(sourceUrl.trim()).append("\n");
        }
        sb.append("【用户提问】").append(question);
        return sb.toString();
    }

    static String buildRagQuestionWithSelection(String question, String selectedText) {
        if (selectedText == null || selectedText.isBlank()) {
            return question;
        }
        String snippet = selectedText.trim().replaceAll("\\s+", " ");
        if (snippet.length() > 160) {
            snippet = snippet.substring(0, 160);
        }
        return question + "\n（划选上下文：" + snippet + "）";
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
