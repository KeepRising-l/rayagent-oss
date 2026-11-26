package cn.ray.application.agent.service;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.attachment.ChatAttachmentService;
import cn.ray.application.agent.tool.MemorySaveTool;

import cn.ray.application.agent.lifecycle.ChatRunContext;
import cn.ray.application.agent.context.ConversationHistory;
import cn.ray.application.agent.context.ConversationState;
import cn.ray.application.agent.lifecycle.ChatLatency;
import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.kb.service.rag.KnowledgeQueryContext;
import cn.ray.application.agent.model.LlmOverride;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ExecutionResult;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.service.document.InterviewPrompts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

/** 聊天用例：账户/会话 → 路由与授权准备 → domain 装配和执行 → 应用收尾。 */
@Slf4j
@RequiredArgsConstructor
public class ChatApplicationService {
    private static final String DOCUMENT_SCOPE_PREFIX = "document:";
    private final AgentChatService agents;
    private final KbChatService knowledge;
    private final ChatIntentRouter router;
    private final DocumentReadPort documents;
    private final SessionService sessions;
    private final TagService tags;
    private final AuthService auth;
    private final AgentExecutionService executions;
    private final FinalizeNode finalizer;
    private final Executor executor;
    private final ChatAttachmentService attachments;
    private final cn.ray.application.admin.service.SystemConfigService systemConfigService;
    private final cn.ray.domain.knowledge.service.rag.HybridRetriever hybridRetriever;
    private final cn.ray.domain.knowledge.adapter.port.ChunkRerankPort chunkReranker;
    private final boolean agenticRagEnabled;
    private final int ragCandidateK;
    private final double ragMinScore;

    public ChatApplicationService(AgentChatService agents, KbChatService knowledge, ChatIntentRouter router,
            DocumentReadPort documents, SessionService sessions, TagService tags, AuthService auth,
            AgentExecutionService executions, FinalizeNode finalizer, Executor executor) {
        this(agents, knowledge, router, documents, sessions, tags, auth, executions, finalizer, executor,
                null, null, null, null, false, 12, 0.45);
    }

    public ChatApplicationService(AgentChatService agents, KbChatService knowledge, ChatIntentRouter router,
            DocumentReadPort documents, SessionService sessions, TagService tags, AuthService auth,
            AgentExecutionService executions, FinalizeNode finalizer, Executor executor,
            ChatAttachmentService attachments) {
        this(agents, knowledge, router, documents, sessions, tags, auth, executions, finalizer, executor,
                attachments, null, null, null, false, 12, 0.45);
    }

    public ChatApplicationService(AgentChatService agents, KbChatService knowledge, ChatIntentRouter router,
            DocumentReadPort documents, SessionService sessions, TagService tags, AuthService auth,
            AgentExecutionService executions, FinalizeNode finalizer, Executor executor,
            ChatAttachmentService attachments,
            cn.ray.application.admin.service.SystemConfigService systemConfigService) {
        this(agents, knowledge, router, documents, sessions, tags, auth, executions, finalizer, executor,
                attachments, systemConfigService, null, null, false, 12, 0.45);
    }

    public void start(ChatCommand command, ChatOutput output, ExecutionCancellation cancellation) {
        ChatLatency latency = new ChatLatency();
        if (cancellation.isCancelled()) { output.complete(); return; }
        if (command.message() == null || command.message().isBlank()) { reject(output, "message 不能为空"); return; }
        if (auth.isDisabled(command.userId())) { reject(output, "账号已被禁用"); return; }
        LlmOverride llm = resolveLlm(command.userId());
        if (llm == null) {
            reject(output, "请先在「设置 → 模型服务」完整配置 API URL、Key 与模型名，再开始提问");
            return;
        }
        ChatAttachmentService.Resolved input;
        try {
            input = command.attachmentIds().isEmpty()
                    ? new ChatAttachmentService.Resolved(command.message(), List.of(), List.of())
                    : Objects.requireNonNull(attachments, "附件服务未配置").resolve(command.userId(), command.message(), command.attachmentIds());
        } catch (IllegalArgumentException failure) { reject(output, failure.getMessage()); return; }
        SessionEntity session = resolveSession(command);
        String userText = ChatAttachmentService.userText(command.message(), input.files());
        sessions.ensureTitle(session.getId(), userText);
        MessageEntity current = sessions.saveMessage(session.getId(), command.userId(), "USER", userText, "DONE", null,
                input.files().isEmpty() ? null : ChatAttachmentService.metadata(input.files()), ConversationState.PENDING_MARKER);
        var run = new ChatRunContext(command, session, current == null || current.getId() == null ? Long.MAX_VALUE : current.getId(),
                output, cancellation, finalizer, latency, executions.newControl());
        run.watchCancellation();
        run.publish(new ChatEvent.Session(session.getId()));
        run.publish(new ChatEvent.Request(run.control().requestId()));
        run.publish(new ChatEvent.Status("queued"));
        try { executor.execute(() -> execute(run, llm, input)); }
        catch (RuntimeException failure) { fail(run, failure); }
    }

