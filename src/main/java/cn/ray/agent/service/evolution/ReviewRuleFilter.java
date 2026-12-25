package cn.ray.agent.service.evolution;

import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 0-Token 规则快筛器（借鉴 SparkEcho 降本思路）：
 * 在调用后台复盘大模型前，用纯规则过滤掉纯单词翻译、闲聊水词与无有效回复的草稿会话，
 * 做到零 Token 消耗、零噪音污染自进化 Wiki。
 */
@Component
public class ReviewRuleFilter {

    private static final Set<String> TRIVIAL_PHRASES = Set.of(
            "你好", "您好", "hi", "hello", "hey", "谢谢", "感谢", "thanks", "thank you",
            "好的", "ok", "okay", "收到", "明白", "知道了", "测试", "test", "1", "123", "在吗"
    );

    private static final Pattern PURE_TRANSLATION_INTENT = Pattern.compile(
            "^(请|帮我|帮忙)?(翻译|译成中文|翻译成中文|翻译成英文|translate|what does .* mean|什么意思)[。？！!?.\\s]*$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SINGLE_ENGLISH_WORD = Pattern.compile("^[A-Za-z\\-]{1,28}$");

    public record FilterDecision(boolean keep, String reason) {
        public static FilterDecision keep(String reason) {
            return new FilterDecision(true, reason);
        }

        public static FilterDecision ignore(String reason) {
            return new FilterDecision(false, reason);
        }
    }

    public FilterDecision evaluate(ChatSession session, List<ChatMessageEntity> messages) {
        if (session == null || messages == null || messages.isEmpty()) {
            return FilterDecision.ignore("空会话");
        }
        List<ChatMessageEntity> userMsgs = messages.stream()
                .filter(m -> "USER".equalsIgnoreCase(m.getRole()) && m.getContent() != null && !m.getContent().isBlank())
                .toList();
        List<ChatMessageEntity> assistantMsgs = messages.stream()
                .filter(m -> "ASSISTANT".equalsIgnoreCase(m.getRole())
                        && "DONE".equalsIgnoreCase(m.getStatus())
                        && m.getContent() != null && m.getContent().trim().length() >= 15)
                .toList();

        if (userMsgs.isEmpty() || assistantMsgs.isEmpty()) {
            return FilterDecision.ignore("缺少完整问答内容");
        }

        String firstQuestion = userMsgs.get(0).getContent().trim();
        String lowerQ = firstQuestion.toLowerCase(Locale.ROOT);
        String selected = session.getSelectedText() == null ? "" : session.getSelectedText().trim();

        // 1. 纯寒暄/测试水词（且无多轮深入追问）
        if (userMsgs.size() == 1 && selected.isEmpty() && TRIVIAL_PHRASES.contains(lowerQ)) {
            return FilterDecision.ignore("寒暄或测试水词");
        }

        // 2. 纯单词查词 / 单轮纯翻译（无技术追问）
        if (userMsgs.size() == 1 && PURE_TRANSLATION_INTENT.matcher(firstQuestion).matches()) {
            if (selected.isEmpty() || SINGLE_ENGLISH_WORD.matcher(selected).matches() || selected.length() <= 60) {
                return FilterDecision.ignore("纯单词/短句翻译，无需沉淀为知识百科");
            }
        }

        // 3. 问答总信息量过低
        int totalUserChars = userMsgs.stream().mapToInt(m -> m.getContent().trim().length()).sum() + selected.length();
        if (totalUserChars < 6) {
            return FilterDecision.ignore("输入信息量过短");
        }

        return FilterDecision.keep("高价值技术学习会话");
    }
}
