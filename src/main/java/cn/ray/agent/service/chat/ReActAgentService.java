package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentTool;
import cn.ray.agent.service.chat.tool.AgentToolContext;
import cn.ray.agent.service.session.SessionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
public class ReActAgentService {

    private final LlmClient llmClient;
    private final SessionService sessionService;
    private final List<AgentTool> tools;

    @Value("${agent.max-steps:6}")
    private int maxSteps = 6;

    @Value("${agent.history-limit:10}")
    private int historyLimit = 10;

    @Autowired
    public ReActAgentService(LlmClient llmClient, SessionService sessionService, List<AgentTool> tools) {
        this.llmClient = llmClient;
        this.sessionService = sessionService;
        this.tools = tools;
    }

    public record AgentReply(String content, List<LlmMessage.CitationItem> citations, int totalTokens) {
        public AgentReply(String content, List<LlmMessage.CitationItem> citations) {
            this(content, citations, 0);
        }
    }

    public AgentReply chat(Long sessionId,
                           Long currentMessageId,
                           String userQuestion,
                           Consumer<String> onDelta,
                           Consumer<String> onToolCall,
                           StreamCancelToken cancelToken) {
        return chat(sessionId, currentMessageId, userQuestion, onDelta, onToolCall, cancelToken, null);
    }

    public AgentReply chat(Long sessionId,
                           Long currentMessageId,
                           String userQuestion,
                           Consumer<String> onDelta,
                           Consumer<String> onToolCall,
                           StreamCancelToken cancelToken,
                           AgentToolContext toolContext) {
        return chat(sessionId, currentMessageId, userQuestion, onDelta, onToolCall, cancelToken, toolContext, null);
    }

    public AgentReply chat(Long sessionId,
                           Long currentMessageId,
                           String userQuestion,
                           Consumer<String> onDelta,
                           Consumer<String> onToolCall,
                           StreamCancelToken cancelToken,
                           AgentToolContext toolContext,
                           ChatSteeringRegistry.SteerBridge steerBridge) {
        StreamCancelToken token = cancelToken == null ? new StreamCancelToken() : cancelToken;
        // 1. 组装上下文：数据库取本轮之前的最近 N 条已完成历史消息（滑动窗口）+ 本轮新问题
        List<LlmMessage> messages = buildConversationMessages(sessionId, currentMessageId, userQuestion);
        Map<String, AgentTool> toolMap = tools.stream()
                .collect(Collectors.toMap(AgentTool::name, Function.identity()));
        List<LlmClient.ToolSpec> toolSpecs = tools.stream()
                .map(t -> new LlmClient.ToolSpec(t.name(), t.description(), t.parameterSchema()))
                .toList();

        String systemPrompt = buildSystemPrompt();
        StringBuilder fullAnswer = new StringBuilder();
        List<LlmMessage.CitationItem> collectedCitations = new ArrayList<>();
        Set<String> seenCitationKeys = new HashSet<>();
        int totalTokens = 0;
        int extraSteerSteps = 0;
        final int maxExtraSteerSteps = 5;

        // 2. ReAct 核心主循环（有界步数上限 + 运行中实时引导，超步后强制无工具收口）
        int baseMaxSteps = Math.max(1, maxSteps);
        for (int step = 1; step <= baseMaxSteps + extraSteerSteps; step++) {
            if (token.isCancelled()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations, totalTokens);
            }
            if (applyPendingSteers(steerBridge, fullAnswer, collectedCitations, messages)) {
                if (extraSteerSteps < maxExtraSteerSteps) {
                    extraSteerSteps++;
                }
            }
            log.info("[ReAct] session={} step={}/{}", sessionId, step, baseMaxSteps + extraSteerSteps);

            // 若上一步工具调用前模型先输出过半句过渡话（如“我先查一下”），下一步正文前补换行避免粘连
            Consumer<String> stepDelta = wrapParagraphSeparator(fullAnswer, onDelta);

            LlmClient.StreamResult stepResult;
            if (steerBridge != null) {
                try (ChatSteeringRegistry.StepHandle stepHandle = steerBridge.beginLlmStep()) {
                    stepResult = llmClient.streamChat(
                            systemPrompt, messages, toolSpecs, stepDelta, stepHandle.stepToken());
                }
            } else {
                stepResult = llmClient.streamChat(
                        systemPrompt, messages, toolSpecs, stepDelta, token);
            }
            fullAnswer.append(stepResult.content());
            if (stepResult.usage() != null) {
                totalTokens += stepResult.usage().totalTokens();
            }

            if (token.isCancelled()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations, totalTokens);
            }