    private void execute(ChatRunContext run, LlmOverride llm, ChatAttachmentService.Resolved input) {
        try {
            if (run.finished()) return;
            ChatCommand command = run.command();
            // 私有附件直接交给当前用户选择的模型，不把文档正文拿去做联网路由或检索。
            if (!input.files().isEmpty()) {
                run.control().route("DIRECT");
                run.conversationState(ConversationState.plan(run.currentMessageId(), run.session().getScopeTag(),
                        command.message(), ChatIntentRouter.Route.DIRECT, true, null, List.of()));
                run.publish(new ChatEvent.Route("DIRECT", "阅读本次上传的附件"));
                executeAgent(run, llm, ChatIntentRouter.Route.DIRECT, input);
                return;
            }
            // 路由和 RAG 补全共用同一份历史快照，消息 ID 边界排除本轮及更晚的并发问题。
            var history = "auto".equalsIgnoreCase(command.mode()) || "kb".equalsIgnoreCase(command.mode())
                    || ChatIntentRouter.isFollowup(command.message())
                    ? precedingHistory(run) : new ConversationHistory(List.of(), null);
            List<MessageEntity> preceding = history.questions();
            // 保留手动知识库入口的事件顺序；明确记忆写入仍优先于问答模式（仅当记忆工具启用时）。
            boolean manualKnowledge = "kb".equalsIgnoreCase(command.mode())
                    && (router.isMemoryToolDisabled() || MemorySaveTool.requestedContent(command.message()) == null);
            if (!manualKnowledge) run.publish(new ChatEvent.Status("routing"));
            long start = run.latency().elapsedMs();
            var decision = router.route(command.mode(), command.message(), llm, run.cancellation(),
                    preceding.stream().map(MessageEntity::getContent).toList(), history.state());
            run.latency().routingMs(run.latency().elapsedMs() - start);
            if (run.finished()) return;
            run.control().route(decision.route().name());
            run.conversationState(ConversationState.plan(run.currentMessageId(), run.session().getScopeTag(),
                    command.message(), decision.route(), false, history.state(), preceding));
            if (decision.route() == ChatIntentRouter.Route.CLARIFY) {
                run.conversationState(run.conversationState().clarification(decision.reason()));
            }
            log.info("[ChatRouting] requestId={} session={} messageId={} mode={} route={} reason={} precedingCount={}",
                    run.control().requestId(), run.session().getId(), run.currentMessageId(), command.mode(), decision.route(),
                    decision.reason(), preceding.size());
            if (!manualKnowledge || decision.route() == ChatIntentRouter.Route.CLARIFY) {
                run.publish(new ChatEvent.Route(decision.route().name(), decision.reason()));
            }
            if (decision.route() == ChatIntentRouter.Route.CLARIFY) {
                String text = switch (decision.reason()) {
                    case "object_ambiguous" -> "上一轮引用了多份资料，请回复文档标题或“第1份”这样的编号，再继续提问。\n"
                            + java.util.stream.IntStream.range(0, run.conversationState().documents().size())
                            .mapToObj(index -> "第" + (index + 1) + "份 " + run.conversationState().documents().get(index).title())
                            .collect(java.util.stream.Collectors.joining("\n"));
                    case "attachment_scope" -> "你正在追问上一份私人附件，请重新附上需要阅读的文件，或明确提出新的独立问题。";
                    default -> "请先选择本次使用知识库还是联网信息；我不会自动将私人文档内容发送到联网搜索。";
                };
                run.publish(new ChatEvent.Content(text));
                run.finish(new ExecutionResult(ExecutionStatus.COMPLETED, text, List.of(), null, null, null));
            } else if (decision.route() == ChatIntentRouter.Route.KNOWLEDGE) executeKnowledge(run, llm, preceding, history.state());
            else executeAgent(run, llm, decision.route(), input);
        } catch (Exception failure) { fail(run, failure); }
    }

