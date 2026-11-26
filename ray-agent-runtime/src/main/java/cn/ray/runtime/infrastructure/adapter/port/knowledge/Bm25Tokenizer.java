package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * BM25 分词器（无第三方依赖，中文按单字 + 英文按单词）
 *
 * <p>中文没有天然空格分隔，这里采用「单字切分」的朴素方案：
 * 优点是零依赖、对未登录词天然友好；缺点是丢失词序与词组语义（"三次握手" 会被拆成 4 个字）。
 * 这正是需要与语义检索做 RRF 融合的原因——单路 BM25 不适合独立承担中文召回。
 *
 * <p>后续可选优化（不影响接口）：中文改双字 bigram，召回精度通常明显优于单字。
 */
public final class Bm25Tokenizer {

    /**
     * 中文停用词：单字虚词在 BM25 中几乎无区分度，反而拉低精度。
     * 注意必须与切分粒度一致——中文按「单字」切分，所以这里只能放单字，
     * 放双字词（如「什么」）永远不会命中。
     */
    private static final Set<String> CJK_STOPWORDS = Set.of(
            "的", "了", "是", "在", "和", "与", "或", "也", "就", "都", "而", "及", "等",
            "我", "你", "他", "她", "它", "们", "这", "那", "有", "没", "不", "很", "会",
            "要", "能", "可", "被", "把", "从", "对", "为", "以", "于", "之", "其", "并",
            "什", "么", "怎", "如", "何", "哪", "些", "个", "吗", "呢", "吧", "啊", "请", "问");

    /** 英文停用词 */
    private static final Set<String> EN_STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "for",
            "is", "are", "was", "were", "be", "been", "being", "do", "does", "did",
            "this", "that", "these", "those", "it", "its", "as", "by", "with", "from",
            "what", "which", "who", "how", "when", "where", "why", "can", "could",
            "should", "would", "will", "shall", "may", "might", "not", "no");

    private Bm25Tokenizer() {
    }

    /**
     * 切词并去停用词
     *
     * @return 词项列表（保留重复，调用方按需统计词频）
     */
    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                String token = String.valueOf(c);
                if (!CJK_STOPWORDS.contains(token)) {
                    tokens.add(token);
                }
                i++;
            } else if (isWordChar(c)) {
                int start = i;
                while (i < n && isWordChar(text.charAt(i))) {
                    i++;
                }
                String token = text.substring(start, i).toLowerCase();
                if (token.length() > 1 && !EN_STOPWORDS.contains(token)) {
                    tokens.add(token);
                } else if (token.length() == 1 && Character.isDigit(token.charAt(0))) {
                    tokens.add(token);
                }
            } else {
                i++;
            }
        }
        return tokens;
    }

    /** 统计词频（TF） */
    public static java.util.Map<String, Integer> termFrequency(String text) {
        java.util.Map<String, Integer> freq = new java.util.LinkedHashMap<>();
        for (String token : tokenize(text)) {
            freq.merge(token, 1, Integer::sum);
        }
        return freq;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)      // CJK 统一表意文字
                || (c >= 0x3400 && c <= 0x4DBF)  // 扩展 A
                || (c >= 0xF900 && c <= 0xFAFF); // 兼容表意文字
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) && c < 0x2E80;
    }
}
