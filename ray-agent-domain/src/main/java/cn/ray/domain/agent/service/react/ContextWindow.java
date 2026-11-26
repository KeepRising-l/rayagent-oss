package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/** 输入预算与完整消息组窗口。按 Unicode 码点分段保守估算本地 Token（英文约 4 字符/Token，中文 1 字符/Token），不能当作供应商精确计费账单。 */
@Slf4j
public final class ContextWindow {
    public static final int CONFIG_BASE_TOKENS = 8;
    public static final int MESSAGE_BASE_TOKENS = 4;
    public static final int IMAGE_RESERVE_TOKENS = 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private ContextWindow() {}

    /** 以 1/4 Token 为刻度计算单个 Unicode 码点权重：ASCII=1(0.25)，双字节区=2(0.5)，CJK/BMP=4(1.0)，Emoji/辅助平面=6(1.5)。 */
    public static int codePointQuarterTokens(int codePoint) {
        if (codePoint <= 0x7F) return 1;
        if (codePoint <= 0x7FF) return 2;
        if (codePoint <= 0xFFFF) return 4;
        return 6;
    }

    public static int estimateText(String text) {
        if (text == null || text.isEmpty()) return 0;
        long quarterTokens = 0L;
        for (int offset = 0; offset < text.length(); ) {
            int cp = text.codePointAt(offset);
            quarterTokens += codePointQuarterTokens(cp);
            offset += Character.charCount(cp);
        }
        return (int) Math.min(Integer.MAX_VALUE, (quarterTokens + 3L) / 4L);
    }

    /** 按与 estimateText 完全一致的码点权重截断文本，严格保证 estimateText(result) <= maxTokens 且不拆裂代理对。 */
    public static String truncateToBudget(String text, int maxTokens) {
        if (text == null || text.isEmpty() || maxTokens <= 0) return "";
        long maxQuarter = (long) maxTokens * 4L;
        long usedQuarter = 0L;
        int end = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int weight = codePointQuarterTokens(cp);
            if (usedQuarter + weight > maxQuarter) break;
            usedQuarter += weight;
            end += Character.charCount(cp);
        }
        return end == text.length() ? text : text.substring(0, end);
    }

    /** 按与 estimateText 一致的 Token 预算分段（不拆裂 Emoji 代理对）；超出 maxParts 时返回空列表。 */
    public static List<String> splitByBudget(String text, int maxTokensPerPart, int maxParts) {
        if (text == null || text.isEmpty() || maxParts <= 0) return List.of();
        long maxQuarter = (long) Math.max(1, maxTokensPerPart) * 4L;
        List<String> parts = new ArrayList<>();
        int start = 0;
        long usedQuarter = 0L;
        for (int offset = 0; offset < text.length(); ) {
            int cp = text.codePointAt(offset);
            int weight = codePointQuarterTokens(cp);
            if (usedQuarter + weight > maxQuarter && offset > start) {
                parts.add(text.substring(start, offset));
                if (parts.size() >= maxParts) return List.of();
                start = offset;
                usedQuarter = 0L;
            }
            usedQuarter += weight;
            offset += Character.charCount(cp);
        }
        if (start < text.length()) parts.add(text.substring(start));
        return parts;
    }

    public static int estimateMessages(List<ModelMessage> messages) {
        return messages.stream().mapToInt(message -> MESSAGE_BASE_TOKENS + estimateText(message.getRole())
                + estimateText(message.getContent()) + estimateText(message.getToolCallId())
                + estimateText(json(message.getToolCalls()))
                // 图片不按Base64字节计算文本预算；预留视觉输入预算，实际Token由模型服务计量。
                + (message.getImageUrls() == null ? 0 : message.getImageUrls().size() * IMAGE_RESERVE_TOKENS)).sum();
    }

    public static int estimateConfig(ModelConfig config) {
        return config == null ? 0 : CONFIG_BASE_TOKENS + estimateText(config.getSystemPrompt())
                + estimateTools(config);
    }

    public static int estimateTools(ModelConfig config) {
        return config == null ? 0 : estimateText(json(config.getTools()));
    }

    public static String safeModelName(String name) {
        return name != null && name.matches("[A-Za-z0-9._:/-]{1,120}")
                && !name.toLowerCase(java.util.Locale.ROOT).startsWith("sk-") ? name : "custom_or_default";
    }

    static List<ModelMessage> select(List<ModelMessage> messages, int maxMessages,
                                     ModelConfig config, int inputBudget, int protectedFrom) {
        int start = Math.max(0, messages.size() - maxMessages);
        if (protectedFrom >= 0) start = Math.min(start, protectedFrom);
        while (start > 0 && "tool".equals(messages.get(start).getRole())) start--;
        int overhead = estimateConfig(config);
        while (overhead + estimateMessages(messages.subList(start, messages.size())) > inputBudget) {
            int next = start + 1;
            while (next < messages.size() && "tool".equals(messages.get(next).getRole())) next++;
            if (next >= messages.size() || (protectedFrom >= 0 && next > protectedFrom)) {
                diagnose(messages, config, inputBudget, protectedFrom, start, "context_limit");
                throw new BudgetExceededException("当前问题或工具结果超出本地估算的上下文预算，请缩短问题或缩小检索范围");
            }
            start = next;
        }
        diagnose(messages, config, inputBudget, protectedFrom, start, "selected");
        return List.copyOf(messages.subList(start, messages.size()));
    }

    private static void diagnose(List<ModelMessage> messages, ModelConfig config, int inputBudget,
                                 int protectedFrom, int start, String outcome) {
        int boundary = protectedFrom < 0 ? messages.size() : protectedFrom;
        log.info("[AgentContext] stage=window source=local outcome={} estimateUnit=ESTIMATED_TOKENS model={} inputBudget={} outputReserveTokens={} systemTokens={} toolSchemaTokens={} historyTokens={} currentTurnTokens={} beforeCount={} afterCount={}",
                outcome, safeModelName(config == null ? null : config.getModel()), inputBudget,
                config == null ? 0 : config.getMaxTokens(), config == null ? 0 : estimateText(config.getSystemPrompt()),
                estimateTools(config), estimateMessages(messages.subList(Math.min(start, boundary), boundary)),
                estimateMessages(messages.subList(Math.max(start, boundary), messages.size())), messages.size(), messages.size() - start);
    }

    private static String json(Object value) {
        if (value == null) return "";
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法计算模型输入预算", e);
        }
    }

    public static final class BudgetExceededException extends IllegalArgumentException {
        public BudgetExceededException(String message) { super(message); }
    }
}
