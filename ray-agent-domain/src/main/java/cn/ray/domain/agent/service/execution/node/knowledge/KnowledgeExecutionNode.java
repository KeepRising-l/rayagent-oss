package cn.ray.domain.agent.service.execution.node.knowledge;

import cn.ray.domain.agent.model.entity.ExecutionContext;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.event.ExecutionEvent;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import java.util.List;

/** 检索与全文使用既有知识库核心，转换为与普通 Agent 相同的运行事件。 */
public final class KnowledgeExecutionNode {
    public void execute(ExecutionContext context) {
        var prepared = (PreparedAgent.Knowledge) context.request().prepared();
        var settings = prepared.settings().toBuilder().executionControl(context.control()).build();
        var callback = new KnowledgeStreamCallback() {
            @Override public void onDelta(String text) { context.emit(new ExecutionEvent.Content(text)); }
            @Override public void onCitations(List<CitationAssembler.Citation> values) {
                context.emit(new ExecutionEvent.Citations(values));
            }
            @Override public void onMiss() { context.emit(new ExecutionEvent.Miss()); }
            @Override public void onUsage(ModelChunk.TokenUsage usage) { context.usage(usage); }
            @Override public void onComplete() { context.complete(null); }
            @Override public void onError(String message) { context.fail(message, null); }
        };
        if (prepared.type() == AgentExecutionType.RAG) {
            if (context.request().retrievalQuery() == null) {
                prepared.answers().answer(context.request().question(), prepared.userId(), prepared.scopeTags(),
                        settings, context.cancellation(), callback);
            } else {
                prepared.answers().answer(context.request().question(), context.request().retrievalQuery(),
                        prepared.userId(), prepared.scopeTags(), settings, context.cancellation(), callback);
            }
        } else {
            prepared.answers().answerDocument(context.request().question(), prepared.documentPrompt(), prepared.history(),
                    settings, context.cancellation(), callback);
        }
    }
}
