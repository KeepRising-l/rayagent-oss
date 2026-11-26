package cn.ray.application.kb.service.rag;

import cn.ray.application.kb.port.DocumentMetaPort;
import cn.ray.domain.knowledge.adapter.port.ChunkRerankPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 块重排序器 - 多维度综合打分
 *
 * <p>RAG V2 核心特性 #3：替代单一相似度排序
 *
 * <p>5 个维度综合考虑：相似度、新鲜度、位置、长度、文档权重
 *
 * <p>打分公式（总分 0-1）：
 * <pre>
 *   score = (0.7 * sim_score
 *          + 0.1 * freshness_score
 *          + 0.1 * position_score
 *          + 0.05 * length_score)
 *         × doc_weight
 * </pre>
 */
@Slf4j
@Component
public class ChunkReranker implements ChunkRerankPort {

    /** 打分权重配置 */
    private static final Map<String, Double> DEFAULT_WEIGHTS = Map.of(
            "similarity", 0.7,
            "freshness", 0.1,
            "position", 0.1,
            "length", 0.05
    );

    /** 最近更新的天数阈值（超过此天数认为"不新鲜"）*/
    private static final long FRESHNESS_WINDOW_DAYS = 30;

    /** 最优 chunk 长度（字）- 太短噪音多，太长信息冗余 */
    private static final int OPTIMAL_LENGTH = 500;

    /** 文档元数据端口（可选）。用于补齐 doc_weight 与 updated_at 两个维度。 */
    private final DocumentMetaPort documentMetaPort;

    public ChunkReranker() {
        this(null);
    }

    @Autowired
    public ChunkReranker(DocumentMetaPort documentMetaPort) {
        this.documentMetaPort = documentMetaPort;
    }