    private void executeAgent(ChatRunContext run, LlmOverride llm, ChatIntentRouter.Route route, ChatAttachmentService.Resolved input) {
        run.publish(new ChatEvent.Status("preparing"));
        run.beginPreparation(executions);
        long start = run.latency().elapsedMs();
        var prepared = agents.prepare(run.command().userId(), run.session().getId(), run.currentMessageId(),
                run.command().message(), route, llm, run.cancellation(), run.command().fastReply());
        run.latency().preparationMs(run.latency().elapsedMs() - start);
        if (!run.beginExecution(prepared)) { prepared.agent().close(); return; }
        run.publish(new ChatEvent.Status("generating"));
        run.latency().generationStarted();
        executions.execute(new ExecutionRequest(prepared.runtime(),
                input.prompt(), prepared.memoryTool() == null, input.images(), null, run.control()),
                run.cancellation(), run::forward, run::finish);
    }

    private void executeKnowledge(ChatRunContext run, LlmOverride llm, List<MessageEntity> preceding, ConversationState previous) {
        run.publish(new ChatEvent.Status("retrieving"));
        run.beginPreparation(executions);
        long start = run.latency().elapsedMs();
        PreparedAgent.Knowledge prepared;
        String retrievalQuery = null;
        String scope = run.session().getScopeTag();
        if (scope != null && scope.startsWith(DOCUMENT_SCOPE_PREFIX)) {
            run.usageMode("interview".equalsIgnoreCase(run.session().getApplicationType()) ? "INTERVIEW" : "KB");
            try {
                var document = documents.read(parseDocumentId(scope), run.command().userId());
                run.conversationState(run.conversationState().document(document.documentId(), document.title()));
                String prompt = "INTERVIEW".equals(run.usageMode())
                        ? (InterviewPrompts.isReportPrompt(run.command().message())
                                ? InterviewPrompts.interviewReport(document.title(), document.content())
                                : InterviewPrompts.interview(document.title(), document.content()))
                        : InterviewPrompts.deepRead(document.title(), document.content());
                prepared = knowledge.prepareDocument(run.command().userId(), prompt, documentHistory(run), llm, run.cancellation());
            } catch (Exception failure) {
                run.finish(new ExecutionResult(ExecutionStatus.FAILED, "", List.of(), null,
                        "读取素材文档失败，请确认该文档已就绪", failure));
                return;
            }
        } else {
            run.usageMode("KB");
            var resolved = KnowledgeQueryContext.resolve(run.command().message(), preceding, previous);
            retrievalQuery = resolved.retrievalQuery();
            if (retrievalQuery == null) {
                String rewritten = knowledge.rewriteIfNeeded(run.command().message(),
                        preceding.stream().map(MessageEntity::getContent).toList(), llm, run.cancellation());
                if (rewritten != null && !rewritten.isBlank() && !rewritten.equals(run.command().message())) {
                    retrievalQuery = rewritten;
                }
            }
            run.control().queryContext(resolved.anchorMessageId(), retrievalQuery != null);
            log.info("[KbQueryContext] session={} messageId={} anchorMessageId={} expanded={}",
                    run.session().getId(), run.currentMessageId(), resolved.anchorMessageId(), retrievalQuery != null);
            var scopeTags = tags.resolveScopeTags(run.command().userId(), scope);
            var target = previous == null ? null : previous.retrievalDocument(run.command().message());
            boolean ragToolEnabled = systemConfigService == null || systemConfigService.isToolEnabled("rag_search");
            if (agenticRagEnabled && hybridRetriever != null && ragToolEnabled && target == null
                    && cn.ray.application.kb.service.rag.AgenticRagPolicy.shouldUseAgenticRag(run.command().message())) {
                var agenticPrepared = agents.prepareAgenticRag(
                        run.command().userId(), run.session().getId(), run.currentMessageId(),
                        run.command().message(), scopeTags, llm, run.cancellation(),
                        hybridRetriever, chunkReranker, documents, ragCandidateK, ragMinScore);
                run.latency().preparationMs(run.latency().elapsedMs() - start);
                if (!run.beginExecution(agenticPrepared)) { agenticPrepared.agent().close(); return; }
                run.publish(new ChatEvent.Status("generating"));
                run.latency().generationStarted();
                executions.execute(new ExecutionRequest(agenticPrepared.runtime(),
                        run.command().message(), true, List.of(), null, run.control()),
                        run.cancellation(), run::forward, run::finish);
                return;
            }
            prepared = knowledge.prepareRag(run.command().userId(), scopeTags, llm, run.cancellation());
            if (target != null) {
                boolean explicitSelection = previous.selectedDocument(run.command().message()) != null;
                var settings = prepared.settings().toBuilder()
                        .retrievalDocumentId(target.id())
                        .retrievalDocumentFallback(!explicitSelection)
                        .build();
                prepared = new PreparedAgent.Knowledge(prepared.type(), prepared.answers(), prepared.userId(),
                        prepared.scopeTags(), settings, prepared.documentPrompt(), prepared.history(), prepared.plugins());
            }
        }
        run.latency().preparationMs(run.latency().elapsedMs() - start);
        if (!run.beginExecution()) return;
        run.latency().generationStarted();
        executions.execute(new ExecutionRequest(prepared, run.command().message(), true, List.of(), retrievalQuery, run.control()),
                run.cancellation(), run::forward, run::finish);
    }

