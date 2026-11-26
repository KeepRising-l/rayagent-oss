package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.model.VectorSearchResult;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识检索适配器 - 实现 domain 的 KnowledgeSearchPort
 *
 * 组合两个端口完成检索：
 * 1. EmbeddingPort：把查询文本变成向量
 * 2. DocumentChunkRepository：pgvector 余弦相似度检索（TopK + 阈值）
 *
 * topK / minScore 由调用方传入，适配器只负责向量化和执行检索。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeSearchAdapter implements KnowledgeSearchPort {

    private final EmbeddingPort embeddingPort;
    private final DocumentChunkRepository<DocumentChunkEntity> chunkRepository;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    @Override
    public List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                       java.util.Collection<String> scopeTags) {
        return search(query, topK, minScore, userId, scopeTags, null);
    }

    @Override
    public List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                       java.util.Collection<String> scopeTags, Long documentId) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (systemConfigService != null && !systemConfigService.isToolEnabled("rag_search")) {
            log.info("[KnowledgeSearch] rag_search 已被管理员停用，跳过检索");
            return List.of();
        }
        float[] queryVector = embeddingPort.embed(query);
        List<VectorSearchResult> results = documentId == null
                ? chunkRepository.searchByVector(queryVector, userId, topK, minScore, scopeTags)
                : chunkRepository.searchByVector(queryVector, userId, topK, minScore, scopeTags, documentId);
        log.info("[KnowledgeSearch] queryChars={}, topK={}, minScore={}, docId={}, 命中 {} 条",
                query.length(), topK, minScore, documentId, results.size());
        return results.stream()
                .map(r -> KnowledgeChunk.builder()
                        .chunkId(r.getChunkId())
                        .documentId(r.getDocumentId())
                        .documentTitle(r.getDocumentTitle())
                        .content(r.getContent())
                        .chunkIndex(r.getChunkIndex())
                        .similarity(r.getSimilarity())
                        .build())
                .toList();
    }
}
