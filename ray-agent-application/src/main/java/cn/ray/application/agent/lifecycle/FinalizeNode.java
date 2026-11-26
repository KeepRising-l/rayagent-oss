package cn.ray.application.agent.lifecycle;

import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.model.enums.ExecutionStatus;
import cn.ray.domain.agent.model.valobj.ExecutionResult;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 应用收尾：确认业务结果、旁路用量、保存消息，然后才输出 message / done。 */
@Slf4j
@RequiredArgsConstructor
public final class FinalizeNode {
    private final SessionService sessions;
    private final UsageCollector usage;
    private final ObjectMapper json = new ObjectMapper();

    public void finish(ChatRunContext run, ExecutionResult result) {
        boolean completed = result.status() == ExecutionStatus.COMPLETED;
        String text = completed && run.chat() != null ? run.chat().checkedResponse(result.text()) : result.text();
        if (completed && run.chat() != null && run.chat().memoryTool() != null) {
            if (!text.isEmpty()) run.latency().content();
            run.output().onEvent(new ChatEvent.Content(text));
        }
        List<CitationAssembler.Citation> effectiveCitations = result.citations();
        if (completed && run.chat() != null && run.chat().ragTool() != null) {
            var collected = run.chat().ragTool().collectedChunks();
            if (collected.isEmpty() || cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService.isNoResultLike(text)) {
                effectiveCitations = List.of();
                run.output().onEvent(new ChatEvent.Miss());
            } else {
                effectiveCitations = new CitationAssembler().assemble(collected).citations();
                if (!effectiveCitations.isEmpty()) {
                    run.output().onEvent(new ChatEvent.Citations(effectiveCitations));
                }
            }
        }
        // 失败前已收到的用量同样需要记账，例如前一步成功、下一步触发调用次数上限。
        var tokens = run.chat() != null ? run.chat().usage().totalUsage() : result.usage();
        if (tokens != null) {
            try {
                usage.record(run.command().userId(), run.session().getId(), run.usageMode(),
                        tokens.getPromptTokens(), tokens.getCompletionTokens(), tokens.getTotalTokens());
            } catch (RuntimeException failure) {
                log.warn("[Chat] 用量采集失败，不中断回答", failure);
            }
        }
        try {
            if (completed || !text.isEmpty()) {
                String status = result.status() == ExecutionStatus.CANCELLED ? "CANCELLED" : "DONE";
                String citations = citationsJson(effectiveCitations);
                var state = completed && run.conversationState() != null
                        ? run.conversationState().completed(effectiveCitations) : null;
                var saved = state == null
                        ? sessions.saveMessage(run.session().getId(), run.command().userId(), "ASSISTANT", text, status, citations)
                        : sessions.saveMessage(run.session().getId(), run.command().userId(), "ASSISTANT", text, status,
                                citations, null, state.json());
                if (saved != null && saved.getId() != null) {
                    if (state != null) log.info("[ConversationState] requestId={} messageId={} replyTo={} source={} route={} topicMessageId={} documentCount={}",
                            run.control().requestId(), saved.getId(), state.userMessageId(), state.source(), state.route(),
                            state.topic() == null ? null : state.topic().messageId(), state.documents().size());
                    run.output().onEvent(new ChatEvent.Message(saved.getId(), saved.getContent()));
                }
            }
        } catch (RuntimeException failure) {
            log.error("[Chat] 回答保存失败 requestId={} sessionId={}", run.control().requestId(), run.session().getId(), failure);
            run.output().onEvent(new ChatEvent.Error("回答保存失败，请稍后重试"));
            return;
        }
        if (result.status() == ExecutionStatus.FAILED) {
            run.output().onEvent(ChatEvent.ExecutionSummary.from(run.control().snapshot(), tokens));
            run.output().onEvent(new ChatEvent.Metrics(run.latency().snapshot()));
            run.output().onEvent(new ChatEvent.Error(result.error() == null ? safeError(result.cause()) : result.error()));
        } else if (completed) {
            run.output().onEvent(ChatEvent.ExecutionSummary.from(run.control().snapshot(), tokens));
            run.output().onEvent(new ChatEvent.Metrics(run.latency().snapshot()));
            run.output().onEvent(new ChatEvent.Done());
        }
    }

    private String citationsJson(List<CitationAssembler.Citation> citations) {
        if (citations.isEmpty()) return null;
        List<Map<String, Object>> values = new ArrayList<>();
        for (var citation : citations) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("documentId", citation.documentId());
            value.put("chunkId", citation.chunkId());
            value.put("title", citation.documentTitle());
            value.put("documentTitle", citation.documentTitle());
            value.put("content", citation.content());
            value.put("similarity", citation.similarity());
            values.add(value);
        }
        try { return json.writeValueAsString(values); }
        catch (Exception failure) { log.warn("[Chat] 引用序列化失败", failure); return null; }
    }

    public static String safeError(Throwable error) {
        var provider = cn.ray.domain.agent.model.exception.ModelProviderException.find(error);
        if (provider != null) return provider.userFacingMessage();
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.TimeoutException
                    || current instanceof java.net.http.HttpTimeoutException) return "模型服务响应超时，请稍后重试";
            if (current instanceof java.net.ConnectException || current instanceof java.net.UnknownHostException)
                return "无法连接模型服务，请检查 API URL 与网络";
        }
        return "请求处理失败，请稍后重试";
    }
}
