package cn.ray.runtime.evaluation;

import cn.ray.runtime.infrastructure.adapter.port.knowledge.Bm25Tokenizer;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 评测专用内存倒排表，生产分词、BM25 打分和 RRF 仍使用项目实现。 */
final class CorpusBm25Index extends Bm25IndexRepository {
    private record Indexed(RagBaselineEvaluationTest.Passage passage, Map<String, Integer> terms, int length) {}
    private final List<Indexed> chunks;

    CorpusBm25Index(List<RagBaselineEvaluationTest.Passage> passages) {
        super(null);
        chunks = passages.stream().map(passage -> {
            var terms = Bm25Tokenizer.termFrequency(passage.text());
            return new Indexed(passage, terms, terms.values().stream().mapToInt(Integer::intValue).sum());
        }).toList();
    }

    @Override public long countChunks(Long userId) { return userId == 1L ? chunks.size() : 0; }

    @Override public double averageChunkLength(Long userId) {
        return userId == 1L ? chunks.stream().mapToInt(Indexed::length).average().orElse(1) : 1;
    }

    @Override public CorpusStats corpusStats(Long userId) {
        return new CorpusStats(countChunks(userId), averageChunkLength(userId));
    }

    @Override public List<PostingHit> searchPostingHits(Long userId, Collection<String> terms, Collection<String> scopeTags) {
        return searchHits(userId, terms, scopeTags).stream().map(hit ->
                new PostingHit(hit.chunkId(), hit.documentId(), hit.term(), hit.tf(), hit.chunkLength())).toList();
    }

    @Override public Map<Long, ChunkPayload> loadChunkPayloads(Collection<Long> chunkIds) {
        return chunks.stream().filter(chunk -> chunkIds.contains(chunk.passage().id()))
                .collect(Collectors.toMap(chunk -> chunk.passage().id(), chunk -> new ChunkPayload(
                        chunk.passage().id(), chunk.passage().id(), chunk.passage().title(), chunk.passage().text(), 0)));
    }

    @Override public Map<String, Integer> documentFrequency(Long userId, Collection<String> terms) {
        if (userId != 1L) return Map.of();
        return terms.stream().collect(Collectors.toMap(term -> term,
                term -> (int) chunks.stream().filter(chunk -> chunk.terms().containsKey(term)).count()));
    }

    @Override public List<TermHit> searchHits(Long userId, Collection<String> terms, Collection<String> scopeTags) {
        if (userId != 1L || (scopeTags != null && !scopeTags.isEmpty() && !scopeTags.contains("repo-docs"))) return List.of();
        List<TermHit> hits = new ArrayList<>();
        for (Indexed chunk : chunks) {
            for (String term : terms) {
                Integer tf = chunk.terms().get(term);
                if (tf != null) hits.add(new TermHit(chunk.passage().id(), chunk.passage().id(), term, tf,
                        chunk.length(), chunk.passage().title(), chunk.passage().text(), 0));
            }
        }
        return hits;
    }
}