    /**
     * 重排序 - 按多维度综合得分
     *
     * @param chunks 混合检索的结果
     * @param query 原始查询（用于特征提取）
     * @param userDocWeights 用户文档权重配置（可为空，则用默认 1.0）
     * @return 重排序后的结果
     */
    public List<KnowledgeChunk> rerank(
            List<KnowledgeChunk> chunks,
            String query,
            Map<Long, Double> userDocWeights
    ) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }

        // 标记时间相关查询（query 可能为 null，见 rerank(chunks, topK)）
        boolean isTimeRelated = query != null
                && query.matches(".*(?:最近|最新|今天|本周|本月|近期).*");
        QueryIntent queryIntent = detectIntent(query);

        // 批量补齐文档元数据（权重 / 更新时间 / 总分块数），避免逐条查询。
        // 端口不可用或无匹配时返回空表，后续按默认值处理，不影响排序可用性。
        Map<Long, DocumentMetaPort.DocumentMeta> metas = loadDocumentMetas(chunks);
        double maxRrf = chunks.stream()
                .map(KnowledgeChunk::getRrfScore)
                .filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .max()
                .orElse(0.0);
        Set<String> queryPhrases = extractQueryPhrasesAndIdentifiers(query);
        boolean hasQueryFeatures = !queryPhrases.isEmpty();

        // 给每个 chunk 计算综合得分
        List<RankedChunk> ranked = chunks.stream()
                .map(chunk -> {
                    DocumentMetaPort.DocumentMeta meta = metas.get(chunk.getDocumentId());

                    double phraseOverlap = hasQueryFeatures ? computePhraseOverlap(chunk, queryPhrases) : 0.0;
                    double simScore = normalizeSimilarity(chunk, hasQueryFeatures, phraseOverlap, maxRrf);
                    double rrfNorm = (maxRrf > 0 && chunk.getRrfScore() != null && chunk.getRrfScore() > 0)
                            ? Math.min(1.0, chunk.getRrfScore() / maxRrf)
                            : 0.0;
                    double freshnessScore = computeFreshnessScore(chunk, meta, isTimeRelated);
                    double positionScore = computePositionScore(chunk, meta);
                    double lengthScore = computeLengthScore(chunk);
                    double intentBonus = queryIntent == QueryIntent.GENERAL
                            ? 0.0
                            : 0.05 * computeIntentScore(chunk, queryIntent);
                    // 权重优先取调用方显式传入的 userDocWeights，其次取文档元数据，最后默认 1.0
                    double docWeight = resolveDocWeight(chunk, meta, userDocWeights);

                    double relevanceBlend;
                    if (!hasQueryFeatures && maxRrf <= 0) {
                        relevanceBlend = DEFAULT_WEIGHTS.get("similarity") * simScore
                                + DEFAULT_WEIGHTS.get("freshness") * freshnessScore
                                + DEFAULT_WEIGHTS.get("position") * positionScore
                                + DEFAULT_WEIGHTS.get("length") * lengthScore;
                    } else {
                        relevanceBlend = 0.58 * simScore
                                + 0.07 * rrfNorm
                                + 0.12 * phraseOverlap
                                + 0.08 * freshnessScore
                                + 0.05 * positionScore
                                + 0.05 * lengthScore;
                    }

                    double finalScore = (relevanceBlend + intentBonus) * docWeight;

                    return new RankedChunk(chunk, finalScore);
                })
                .sorted(Comparator.comparingDouble(RankedChunk::score).reversed())
                .toList();

        log.debug("[ChunkReranker] 重排序后 TOP 3：{}",
                ranked.stream().limit(3)
                        .map(r -> String.format("%s(%.3f)", r.chunk.getDocumentTitle(), r.score))
                        .toList());

        return ranked.stream().map(r -> r.chunk).toList();
    }

    /**
     * 重排序 - 携带查询上下文并取前 topK
     */
    @Override
    public List<KnowledgeChunk> rerank(List<KnowledgeChunk> chunks, String query, int topK) {
        return rerank(chunks, query, null).stream()
                .limit(Math.max(1, topK))
                .toList();
    }

    /**
     * 重排序 - 仅取前 topK
     *
     * @param chunks 混合检索的结果
     * @param topK 返回数量
     * @return 重排序后的前 topK 结果
     */
    public List<KnowledgeChunk> rerank(List<KnowledgeChunk> chunks, int topK) {
        return rerank(chunks, null, topK);
    }

    /**
     * 相关性得分融合（0-1）：
     * - 双路共识命中（sim > 0 && kw > 0）：语义主导 + 关键词印证奖励，避免被单路噪声反超；
     * - 仅语义命中（sim > 0 && kw == 0）：直接使用余弦相似度，不因缺少精确词面而打折；
     * - 仅关键词命中（sim == 0 && kw > 0）：要求结合双字短语/标识符重合度折算，杜绝单字巧合命中伪装成高相关；
     * - 仅有 RRF 排名分：按批内相对 RRF 折算。
     */
    private double normalizeSimilarity(KnowledgeChunk chunk, boolean hasQueryFeatures, double phraseOverlap, double maxRrf) {
        double sim = Math.max(0.0, Math.min(1.0, chunk.getSimilarity()));
        double kw = Math.max(0.0, Math.min(1.0, chunk.getKeywordScore()));
        if (sim > 0 && kw > 0) {
            double primary = Math.max(sim, kw * 0.88);
            double secondary = Math.min(sim, kw);
            return Math.min(1.0, primary * 0.78 + secondary * 0.22 + 0.05);
        }
        if (sim > 0) {
            return sim;
        }
        if (kw > 0) {
            double factor = hasQueryFeatures ? (0.48 + 0.40 * phraseOverlap) : 0.70;
            return Math.min(0.92, kw * factor);
        }
        if (chunk.getRrfScore() != null && chunk.getRrfScore() > 0) {
            return maxRrf > 0
                    ? Math.min(1.0, (chunk.getRrfScore() / maxRrf) * 0.75)
                    : Math.min(1.0, chunk.getRrfScore() * 10);
        }
        return 0.5;
    }

    private static final Set<Character> CJK_FUNCTION_CHARS = Set.of(
            '的', '了', '是', '在', '和', '与', '或', '也', '就', '都', '而', '及', '等',
            '我', '你', '他', '她', '它', '们', '这', '那', '有', '没', '不', '很', '会',
            '要', '能', '可', '被', '把', '从', '对', '为', '以', '于', '之', '其', '并',
            '什', '么', '怎', '如', '何', '哪', '些', '个', '吗', '呢', '吧', '啊', '请', '问');

    /** 提取查询中的中文有效双字词组（Bigram）与字母数字下划线标识符，用于精排阶段弥补单字倒排丢失词序的短板。 */
    static Set<String> extractQueryPhrasesAndIdentifiers(String query) {
        if (query == null || query.isBlank()) return Set.of();
        Set<String> features = new java.util.LinkedHashSet<>();
        String lower = query.toLowerCase(java.util.Locale.ROOT);
        int n = lower.length();
        int i = 0;
        while (i < n) {
            char c = lower.charAt(i);
            if (isCjkChar(c)) {
                int start = i;
                while (i < n && isCjkChar(lower.charAt(i))) i++;
                StringBuilder cleanRun = new StringBuilder();
                for (int k = start; k < i; k++) {
                    char ch = lower.charAt(k);
                    if (!CJK_FUNCTION_CHARS.contains(ch)) cleanRun.append(ch);
                    else {
                        addCjkBigrams(cleanRun, features);
                        cleanRun.setLength(0);
                    }
                }
                addCjkBigrams(cleanRun, features);
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                int start = i;
                while (i < n) {
                    char ch = lower.charAt(i);
                    if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-' || ch == '.') i++;
                    else break;
                }
                String token = lower.substring(start, i).replaceAll("^[._-]+|[._-]+$", "");
                if (token.length() >= 2) features.add(token);
            } else {
                i++;
            }
        }
        return features;
    }

    private static void addCjkBigrams(StringBuilder run, Set<String> out) {
        if (run.length() < 2) return;
        for (int j = 0; j < run.length() - 1; j++) {
            out.add(run.substring(j, j + 2));
        }
    }

    private static boolean isCjkChar(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    private static double computePhraseOverlap(KnowledgeChunk chunk, Set<String> queryFeatures) {
        if (queryFeatures.isEmpty()) return 0.0;
        String title = chunk.getDocumentTitle() == null ? "" : chunk.getDocumentTitle().toLowerCase(java.util.Locale.ROOT);
        String body = chunk.getContent() == null ? "" : chunk.getContent().toLowerCase(java.util.Locale.ROOT);
        int hits = 0;
        for (String feature : queryFeatures) {
            if (body.contains(feature) || title.contains(feature)) {
                hits++;
            }
        }
        return (double) hits / queryFeatures.size();
    }

    private double computeFreshnessScore(KnowledgeChunk chunk,
                                         DocumentMetaPort.DocumentMeta meta,
                                         boolean isTimeRelated) {
        LocalDateTime updatedAt = chunk.getUpdatedAt();
        if (updatedAt == null && meta != null) {
            updatedAt = meta.updatedAt();
        }
        if (updatedAt == null) {
            return 0.5;
        }

        long daysSinceUpdate = java.time.temporal.ChronoUnit.DAYS.between(
                updatedAt, LocalDateTime.now()
        );

        double baseScore;
        if (daysSinceUpdate <= 7) {
            baseScore = 1.0;
        } else if (daysSinceUpdate <= 30) {
            baseScore = 0.7;
        } else {
            baseScore = 0.3;
        }

        return isTimeRelated ? Math.min(1.0, baseScore * 1.2) : baseScore;
    }

    private double resolveDocWeight(KnowledgeChunk chunk,
                                    DocumentMetaPort.DocumentMeta meta,
                                    Map<Long, Double> userDocWeights) {
        if (userDocWeights != null) {
            Double w = userDocWeights.get(chunk.getDocumentId());
            if (w != null) {
                return w;
            }
        }
        if (meta != null && meta.weight() > 0) {
            return meta.weight();
        }
        return 1.0;
    }

    private Map<Long, DocumentMetaPort.DocumentMeta> loadDocumentMetas(List<KnowledgeChunk> chunks) {
        if (documentMetaPort == null) {
            return Map.of();
        }
        try {
            Set<Long> ids = chunks.stream()
                    .map(KnowledgeChunk::getDocumentId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            if (ids.isEmpty()) {
                return Map.of();
            }
            Map<Long, DocumentMetaPort.DocumentMeta> metas = documentMetaPort.loadAll(ids);
            return metas != null ? metas : Map.of();
        } catch (Exception e) {
            log.warn("[ChunkReranker] 文档元数据加载失败，按默认权重继续：{}", e.toString());
            return Map.of();
        }
    }

    /**
     * 位置得分（在文档中的位置）
     * - 前 25%：1.0
     * - 25-50%：0.8
     * - 50-75%：0.6
     * - 75%+：0.4
     */
    private double computePositionScore(KnowledgeChunk chunk, DocumentMetaPort.DocumentMeta meta) {
        if (chunk.getChunkIndex() == null || chunk.getChunkIndex() < 0) {
            return 0.7;
        }

        int totalChunks = (meta != null && meta.totalChunks() > 0) ? meta.totalChunks() : 30;
        if (totalChunks <= 1) {
            return 1.0;
        }
        double position = (double) chunk.getChunkIndex() / totalChunks;

        if (position < 0.25) {
            return 1.0;
        } else if (position < 0.5) {
            return 0.8;
        } else if (position < 0.75) {
            return 0.6;
        } else {
            return 0.4;
        }
    }

    static QueryIntent detectIntent(String query) {
        if (query == null || query.isBlank()) {
            return QueryIntent.GENERAL;
        }
        String q = query.trim().toLowerCase();
        if (q.matches(".*(?:代码|示例|写法|怎么实现|snippet|example|code|demo|怎么写).*")) {
            return QueryIntent.CODE_EXAMPLE;
        }
        if (q.matches(".*(?:区别|对比|差异|优缺点|不同|vs|versus|相比|异同).*")) {
            return QueryIntent.COMPARISON;
        }
        if (q.matches(".*(?:什么是|定义|概念|含义|介绍|简介|原理是什么|是什么).*")) {
            return QueryIntent.DEFINITION;
        }
        return QueryIntent.GENERAL;
    }

    /**
     * 长度得分（偏好中等长度 chunk）
     * - 300-700 字：1.0
     * - 100-300 或 700-1000 字：0.8
     * - <100 或 >1000 字：0.5
     */
    private double computeLengthScore(KnowledgeChunk chunk) {
        if (chunk.getContent() == null || chunk.getContent().isBlank()) {
            return 0.7;
        }

        int length = chunk.getContent().length();

        if (length >= 300 && length <= 700) {
            return 1.0;
        } else if ((length >= 100 && length < 300) || (length > 700 && length <= 1000)) {
            return 0.8;
        } else {
            return 0.5;
        }
    }

    public List<KnowledgeChunk> rerankByIntent(List<KnowledgeChunk> chunks, QueryIntent intent) {
        return chunks.stream()
                .sorted((a, b) -> {
                    double scoreA = computeIntentScore(a, intent);
                    double scoreB = computeIntentScore(b, intent);
                    return Double.compare(scoreB, scoreA);
                })
                .toList();
    }

    private double computeIntentScore(KnowledgeChunk chunk, QueryIntent intent) {
        return switch (intent) {
            case DEFINITION -> {
                double scoreA = chunk.getChunkIndex() != null ? Math.max(0, 1.0 - chunk.getChunkIndex() * 0.1) : 0.7;
                double scoreB = chunk.getContent() != null ? Math.max(0, 1.0 - (chunk.getContent().length() - 300) / 1000.0) : 0.5;
                yield scoreA * 0.6 + scoreB * 0.4;
            }
            case COMPARISON -> {
                double score = chunk.getContent() != null ? Math.min(1.0, chunk.getContent().length() / 1000.0) : 0.5;
                yield score;
            }
            case CODE_EXAMPLE -> {
                boolean isCode = "code_block".equals(chunk.getChunkType());
                yield isCode ? 1.0 : 0.3;
            }
            case GENERAL -> 0.5;
        };
    }

    public enum QueryIntent {
        DEFINITION,
        COMPARISON,
        CODE_EXAMPLE,
        GENERAL
    }

    private record RankedChunk(KnowledgeChunk chunk, double score) {}
}