            // 检查本步流式期间是否收到用户实时引导：若是则不执行半截 tool_calls，保留已产出文本并立刻转向
            if (steerBridge != null) {
                String beforeSteer = fullAnswer.toString();
                List<String> midSteers = steerBridge.consumePendingSteers(beforeSteer, collectedCitations);
                if (!midSteers.isEmpty()) {
                    if (stepResult.content() != null && !stepResult.content().isBlank()) {
                        messages.add(LlmMessage.assistant(stepResult.content(), null));
                    }
                    appendSteerMessages(messages, midSteers);
                    fullAnswer.setLength(0);
                    if (extraSteerSteps < maxExtraSteerSteps) {
                        extraSteerSteps++;
                    }
                    continue;
                }
            }

            // 把模型这一步的回复（含 tool_calls 意图）原样记入本轮上下文
            messages.add(LlmMessage.assistant(stepResult.content(), stepResult.toolCalls()));

            // 终止条件：模型没有发出任何 tool_calls，说明它认为信息已充足并给出了最终回答
            if (stepResult.toolCalls() == null || stepResult.toolCalls().isEmpty()) {
                return new AgentReply(fullAnswer.toString(), collectedCitations, totalTokens);
            }

            // 3. 模型请求调用工具：依次执行每个工具，并将观察结果（Observation）按 toolCallId 塞回 messages
            for (LlmMessage.ToolCall call : stepResult.toolCalls()) {
                if (token.isCancelled()) {
                    return new AgentReply(fullAnswer.toString(), collectedCitations, totalTokens);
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
                    toolResult = tool.execute(call.getArguments(), toolContext);
                }

                for (LlmMessage.CitationItem citation : toolResult.citations()) {
                    String key = buildCitationDedupKey(citation);
                    if (key != null && seenCitationKeys.add(key)) {
                        citation.setIndex(collectedCitations.size() + 1);
                        collectedCitations.add(citation);
                    }
                }
                // OpenAI 协议铁律：每一条 assistant.tool_calls[i] 后面必须紧跟对应 tool_call_id 的 role="tool" 消息
                messages.add(LlmMessage.toolResult(call.getId(), toolResult.contentForModel()));
            }

