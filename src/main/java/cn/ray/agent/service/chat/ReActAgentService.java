package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentTool;
import cn.ray.agent.service.session.SessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ReAct（Reasoning + Acting）智能体核心服务。
 *
 * 彻底去掉原来的 7 节点工厂树（AgentArmoryService）与内部多线程状态锁，
 * 还原 ReAct 最本质、最清晰的真面目：一个带步数上限的 for 循环！
 *   每一步：调大模型 -> 没调工具就直接返回最终答案 -> 调了工具就执行工具，把结果追加进 messages 进入下一步。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReActAgentService {

    private final LlmClient llmClient;
    private final SessionService sessionService;
    private final List<AgentTool> tools;

    @Value("${agent.max-steps:6}")
    private int maxSteps;

    @Value("${agent.history-limit:10}")
    private int historyLimit;

    public record AgentReply(String content, List<LlmMessage.CitationItem> citations) {}

    public AgentReply chat(Long sessionId,
                           Long currentMessageId,
                           String userQuestion,
                           Consumer<String> onDelta,
                           Consumer<String> onToolCall,
                           AtomicBoolean cancelled) {
        // 1. 组装上下文：数据库取本轮之前的最近 N 条已完成历史消息（滑动窗口）+ 本轮新问题
        List<LlmMessage> messages = buildConversationMessages(sessionId, currentMessageId, userQuestion);
        Map<String, AgentTool> toolMap = tools.stream()
                .collect(Collectors.toMap(AgentTool::name, Function.identity()));

        String systemPrompt = buildSystemPrompt();
        StringBuilder fullAnswer = new StringBuilder();
        List<LlmMessage.CitationItem> collectedCitations = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();

        // 2. ReAct 核心主循环（最多允许模型连续推理 maxSteps 步，防止模型死循环调工具烧光 Token）
        for (int step = 1; step <= Math.max(1, maxSteps); step++) {
            if (cancelled.get()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations);
            }
            log.info("[ReAct] session={} step={}/{}", sessionId, step, maxSteps);

            // 若上一步工具调用前模型先输出过半句过渡话（如“我先查一下”），下一步正文前补换行避免粘连
            Consumer<String> stepDelta = wrapParagraphSeparator(fullAnswer, onDelta);

            LlmClient.StreamResult stepResult = llmClient.streamChat(
                    systemPrompt, messages, tools, stepDelta, cancelled);
            fullAnswer.append(stepResult.content());

            if (cancelled.get()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations);
            }

            // 把模型这一步的回复（含 tool_calls 意图）原样记入本轮上下文
            messages.add(LlmMessage.assistant(stepResult.content(), stepResult.toolCalls()));

            // 终止条件：模型没有发出任何 tool_calls，说明它认为信息已充足并给出了最终回答
            if (stepResult.toolCalls() == null || stepResult.toolCalls().isEmpty()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations);
            }

            // 3. 模型请求调用工具：依次执行每个工具，并将观察结果（Observation）按 toolCallId 塞回 messages
            for (LlmMessage.ToolCall call : stepResult.toolCalls()) {
                if (cancelled.get()) {
                    return new AgentReply(fullAnswer.toString(), collectedCitations);
                }
                if (onToolCall != null) {
                    onToolCall.accept(call.getName());
                }

                AgentTool tool = toolMap.get(call.getName());
                AgentTool.ToolResult toolResult;
                if (tool == null) {
                    toolResult = AgentTool.ToolResult.textOnly(
                            "{\"available\":false,\"error\":\"未知工具: " + call.getName() + "\"}");
                } else {
                    toolResult = tool.execute(call.getArguments());
                }

                for (LlmMessage.CitationItem citation : toolResult.citations()) {
                    if (citation.getUrl() != null && seenUrls.add(citation.getUrl())) {
                        citation.setIndex(collectedCitations.size() + 1);
                        collectedCitations.add(citation);
                    }
                }
                // OpenAI 协议铁律：每一条 assistant.tool_calls[i] 后面必须紧跟对应 tool_call_id 的 role="tool" 消息
                messages.add(LlmMessage.toolResult(call.getId(), toolResult.contentForModel()));
            }
        }

        // 4. 兜底收口：如果走满 maxSteps 步模型还在调工具，传空工具列表（tools=List.of()）强制模型根据已有资料立刻总结收尾
        if (!cancelled.get()) {
            log.warn("[ReAct] session={} 达到最大步数 {}，强制无工具总结收尾", sessionId, maxSteps);
            Consumer<String> finalDelta = wrapParagraphSeparator(fullAnswer, onDelta);
            LlmClient.StreamResult summary = llmClient.streamChat(
                    systemPrompt + "\n注意：工具调用次数已达上限，请直接基于已有工具结果给出最终回答。",
                    messages, List.of(), finalDelta, cancelled);
            fullAnswer.append(summary.content());
        }
        return new AgentReply(fullAnswer.toString(), collectedCitations);
    }

    private List<LlmMessage> buildConversationMessages(Long sessionId, Long currentMessageId, String userQuestion) {
        List<ChatMessageEntity> history = sessionService.listRecentHistory(
                sessionId, currentMessageId, Math.max(0, historyLimit));
        List<LlmMessage> messages = new ArrayList<>(history.size() + 1);
        for (ChatMessageEntity item : history) {
            String role = "USER".equalsIgnoreCase(item.getRole()) ? "user" : "assistant";
            messages.add(LlmMessage.builder().role(role).content(item.getContent()).build());
        }
        messages.add(LlmMessage.user(userQuestion));
        return messages;
    }

    private Consumer<String> wrapParagraphSeparator(StringBuilder fullAnswer, Consumer<String> rawOnDelta) {
        boolean needSeparator = !fullAnswer.isEmpty() && fullAnswer.charAt(fullAnswer.length() - 1) != '\n';
        if (!needSeparator) {
            return rawOnDelta;
        }
        AtomicBoolean separated = new AtomicBoolean(false);
        return delta -> {
            if (delta != null && !delta.isEmpty() && separated.compareAndSet(false, true) && !delta.startsWith("\n")) {
                fullAnswer.append("\n\n");
                if (rawOnDelta != null) {
                    rawOnDelta.accept("\n\n");
                }
            }
            if (rawOnDelta != null) {
                rawOnDelta.accept(delta);
            }
        };
    }

    private String buildSystemPrompt() {
        return "你是 RayAgent 智能技术助手。当前日期：" + LocalDate.now() + "。\n"
                + "1. 对于通用编程或基础概念问题，请直接清晰作答，无需调用搜索工具。\n"
                + "2. 对于涉及最新动态、实时事实或不确定的外部资料，请主动调用 web_search 核实后再作答。\n"
                + "3. 若工具返回不可用或未查到结果，请坦诚说明，严禁编造事实或虚假链接。";
    }
}
