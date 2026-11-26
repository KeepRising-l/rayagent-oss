package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.service.tool.Tool;

import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;

import java.util.ArrayList;
import java.util.List;

/** 当前 Agent 的内存消息与模型输入窗口；不承担数据库持久化或长期记忆。 */
final class AgentHistory {

    private final List<ChatMessage> messages = new ArrayList<>();
    private int protectedFrom = -1;

    synchronized void beginTurn(ChatMessage message) {
        protectedFrom = messages.size();
        messages.add(message);
    }

    synchronized void restore(List<ChatMessage> previous) {
        messages.clear();
        messages.addAll(previous);
        protectedFrom = -1;
    }

    synchronized void add(ChatMessage message) {
        messages.add(message);
    }

    synchronized List<ChatMessage> snapshot() {
        return List.copyOf(messages);
    }

    synchronized void clear() {
        messages.clear();
        protectedFrom = -1;
    }

    /** 窗口不修改原历史，且不从 assistant(tool_calls) 与其 tool 结果之间切开。 */
    synchronized List<ModelMessage> modelMessages(int maxMessages) {
        return modelMessages(maxMessages, null, Integer.MAX_VALUE);
    }

    synchronized List<ModelMessage> modelMessages(int maxMessages, ModelConfig config, int inputBudget) {
        List<ModelMessage> all = messages.stream()
                .map(message -> ModelMessage.builder()
                        .role(message.getRole())
                        .content(message.getContent())
                        .imageUrls(message.getImageUrls())
                        .toolCalls(message.getToolCalls())
                        .toolCallId(message.getToolCallId())
                        .build())
                .toList();
        return ContextWindow.select(all, maxMessages, config, inputBudget, protectedFrom);
    }
}
