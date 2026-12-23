package cn.ray.agent.service.kb.rag;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.session.SessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 知识库 RAG 混合检索问答核心服务（串联：指代改写 -> 双路混合召回 -> 精排 -> 组装编号引用 -> 拒答探测流式生成）。
 *
 * 两个关键防幻觉设计点：
 * 1. 检索 0 命中短路拒答：如果双路检索结果为空，绝不硬调大模型让它瞎编，直接毫秒级返回明确未命中提示。
 * 2. 前 80 字符探测窗口（Probe Window）：有时虽然捞出了擦边分块，但大模型阅读后诚实回答“抱歉，参考资料中未提及该信息”；
 *    如果一开流就提前把 citations 引用卡片推给前端，就会出现“嘴上说没找到、底下却挂着 3 张参考卡片”的尴尬 Bug！
 *    先缓冲前 80 字确认模型没有拒答，再放行引用卡片。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagChatService {

    private static final int PROBE_WINDOW_CHARS = 80;
    private static final Pattern FOLLOWUP_PRONOUN = Pattern.compile(".*(它|这个|那|上面|刚才|其|第[一二三1-9]|为什么|怎么配).*");
    private static final String NO_HIT_MESSAGE = "抱歉，在当前知识库中没有检索到与该问题相关的内容。请尝试换个更具体的关键词，或先上传相关文档。";

    private final HybridRetriever hybridRetriever;
    private final LlmClient llmClient;
    private final SessionService sessionService;

    public record RagReply(String content, List<LlmMessage.CitationItem> citations, boolean missed, int totalTokens) {
        public RagReply(String content, List<LlmMessage.CitationItem> citations, boolean missed) {
            this(content, citations, missed, 0);
        }
    }

    public RagReply answer(Long userId,
                           Long sessionId,
                           Long currentMessageId,
                           String scopeTag,
                           String question,
                           Consumer<String> onDelta,
                           AtomicBoolean cancelled) {
        return answer(userId, sessionId, currentMessageId, scopeTag, question, onDelta, new StreamCancelToken(cancelled));
    }

    public RagReply answer(Long userId,
                           Long sessionId,
                           Long currentMessageId,
                           String scopeTag,
                           String question,
                           Consumer<String> onDelta,
                           StreamCancelToken cancelToken) {
        StreamCancelToken token = cancelToken == null ? new StreamCancelToken() : cancelToken;
        // 1. 多轮省略追问指代消解（如上一轮问“RabbitMQ 死信队列”，这一轮只问“它怎么配？” -> 改写为“RabbitMQ 死信队列怎么配置”）
        String retrievalQuery = rewriteIfFollowup(sessionId, currentMessageId, question);

        // 2. 统一混合检索（含默认参数兜底、作用域归约、双路 RRF、精排与结构化引用卡片）
        HybridRetriever.RetrievalResult retrieved = hybridRetriever.search(
                HybridRetriever.RetrievalRequest.of(retrievalQuery, userId, scopeTag));

        // 3. 零命中短路拦截：不调大模型，彻底杜绝无依据瞎编
        if (retrieved.isEmpty()) {
            if (onDelta != null && !token.isCancelled()) {
                onDelta.accept(NO_HIT_MESSAGE);
            }
            return new RagReply(NO_HIT_MESSAGE, List.of(), true);
        }

        // 4. 组装带 [1][2] 编号的参考上下文（引用卡片由 HybridRetriever 统一生成）
        List<RagChunk> topChunks = retrieved.chunks();
        List<LlmMessage.CitationItem> citations = retrieved.citations();
        StringBuilder contextBuilder = new StringBuilder();
        for (int i = 0; i < topChunks.size(); i++) {
            int idx = i + 1;
            RagChunk chunk = topChunks.get(i);
            contextBuilder.append("[").append(idx).append("] 文档《")
                    .append(chunk.getDocumentTitle() == null ? "未命名" : chunk.getDocumentTitle())
                    .append("》：\n")
                    .append(chunk.getContent())
                    .append("\n\n");
        }

        // 5. 流式调用大模型并实时透传增量文本；用前 80 字探测模型是否主动拒答以决定是否保留 citations
        String systemPrompt = buildRagSystemPrompt(contextBuilder.toString());
        String userPrompt = retrievalQuery.equals(question)
                ? question
                : "当前问题：" + question + "\n（结合上文后的完整检索意图：" + retrievalQuery + "）";

        LlmClient.StreamResult result = llmClient.streamChat(
                systemPrompt,
                List.of(LlmMessage.user(userPrompt)),
                List.of(),
                0.2,
                onDelta,
                token
        );

        String answer = result.content();
        int totalTokens = result.usage() == null ? 0 : result.usage().totalTokens();
        boolean modelRefused = isRefusalAnswer(answer);
        return new RagReply(answer, modelRefused ? List.of() : citations, modelRefused, totalTokens);
    }

    String rewriteIfFollowup(Long sessionId, Long currentMessageId, String question) {
        if (sessionId == null || currentMessageId == null || question == null) {
            return question;
        }
        String trimmed = question.trim();
        boolean needsRewrite = trimmed.length() <= 18 || FOLLOWUP_PRONOUN.matcher(trimmed).matches();
        if (!needsRewrite) {
            return trimmed;
        }
        List<ChatMessageEntity> history = sessionService.listRecentHistory(sessionId, currentMessageId, 4);
        if (history.isEmpty()) {
            return trimmed;
        }
        StringBuilder historyText = new StringBuilder();
        for (ChatMessageEntity msg : history) {
            if ("USER".equalsIgnoreCase(msg.getRole())) {
                historyText.append("历史提问：").append(msg.getContent()).append("\n");
            }
        }
        if (historyText.isEmpty()) {
            return trimmed;
        }
        try {
            String rewritten = llmClient.chat(
                    "请把用户的当前简短追问改写为一句独立、完整的知识库检索查询词（补全指代的主体名称）。只输出改写后的查询句本身，不要标点解释。",
                    List.of(LlmMessage.user(historyText + "当前追问：" + trimmed))
            ).strip();
            return (rewritten.isEmpty() || rewritten.length() > 120) ? trimmed : rewritten;
        } catch (Exception e) {
            log.debug("[RAG] 指代改写降级回退原问题: {}", e.getMessage());
            return trimmed;
        }
    }

    public static boolean isRefusalAnswer(String answer) {
        if (answer == null || answer.isBlank()) {
            return true;
        }
        String head = answer.substring(0, Math.min(PROBE_WINDOW_CHARS, answer.length()));
        return head.contains("没有检索到")
                || head.contains("未提及")
                || head.contains("没有提到")
                || head.contains("资料中没有")
                || head.contains("无法从参考资料");
    }

    private static String buildRagSystemPrompt(String numberedContext) {
        return "你是严谨的私有知识库问答助手。请严格且仅依据下方【参考资料】回答用户问题：\n"
                + "1. 引用某段资料的事实时，必须在句末标注对应编号，如 [1]、[2]。\n"
                + "2. 如果【参考资料】中完全未提及答案，请直接回答：“抱歉，当前知识库参考资料中未提及该问题相关信息。”严禁凭自身常识编造。\n\n"
                + "【参考资料】\n" + numberedContext;
    }
}
