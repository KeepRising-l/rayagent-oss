package cn.ray.application.kb.service.answer;

import cn.ray.application.agent.model.LlmOverride;
import cn.ray.application.content.MessageContent;
import cn.ray.application.kb.service.rag.QueryRewriteService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ExecutionRequest;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.knowledge.service.answer.KnowledgeCancellation;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CancellationException;

/** 知识库装配输入准备与多轮指代消解改写。旧回答入口同样委托统一执行器，保留调用兼容。 */
public class KbChatService {
    private final AgentArmoryService armory;
    private final String model;
    private final UsageCollector usage;
    private final AgentExecutionService executions;
    private final QueryRewriteService queryRewriter;

    public KbChatService(AgentArmoryService armory, String model, UsageCollector usage, AgentExecutionService executions) {
        this(armory, model, usage, executions, null);
    }

    public KbChatService(AgentArmoryService armory, String model, UsageCollector usage,
                         AgentExecutionService executions, QueryRewriteService queryRewriter) {
        this.armory = armory;
        this.model = model;
        this.usage = usage;
        this.executions = executions;
        this.queryRewriter = queryRewriter;
    }

    public PreparedAgent.Knowledge prepareRag(Long userId, Collection<String> scopeTags,
                                              LlmOverride override, ExecutionCancellation cancellation) {
        return prepare(AgentExecutionType.RAG, userId, scopeTags, null, List.of(), override, cancellation);
    }

    public PreparedAgent.Knowledge prepareDocument(Long userId, String prompt, List<ModelMessage> history,
                                                   LlmOverride override, ExecutionCancellation cancellation) {
        return prepare(AgentExecutionType.DOCUMENT, userId, null, prompt, history, override, cancellation);
    }

    /**
     * 多轮检索指代消解改写：存在上下文历史且改写器可用时改写，否则或失败时回退原问题。
     */
    public String rewriteIfNeeded(String question, List<String> history,
                                  LlmOverride override, ExecutionCancellation cancellation) {
        if (queryRewriter == null || history == null || history.isEmpty()) {
            return question;
        }
        return queryRewriter.rewrite(question, history, override,
                cancellation == null ? CancellationSignal.none() : cancellation);
    }

    public void answer(String question, Long userId, Long sessionId, KbStreamCallback callback) {
        answer(question, userId, sessionId, null, List.of(), callback);
    }
    public void answer(String question, Long userId, Long sessionId, Collection<String> scopes, KbStreamCallback callback) {
        answer(question, userId, sessionId, scopes, List.of(), callback);
    }
    public void answer(String question, Long userId, Long sessionId, Collection<String> scopes,
                       List<String> history, KbStreamCallback callback) {
        answer(question, userId, sessionId, scopes, history, null, callback);
    }
    public void answer(String question, Long userId, Long sessionId, Collection<String> scopes,
                       List<String> history, LlmOverride override, KbStreamCallback callback) {
        answer(question, userId, sessionId, scopes, history, override, new Cancellation(), callback);
    }

    /** 多轮追问存在 history 时自动执行指代消解改写，失败或无历史时退回原问题。 */
    public void answer(String question, Long userId, Long sessionId, Collection<String> scopes,
                       List<String> history, LlmOverride override, Cancellation cancellation, KbStreamCallback callback) {
        var control = executions.newControl();
        var rewriteTokens = new java.util.concurrent.atomic.AtomicReference<cn.ray.domain.agent.model.message.ModelChunk.TokenUsage>();
        cancellation.attachControl(control);
        cancellation.attachUsageListener(rewriteTokens::set);
        var timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        var prepDeadline = executions.armDeadline(control, () -> {
            if (timedOut.compareAndSet(false, true)) {
                control.noteLimit(cn.ray.domain.agent.service.execution.ExecutionControl.Reason.TIME_LIMIT);
                cancellation.cancel();
            }
        });
        try {
            if (cancellation.isCancelled()) return;
            String effectiveQuestion = rewriteIfNeeded(question, history, override, cancellation);
            prepDeadline.cancel(false);
            if (timedOut.get()) {
                throw new cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded(
                        cn.ray.domain.agent.service.execution.ExecutionControl.Reason.TIME_LIMIT);
            }
            execute(effectiveQuestion, prepareRag(userId, scopes, override, cancellation), userId, sessionId,
                    "KB", cancellation, control, rewriteTokens.get(), callback);
        } catch (cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded limit) {
            prepDeadline.cancel(false);
            control.noteLimit(limit.reason());
            control.finish(ExecutionStatus.FAILED);
            recordCombinedUsage(userId, sessionId, "KB", rewriteTokens.get(), null);
            callback.onError(limit.getMessage());
        } catch (CancellationException cancelled) {
            prepDeadline.cancel(false);
            if (timedOut.get()) {
                var limit = new cn.ray.domain.agent.service.execution.ExecutionControl.LimitExceeded(
                        cn.ray.domain.agent.service.execution.ExecutionControl.Reason.TIME_LIMIT);
                control.finish(ExecutionStatus.FAILED);
                recordCombinedUsage(userId, sessionId, "KB", rewriteTokens.get(), null);
                callback.onError(limit.getMessage());
                return;
            }
            if (!cancellation.isCancelled()) throw cancelled;
        }
    }

