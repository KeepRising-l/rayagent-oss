package cn.ray.agent.service.kb.rag;

import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.model.RagChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 轻量多特征精排器（ChunkReranker）。
 *
 * 为什么 RRF 粗排之后还要加一层精排？
 * 1. 弥补单字 BM25 丢失词序的短板：比如搜“三次握手”，某段话里恰好散落着“三”、“次”、“握”三个无关单字也会被 BM25 召回；
 *    精排阶段提取双字词组（Bigram：“三次”、“次握”、“握手”）和代码标识符算重合率，把真词组命中的分块顶到第 1 名。
 * 2. 奖励双路共识：语义向量和 BM25 同时命中的分块给予协同加分，压制单路偶发噪声。
 */
@Slf4j
@Component
public class ChunkReranker {

    private final DocumentChunkMapper chunkMapper;

    public ChunkReranker() {
        this(null);
    }

    @Autowired
    public ChunkReranker(DocumentChunkMapper chunkMapper) {
        this.chunkMapper = chunkMapper;
    }

    public List<RagChunk> rerank(List<RagChunk> candidates, String query, int topK) {
        if (candidates == null || candidates.isEmpty() || topK <= 0) {
            return List.of();
        }
        Set<String> queryPhrases = extractPhrasesAndIdentifiers(query);
        double maxRrf = candidates.stream().mapToDouble(RagChunk::getRrfScore).max().orElse(0.0);
        Map<Long, DocumentChunkMapper.DocMetaRow> metas = loadMetas(candidates);

        return candidates.stream()
                .map(chunk -> {
                    double phraseOverlap = computePhraseOverlap(chunk, queryPhrases);
                    double relevance = blendRelevance(chunk, !queryPhrases.isEmpty(), phraseOverlap, maxRrf);
                    double rrfNorm = maxRrf > 0 ? Math.min(1.0, chunk.getRrfScore() / maxRrf) : 0.0;
                    double lengthScore = computeLengthScore(chunk.getContent());

                    DocumentChunkMapper.DocMetaRow meta = metas.get(chunk.getDocumentId());
                    double freshness = computeFreshness(meta == null ? null : meta.updatedAt());
                    double docWeight = (meta != null && meta.docWeight() != null && meta.docWeight() > 0)
                            ? meta.docWeight() : 1.0;

                    double finalScore = (0.62 * relevance
                            + 0.14 * phraseOverlap
                            + 0.10 * rrfNorm
                            + 0.08 * freshness
                            + 0.06 * lengthScore) * docWeight;
                    chunk.setRerankScore(finalScore);
                    return chunk;
                })
                .sorted(Comparator.comparingDouble(RagChunk::getRerankScore).reversed()
                        .thenComparingLong(c -> c.getChunkId() == null ? 0L : c.getChunkId()))
                .limit(topK)
                .toList();
    }

    private double blendRelevance(RagChunk chunk, boolean hasPhrases, double phraseOverlap, double maxRrf) {
        double sim = clamp01(chunk.getSimilarity());
        double kw = clamp01(chunk.getKeywordScore());
        if (sim > 0 && kw > 0) {
            // 双路共识命中：主分占大头 + 副分印证奖励
            double primary = Math.max(sim, kw * 0.90);
            double secondary = Math.min(sim, kw);
            return Math.min(1.0, primary * 0.78 + secondary * 0.22 + 0.05);
        }
        if (sim > 0) {
            return sim;
        }
        if (kw > 0) {
            double factor = hasPhrases ? (0.48 + 0.42 * phraseOverlap) : 0.70;
            return Math.min(0.92, kw * factor);
        }
        return maxRrf > 0 ? Math.min(1.0, (chunk.getRrfScore() / maxRrf) * 0.75) : 0.5;
    }

    static Set<String> extractPhrasesAndIdentifiers(String query) {
        if (query == null || query.isBlank()) {
            return Set.of();
        }
        Set<String> features = new LinkedHashSet<>();
        String lower = query.toLowerCase(Locale.ROOT);
        StringBuilder cjkRun = new StringBuilder();

        int i = 0;
        while (i < lower.length()) {
            char c = lower.charAt(i);
            if (Bm25Tokenizer.isCjk(c)) {
                List<String> charTokens = Bm25Tokenizer.tokenize(String.valueOf(c));
                if (!charTokens.isEmpty()) {
                    cjkRun.append(c);
                } else {
                    flushBigrams(cjkRun, features);
                }
                i++;
            } else {
                flushBigrams(cjkRun, features);
                if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                    int start = i;
                    while (i < lower.length()) {
                        char ch = lower.charAt(i);
                        if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-' || ch == '.') {
                            i++;
                        } else {
                            break;
                        }
                    }
                    String token = lower.substring(start, i).replaceAll("^[._-]+|[._-]+$", "");
                    if (token.length() >= 2) {
                        features.add(token);
                    }
                } else {
                    i++;
                }
            }
        }
        flushBigrams(cjkRun, features);
        return features;
    }

    private static void flushBigrams(StringBuilder run, Set<String> out) {
        if (run.length() >= 2) {
            for (int j = 0; j < run.length() - 1; j++) {
                out.add(run.substring(j, j + 2));
            }
        }
        run.setLength(0);
    }

    private static double computePhraseOverlap(RagChunk chunk, Set<String> phrases) {
        if (phrases.isEmpty()) {
            return 0.0;
        }
        String hay = ((chunk.getDocumentTitle() == null ? "" : chunk.getDocumentTitle())
                + "\n" + (chunk.getContent() == null ? "" : chunk.getContent())).toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String p : phrases) {
            if (hay.contains(p)) {
                matched++;
            }
        }
        return (double) matched / phrases.size();
    }

    private static double computeLengthScore(String content) {
        if (content == null || content.isBlank()) {
            return 0.2;
        }
        int len = content.length();
        if (len < 40) {
            return 0.4;
        }
        double diffRatio = Math.abs(len - 450.0) / 450.0;
        return Math.max(0.3, 1.0 - 0.35 * Math.min(1.5, diffRatio));
    }

    private static double computeFreshness(LocalDateTime updatedAt) {
        if (updatedAt == null) {
            return 0.7;
        }
        long days = Math.max(0, Duration.between(updatedAt, LocalDateTime.now()).toDays());
        return days <= 30 ? 1.0 - (days / 60.0) : 0.5;
    }

    private Map<Long, DocumentChunkMapper.DocMetaRow> loadMetas(List<RagChunk> chunks) {
        if (chunkMapper == null) {
            return Map.of();
        }
        Set<Long> docIds = chunks.stream().map(RagChunk::getDocumentId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (docIds.isEmpty()) {
            return Map.of();
        }
        try {
            return chunkMapper.findDocMetas(docIds).stream()
                    .collect(Collectors.toMap(DocumentChunkMapper.DocMetaRow::documentId, Function.identity(), (a, b) -> a));
        } catch (Exception ignored) {
            return new HashMap<>();
        }
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