    private ConversationHistory precedingHistory(ChatRunContext run) {
        return ConversationHistory.resolve(sessions.listRecentMessages(run.session().getId(), 16),
                run.command().userId(), run.session().getId(), run.currentMessageId(), run.session().getScopeTag());
    }

    private List<ModelMessage> documentHistory(ChatRunContext run) {
        return sessions.listRecentMessages(run.session().getId(), 20).stream()
                .filter(message -> Objects.equals(message.getUserId(), run.command().userId())
                        && message.getId() != null && message.getId() < run.currentMessageId()
                        && "DONE".equals(message.getStatus()) && message.getContent() != null && !message.getContent().isBlank()
                        && ("USER".equals(message.getRole()) || "ASSISTANT".equals(message.getRole())))
                .map(message -> ModelMessage.builder().role("USER".equals(message.getRole()) ? "user" : "assistant")
                        .content(message.getContent()).build()).toList();
    }

    private SessionEntity resolveSession(ChatCommand command) {
        if (command.sessionId() != null && !command.sessionId().isBlank()) {
            try {
                var found = sessions.getSession(Long.parseLong(command.sessionId()), command.userId());
                if (found.isPresent()) return found.get();
            } catch (NumberFormatException ignored) { log.warn("[Chat] 非数字会话 ID，按新会话处理"); }
        }
        return sessions.createSession(command.userId(), command.mode(), null, null);
    }
    private static Long parseDocumentId(String scope) {
        try { return Long.parseLong(scope.substring(DOCUMENT_SCOPE_PREFIX.length()).trim()); }
        catch (NumberFormatException ignored) { return null; }
    }
    private LlmOverride resolveLlm(Long userId) {
        LlmOverride personal = llmOverride(auth.getLlmConfigRaw(userId));
        if (personal != null) {
            return personal;
        }
        if (systemConfigService != null && systemConfigService.hasConfiguredDefaultLlm()) {
            return new LlmOverride(
                    systemConfigService.getDefaultLlmBaseUrl(),
                    systemConfigService.getDefaultLlmApiKey(),
                    systemConfigService.getDefaultLlmModel());
        }
        return null;
    }

    private static LlmOverride llmOverride(AuthService.LlmConfig raw) {
        if (raw == null || blank(raw.baseUrl()) || blank(raw.apiKey()) || blank(raw.model())) return null;
        return new LlmOverride(raw.baseUrl(), raw.apiKey(), raw.model());
    }
    private static boolean blank(String text) { return text == null || text.isBlank(); }
    private static void reject(ChatOutput output, String message) {
        output.onEvent(new ChatEvent.Error(message));
        output.complete();
    }
    private static void fail(ChatRunContext run, Exception failure) {
        boolean limitTriggered = run.control().stopReason() != null
                || failure instanceof cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded;
        boolean cancelled = run.cancellation().isCancelled() && !limitTriggered;
        if (!cancelled) log.error("[Chat] 处理失败 sessionId={}", run.session().getId(), failure);
        String message = failure instanceof cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded limit ? limit.getMessage()
                : failure instanceof cn.ray.domain.agent.service.react.ContextWindow.BudgetExceededException budget ? budget.getMessage()
                : null;
        run.finish(new ExecutionResult(cancelled ? ExecutionStatus.CANCELLED : ExecutionStatus.FAILED,
                "", List.of(), null, message, failure));
    }
}
