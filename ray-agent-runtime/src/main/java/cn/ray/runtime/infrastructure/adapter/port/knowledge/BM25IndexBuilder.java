package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.KeywordIndexPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * BM25 索引构建器 - 文档入库完成后异步/同步构建倒排索引
 *
 * <p>流程：删除旧倒排项 → 逐 chunk 分词统计 TF → 批量写入 bm25_index → 全量重算 document_stats(IDF)。
 *
 * <p>索引与分块在同一入库事务内提交，成功任务代表两路检索数据均已就绪。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BM25IndexBuilder implements KeywordIndexPort {

    private final Bm25IndexRepository bm25IndexRepository;
    private final DocumentChunkRepository<DocumentChunkEntity> chunkRepository;

    /**
     * 为某文档重建 BM25 索引（幂等，可重复调用）
     *
     * @return 写入的倒排项数量
     */
    @Override
    @Transactional
    public int rebuild(Long documentId, Long userId) {
        if (documentId == null || userId == null) {
            return 0;
        }
        bm25IndexRepository.lockUser(userId);
        java.util.Set<String> affectedTerms = new java.util.LinkedHashSet<>(
                bm25IndexRepository.findTermsByDocumentId(documentId));
        bm25IndexRepository.deleteByDocumentId(documentId);

        List<DocumentChunkEntity> chunks = chunkRepository.findByDocumentId(documentId);
        List<Bm25IndexRepository.TermRow> rows = new ArrayList<>();
        for (DocumentChunkEntity chunk : chunks) {
            if (chunk.getId() == null || chunk.getContent() == null) {
                continue;
            }
            Map<String, Integer> freq = Bm25Tokenizer.termFrequency(chunk.getContent());
            for (Map.Entry<String, Integer> entry : freq.entrySet()) {
                affectedTerms.add(entry.getKey());
                rows.add(new Bm25IndexRepository.TermRow(
                        chunk.getId(), userId, entry.getKey(), entry.getValue()));
            }
        }
        bm25IndexRepository.saveAll(rows);
        bm25IndexRepository.rebuildDocumentStats(userId, affectedTerms);
        log.info("[BM25] docId={} 索引重建完成：{} chunks → {} 倒排项", documentId, chunks.size(), rows.size());
        return rows.size();
    }

    @Override
    @Transactional
    public void deleteByDocumentId(Long documentId) {
        if (documentId == null) {
            return;
        }
        Long userId = bm25IndexRepository.findUserIdByDocumentId(documentId);
        List<String> removedTerms = userId == null ? List.of() : bm25IndexRepository.findTermsByDocumentId(documentId);
        if (userId != null) {
            bm25IndexRepository.lockUser(userId);
        }
        bm25IndexRepository.deleteByDocumentId(documentId);
        if (userId != null && !removedTerms.isEmpty()) {
            bm25IndexRepository.rebuildDocumentStats(userId, removedTerms);
        }
    }
}