    public void answerWithSystemPrompt(String question, Long userId, Long sessionId, String systemPrompt,
                                       String usageMode, List<ModelMessage> history, LlmOverride override,
                                       Cancellation cancellation, KbStreamCallback callback) {
        try {
            execute(question, prepareDocument(userId, systemPrompt, history, override, cancellation), userId,
                    sessionId, usageMode, cancellation, null, null, callback);
        } catch (CancellationException cancelled) { if (!cancellation.isCancelled()) throw cancelled; }
    }

    private void execute(String question, PreparedAgent.Knowledge prepared, Long userId, Long sessionId,
                          String mode, Cancellation cancellation,
                          cn.ray.domain.agent.service.execution.ExecutionControl control,
                          cn.ray.domain.agent.model.message.ModelChunk.TokenUsage preUsage,
                          KbStreamCallback callback) {
        var request = control == null
                ? new ExecutionRequest(prepared, question == null ? "" : question, true)
                : new ExecutionRequest(prepared, question == null ? "" : question, true, List.of(), null, control);
        executions.execute(request, cancellation, event -> {
            if (event instanceof ExecutionEvent.Content content) callback.onDelta(content.text());
            else if (event instanceof ExecutionEvent.Citations refs) callback.onCitations(refs.values());
            else if (event instanceof ExecutionEvent.Miss) callback.onMiss();
        }, result -> {
            recordCombinedUsage(userId, sessionId, mode, preUsage, result.usage());
            if (result.status() == ExecutionStatus.COMPLETED) callback.onComplete();
            else if (result.status() == ExecutionStatus.FAILED) callback.onError(result.error() == null
                    ? "知识库问答暂时失败，请稍后重试或检查模型服务配置" : result.error());
        });
    }

    private void recordCombinedUsage(Long userId, Long sessionId, String mode,
                                     cn.ray.domain.agent.model.message.ModelChunk.TokenUsage first,
                                     cn.ray.domain.agent.model.message.ModelChunk.TokenUsage second) {
        if (usage == null || (first == null && second == null)) return;
        int prompt = (first == null ? 0 : first.getPromptTokens()) + (second == null ? 0 : second.getPromptTokens());
        int completion = (first == null ? 0 : first.getCompletionTokens()) + (second == null ? 0 : second.getCompletionTokens());
        int total = (first == null ? 0 : first.getTotalTokens()) + (second == null ? 0 : second.getTotalTokens());
        usage.record(userId, sessionId, mode, prompt, completion, total);
    }

    private PreparedAgent.Knowledge prepare(AgentExecutionType type, Long userId, Collection<String> scopeTags,
                                            String documentPrompt, List<ModelMessage> history,
                                            LlmOverride override, ExecutionCancellation cancellation) {
        ModelConfig settings = ModelConfig.builder().model(override == null ? model : override.modelOrDefault(model))
                .baseUrl(override == null ? null : override.baseUrl()).apiKey(override == null ? null : override.apiKey()).build();
        return (PreparedAgent.Knowledge) armory.assemble(ArmoryRequest.builder().type(type).userId(userId)
                .modelSettings(settings).outputInstructions(MessageContent.PROMPT).scopeTags(scopeTags)
                .documentPrompt(documentPrompt).documentHistory(history == null ? List.of() : history)
                .cancellation(cancellation).build());
    }

    public static final class Cancellation extends KnowledgeCancellation {}
    public interface KbStreamCallback {
        void onDelta(String content);
        void onCitations(List<CitationAssembler.Citation> citations);
        default void onMiss() {}
        void onComplete();
        default void onError(String message) { onComplete(); }
    }
}