            // 工具执行完毕后再次检查是否有实时引导：保留全部工具观察结果并立刻叠加用户引导进入下一步
            if (applyPendingSteers(steerBridge, fullAnswer, collectedCitations, messages)) {
                if (extraSteerSteps < maxExtraSteerSteps) {
                    extraSteerSteps++;
                }
            }
        }

        // 4. 兜底收口：达到 maxSteps 上限时，传空工具列表（tools=List.of()）强制模型根据已有资料立刻总结收尾
        if (!token.isCancelled()) {
            String reasonHint = "注意：工具调用次数已达上限，请直接基于已有工具结果给出最终回答。";
            log.warn("[ReAct] session={} 达到 maxSteps={}，强制无工具总结收尾", sessionId, maxSteps);
            Consumer<String> finalDelta = wrapParagraphSeparator(fullAnswer, onDelta);
            LlmClient.StreamResult summary = llmClient.streamChat(
                    systemPrompt + "\n" + reasonHint,
                    messages, List.of(), finalDelta, token);
            fullAnswer.append(summary.content());
            if (summary.usage() != null) {
                totalTokens += summary.usage().totalTokens();
            }
        }
        return new AgentReply(fullAnswer.toString(), collectedCitations, totalTokens);
    }

    private boolean applyPendingSteers(ChatSteeringRegistry.SteerBridge steerBridge,
                                       StringBuilder fullAnswer,
                                       List<LlmMessage.CitationItem> collectedCitations,
                                       List<LlmMessage> messages) {
        if (steerBridge == null) {
            return false;
        }
        List<String> steers = steerBridge.consumePendingSteers(fullAnswer.toString(), collectedCitations);
        if (steers.isEmpty()) {
            return false;
        }
        appendSteerMessages(messages, steers);
        fullAnswer.setLength(0);
        return true;
    }

    private static void appendSteerMessages(List<LlmMessage> messages, List<String> steers) {
        for (String steer : steers) {
            messages.add(LlmMessage.user("【用户运行中实时引导，请立即按此调整接下来的回答方向，并充分利用已检索到的信息】\n" + steer));
        }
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

    private static String buildCitationDedupKey(LlmMessage.CitationItem citation) {
        if (citation == null) {
            return null;
        }
        if (citation.getUrl() != null && !citation.getUrl().isBlank()) {
            return "url:" + citation.getUrl();
        }
        if (citation.getChunkId() != null) {
            return "chunk:" + citation.getChunkId();
        }
        return citation.getTitle() != null ? "title:" + citation.getTitle() : null;
    }

    private String buildSystemPrompt() {
        return "你是 RayAgent 智能技术助手。当前日期：" + LocalDate.now() + "。\n"
                + "1. 对于通用编程或基础概念问题，请直接清晰作答，无需强行调用工具。\n"
                + "2. 当涉及用户历史盲区、全局主题总结或个人笔记脉络时，优先调用 wiki_browse 查看自进化 Wiki，再按需调用 kb_search 查阅底层原文切片。\n"
                + "3. 当涉及最新技术动态、实时事实、公开图片或需要查看网页全文时，按需调用 web_search（默认返回网页与公开图片直链 images）与 web_fetch。\n"
                + "4. 若工具返回不可用、被拦截或未查到结果，请坦诚说明，严禁编造事实或虚假链接。\n"
                + "5. 【富文本与多媒体渲染能力】你的前端界面原生支持直接渲染图片、交互式 HTML/SVG 沙箱、Mermaid 图表与结构化富媒体组件，切勿称“我是纯文本助手无法显示图片”：\n"
                + "   - 展示图片：当用户想看照片/图片时，调用 web_search 获取真实公开 https 图片直链（严禁凭空编造 URL）。单图可用 Markdown `![说明](https://真实图片直链)`；多图优先用 `ray-content` 的 `image_gallery` 组件展示画廊卡片。\n"
                + "   - 展示绘图/SVG/互动演示：当用户要求画 SVG、制作交互页面或可视化卡片时，直接输出完整可运行的 ```html 代码块（可内联 <svg>、<style>、<script>）或 ```svg 代码块，前端会在沙箱里直接实时渲染，不要让用户手动存成文件再打开。\n"
                + "   - 架构/流程图：可使用 ```mermaid 代码块，或在 ```ray-content 中使用 diagram 组件。\n"
                + "   - 结构化富媒体协议（按需使用，必须是合法单段 JSON，id 仅含字母数字下划线连字符）：\n"
                + "     ```ray-content\n"
                + "     {\"version\":1,\"blocks\":[{\"id\":\"gallery-1\",\"type\":\"image_gallery\",\"images\":[{\"url\":\"https://...\",\"alt\":\"图片说明\"}]}]}\n"
                + "     ```\n"
                + "     支持的 block type：image、image_gallery、html_preview（字段 title/html）、diagram（字段 title/nodes/edges）、timeline、progress、slider_demo、link_card、quiz。";
    }
}
