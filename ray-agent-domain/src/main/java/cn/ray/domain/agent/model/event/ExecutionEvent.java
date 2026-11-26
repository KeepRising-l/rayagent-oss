package cn.ray.domain.agent.model.event;

import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import java.util.List;

/** 运行中的纯事件，不包含 SSE 格式、会话存储或终结通知。 */
public sealed interface ExecutionEvent {
    record Content(String text) implements ExecutionEvent {}
    record Phase(String name) implements ExecutionEvent {}
    record ToolCall(String name) implements ExecutionEvent {}
    record Citations(List<CitationAssembler.Citation> values) implements ExecutionEvent {
        public Citations { values = List.copyOf(values); }
    }
    record Miss() implements ExecutionEvent {}
}
