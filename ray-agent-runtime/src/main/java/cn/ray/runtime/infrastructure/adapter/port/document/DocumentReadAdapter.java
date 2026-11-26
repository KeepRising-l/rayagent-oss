package cn.ray.runtime.infrastructure.adapter.port.document;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * 文档读取适配器 - 取文档全文
 *
 * <p>优先读 {@code document.full_text}（RAG V2 入库时落库的完整原文）；
 * 迁移前入库的旧文档该列为空，回退为 {@code document_chunk} 按 chunk_index 拼接。
 * <p>权限：只允许读本人未删除文档，且必须已就绪。
 */
@Component
@RequiredArgsConstructor
public class DocumentReadAdapter implements DocumentReadPort {

    private final DocumentRepository<DocumentEntity> documentRepository;
    private final DocumentChunkRepository<DocumentChunkEntity> chunkRepository;

    @Override
    public DocumentContent read(Long documentId, Long userId) {
        DocumentEntity doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + documentId));

        // 租户隔离：不是本人的文档拒绝读取
        if (!doc.getUserId().equals(userId)) {
            throw new IllegalArgumentException("无权访问该文档: " + documentId);
        }
        // 未就绪的文档没有完整内容可读（PARSING / FAILED）
        if (!"READY".equals(doc.getStatus())) {
            throw new IllegalStateException("文档尚未就绪，无法读取: " + documentId);
        }

        String fullText = doc.getFullText();
        if (fullText == null || fullText.isBlank()) {
            // 旧数据回退：按 chunkIndex 升序拼接，保证阅读顺序与入库切分顺序一致
            fullText = chunkRepository.findByDocumentId(documentId).stream()
                    .sorted(Comparator.comparingInt(DocumentChunkEntity::getChunkIndex))
                    .map(DocumentChunkEntity::getContent)
                    .reduce("", (a, b) -> a.isEmpty() ? b : a + "\n\n" + b);
        }

        return new DocumentContent(doc.getId(), doc.getTitle(), fullText);
    }

    @Override
    public List<ChunkNeighbor> readNeighbors(Long documentId, Long userId, int centerChunkIndex,
                                             int window, Collection<String> scopeTags) {
        if (documentId == null || userId == null || centerChunkIndex < 0) {
            throw new IllegalArgumentException("无效的文档或分块序号");
        }
        DocumentEntity doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + documentId));
        if (!doc.getUserId().equals(userId) || Boolean.TRUE.equals(doc.getIsDeleted())) {
            throw new IllegalArgumentException("无权访问该文档: " + documentId);
        }
        if (!"READY".equals(doc.getStatus())) {
            throw new IllegalStateException("文档尚未就绪，无法读取: " + documentId);
        }
        if (scopeTags != null && !scopeTags.isEmpty()) {
            String docTag = doc.getTag();
            if (docTag == null || !scopeTags.contains(docTag)) {
                throw new IllegalArgumentException("文档不在当前会话检索作用域内: " + documentId);
            }
        }
        int safeWindow = Math.max(0, Math.min(2, window));
        int from = Math.max(0, centerChunkIndex - safeWindow);
        int to = centerChunkIndex + safeWindow;
        return chunkRepository.findByDocumentIdAndChunkIndexBetween(documentId, userId, from, to).stream()
                .sorted(Comparator.comparingInt(DocumentChunkEntity::getChunkIndex))
                .map(c -> new ChunkNeighbor(c.getId(), doc.getId(), doc.getTitle(),
                        c.getChunkIndex(), c.getContent(), c.getChunkType()))
                .toList();
    }
}
