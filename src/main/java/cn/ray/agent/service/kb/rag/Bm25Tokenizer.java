package cn.ray.agent.service.kb.rag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 零第三方依赖的中英文混合分词器（入库建 BM25 倒排索引与查询分词共用同一套切词口径）。
 *
 * 切词策略：
 * - 中文按有效实义单字切分（过滤虚词“的/了/是”），对新词与专有名词召回率高；
 * - 英文/数字/标识符按连续词切分并转小写（如 "bge-m3"、"ThreadPoolExecutor" 完整保留）。
 * 单字切分损失的词序信息，会在后续 RRF 向量融合与 ChunkReranker 双字词组（Bigram）精排中补回。
 */
public final class Bm25Tokenizer {

    private static final Set<String> CJK_STOPWORDS = Set.of(
            "的", "了", "是", "在", "和", "与", "或", "也", "就", "都", "而", "及", "等",
            "我", "你", "他", "她", "它", "们", "这", "那", "有", "没", "不", "很", "会",
            "要", "能", "可", "被", "把", "从", "对", "为", "以", "于", "之", "其", "并",
            "什", "么", "怎", "如", "何", "哪", "些", "个", "吗", "呢", "吧", "啊", "请", "问"
    );

    private static final Set<String> EN_STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "for",
            "is", "are", "was", "were", "be", "been", "being", "do", "does", "did",
            "this", "that", "it", "its", "as", "by", "with", "from", "not", "no"
    );

    private Bm25Tokenizer() {
    }

    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        int len = text.length();
        int i = 0;
        while (i < len) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                String ch = String.valueOf(c);
                if (!CJK_STOPWORDS.contains(ch)) {
                    tokens.add(ch);
                }
                i++;
            } else if (isAsciiWordStart(c)) {
                int start = i;
                while (i < len && isAsciiWordPart(text.charAt(i))) {
                    i++;
                }
                String word = text.substring(start, i)
                        .replaceAll("^[._-]+|[._-]+$", "")
                        .toLowerCase(Locale.ROOT);
                if (word.length() >= 2 && word.length() <= 80 && !EN_STOPWORDS.contains(word)) {
                    tokens.add(word);
                }
            } else {
                i++;
            }
        }
        return tokens;
    }

    /** 统计一段分块内各词项的出现次数（TF） */
    public static Map<String, Integer> termFrequencies(String text) {
        Map<String, Integer> tfMap = new LinkedHashMap<>();
        for (String term : tokenize(text)) {
            tfMap.merge(term, 1, Integer::sum);
        }
        return tfMap;
    }

    public static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    private static boolean isAsciiWordStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static boolean isAsciiWordPart(char c) {
        return isAsciiWordStart(c) || c == '_' || c == '-' || c == '.';
    }
}
