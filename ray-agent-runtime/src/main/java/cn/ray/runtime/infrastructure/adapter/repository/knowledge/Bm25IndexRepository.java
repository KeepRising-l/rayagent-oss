package cn.ray.runtime.infrastructure.adapter.repository.knowledge;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * BM25 倒排索引仓储 - 读写 bm25_index / document_stats 两张表
 *
 * <p>支持<strong>延迟物化（Late Materialization）</strong>：
 * <ol>
 *   <li>先通过 {@link #corpusStats(Long)} 单次聚合拿到语料库规模 N 与平均块长 avgdl；</li>
 *   <li>再通过 {@link #searchPostingHits(Long, Collection, Collection)} 仅拉取轻量级倒排打分列
 *       {@code (chunk_id, document_id, term, tf, chunk_length)}，不搬运大字段 {@code content}；</li>
 *   <li>内存完成 Okapi BM25 打分并截断 Top-K 后，仅对胜出的 Top-K {@code chunk_id} 调用
 *       {@link #loadChunkPayloads(Collection)} 批量回表物化正文与文档标题。</li>
 * </ol>
 */
@Repository
@RequiredArgsConstructor
public class Bm25IndexRepository {

    /** 单次批量写入的分批大小 */
    private static final int BATCH_SIZE = 500;

    private final JdbcTemplate jdbcTemplate;

    /** 同一用户的索引统计串行更新；调用方必须处于事务内。 */
    public void lockUser(Long userId) {
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(?)", (rs, row) -> 0, userId);
    }

    /** 倒排索引一行：某 chunk 中某词项的词频 */
    public record TermRow(long chunkId, long userId, String term, int tf) {
    }

    /** 语料库统计信息：总分块数 N 与平均分块词数 avgdl */
    public record CorpusStats(long totalChunks, double avgChunkLength) {
    }

    /** 延迟物化第一阶段：轻量级倒排命中行（不含正文与标题大字段） */
    public record PostingHit(long chunkId, long documentId, String term, int tf, int chunkLength) {
    }

    /** 延迟物化第二阶段：Top-K 胜出分块的正文与文档元数据 */
    public record ChunkPayload(long chunkId, long documentId, String documentTitle,
                               String content, Integer chunkIndex) {
    }

    /** 兼容旧接口的完整命中行 */
    public record TermHit(long chunkId, long documentId, String term, int tf, int chunkLength,
                          String documentTitle, String content, Integer chunkIndex) {
    }

    /**
     * 单次查询返回该用户的 chunk 总数与平均 chunk 长度，减少一次数据库往返与全表分组扫描。
     * 当子类（如评测内存索引）未注入 JdbcTemplate 时自动回退调用 countChunks / averageChunkLength。
     */
    public CorpusStats corpusStats(Long userId) {
        if (jdbcTemplate == null) {
            long total = countChunks(userId);
            if (total <= 0) {
                return new CorpusStats(0L, 1.0);
            }
            double avg = averageChunkLength(userId);
            return new CorpusStats(total, avg <= 0 ? 1.0 : avg);
        }
        return jdbcTemplate.query(
                "SELECT COUNT(*) AS total_chunks, COALESCE(AVG(len), 1.0) AS avg_len "
                        + "FROM (SELECT SUM(tf) AS len FROM bm25_index WHERE user_id = ? GROUP BY chunk_id) t",
                (rs, rowNum) -> {
                    long total = rs.getLong("total_chunks");
                    double avg = rs.getDouble("avg_len");
                    return new CorpusStats(total, avg <= 0 ? 1.0 : avg);
                }, userId).stream().findFirst().orElse(new CorpusStats(0L, 1.0));
    }

    /** 查询某文档已建索引所属的用户 ID（供覆盖/删除倒排项前定位统计归属用户） */
    public Long findUserIdByDocumentId(Long documentId) {
        if (jdbcTemplate == null || documentId == null) return null;
        return jdbcTemplate.query(
                "SELECT user_id FROM bm25_index WHERE chunk_id IN (SELECT id FROM document_chunk WHERE document_id = ?) LIMIT 1",
                (rs, rowNum) -> rs.getLong("user_id"), documentId).stream().findFirst().orElse(null);
    }

    /** 查询某文档当前已建索引的所有不重复词项（用于增量更新 document_stats） */
    public List<String> findTermsByDocumentId(Long documentId) {
        if (jdbcTemplate == null || documentId == null) return List.of();
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT term FROM bm25_index WHERE chunk_id IN (SELECT id FROM document_chunk WHERE document_id = ?)",
                String.class, documentId);
    }

    /** 删除某文档的全部倒排项（覆盖上传/删除文档时调用） */
    public int deleteByDocumentId(Long documentId) {
        return jdbcTemplate.update(
                "DELETE FROM bm25_index WHERE chunk_id IN (SELECT id FROM document_chunk WHERE document_id = ?)",
                documentId);
    }

    /** 批量写入倒排项 */
    public void saveAll(List<TermRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO bm25_index (chunk_id, user_id, term, tf) VALUES (?, ?, ?, ?)";
        jdbcTemplate.batchUpdate(sql, rows, BATCH_SIZE, (ps, row) -> {
            ps.setLong(1, row.chunkId());
            ps.setLong(2, row.userId());
            ps.setString(3, row.term());
            ps.setInt(4, row.tf());
        });
    }

    /** 该用户的 chunk 总数（BM25 语料规模 N） */
    public long countChunks(Long userId) {
        Long n = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT chunk_id) FROM bm25_index WHERE user_id = ?", Long.class, userId);
        return n == null ? 0 : n;
    }

    /** 该用户的平均 chunk 长度（按词数，BM25 的 avgdl） */
    public double averageChunkLength(Long userId) {
        Double avg = jdbcTemplate.queryForObject(
                "SELECT AVG(len) FROM (SELECT SUM(tf) AS len FROM bm25_index WHERE user_id = ? GROUP BY chunk_id) t",
                Double.class, userId);
        return avg == null || avg <= 0 ? 1.0 : avg;
    }

    /** 词项 → 包含该词项的 chunk 数（document frequency） */
    public Map<String, Integer> documentFrequency(Long userId, Collection<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return Map.of();
        }
        List<String> termList = List.copyOf(terms);
        String placeholders = String.join(",", Collections.nCopies(termList.size(), "?"));
        String sql = "SELECT term, doc_count FROM document_stats WHERE user_id = ? AND term IN (" + placeholders + ")";
        Object[] args = new Object[termList.size() + 1];
        args[0] = userId;
        for (int i = 0; i < termList.size(); i++) {
            args[i + 1] = termList.get(i);
        }
        Map<String, Integer> result = new HashMap<>();
        jdbcTemplate.query(sql, rs -> {
            result.put(rs.getString("term"), rs.getInt("doc_count"));
        }, args);
        return result;
    }

    /**
     * 延迟物化第一阶段：仅召回倒排索引打分所需的整型/词项列 {@code (chunk_id, document_id, term, tf, chunk_length)}，
     * 避免对同一 chunk 的多个命中词项重复跨网络传输 {@code dc.content} 大文本。
     */
    public List<PostingHit> searchPostingHits(Long userId, Collection<String> terms, Collection<String> scopeTags) {
        return searchPostingHits(userId, terms, scopeTags, null);
    }

    public List<PostingHit> searchPostingHits(Long userId, Collection<String> terms, Collection<String> scopeTags, Long documentId) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        List<String> termList = List.copyOf(terms);
        String termPlaceholders = String.join(",", Collections.nCopies(termList.size(), "?"));

        boolean hasScope = scopeTags != null && !scopeTags.isEmpty();
        List<String> tagList = hasScope ? List.copyOf(scopeTags) : List.of();
        String scopeClause = hasScope
                ? " AND d.tag IN (" + String.join(",", Collections.nCopies(tagList.size(), "?")) + ")"
                : "";
        String docClause = documentId != null ? " AND dc.document_id = ?" : "";

        String sql = """
            WITH matched AS (
                SELECT b.chunk_id, dc.document_id, b.term, b.tf
                FROM bm25_index b
                JOIN document_chunk dc ON dc.id = b.chunk_id
                JOIN document d ON d.id = dc.document_id
                WHERE b.user_id = ?
                  AND b.term IN (""" + termPlaceholders + """
                )
                  AND d.is_deleted = false
                  AND d.status = 'READY'
                """ + scopeClause + docClause + """
            ),
            lengths AS (
                SELECT b2.chunk_id, SUM(b2.tf) AS chunk_length
                FROM bm25_index b2
                WHERE b2.chunk_id IN (SELECT DISTINCT chunk_id FROM matched)
                GROUP BY b2.chunk_id
            )
            SELECT m.chunk_id, m.document_id, m.term, m.tf, COALESCE(l.chunk_length, m.tf) AS chunk_length
            FROM matched m
            JOIN lengths l ON l.chunk_id = m.chunk_id
            """;

        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(termList);
        args.addAll(tagList);
        if (documentId != null) {
            args.add(documentId);
        }

        return jdbcTemplate.query(sql, (rs, rowNum) -> new PostingHit(
                rs.getLong("chunk_id"),
                rs.getLong("document_id"),
                rs.getString("term"),
                rs.getInt("tf"),
                rs.getInt("chunk_length")
        ), args.toArray());
    }

    /**
     * 延迟物化第二阶段：仅对 BM25 打分胜出的 Top-K {@code chunk_id} 批量回表读取正文与标题。
     */
    public Map<Long, ChunkPayload> loadChunkPayloads(Collection<Long> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = chunkIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = """
            SELECT dc.id AS chunk_id, dc.document_id, d.title AS document_title,
                   dc.content, dc.chunk_index
            FROM document_chunk dc
            JOIN document d ON d.id = dc.document_id
            WHERE dc.id IN (""" + placeholders + ")";
        Map<Long, ChunkPayload> result = new HashMap<>(ids.size() * 2);
        jdbcTemplate.query(sql, rs -> {
            long chunkId = rs.getLong("chunk_id");
            result.put(chunkId, new ChunkPayload(
                    chunkId,
                    rs.getLong("document_id"),
                    rs.getString("document_title"),
                    rs.getString("content"),
                    (Integer) rs.getObject("chunk_index")
            ));
        }, ids.toArray());
        return result;
    }

    /**
     * 兼容旧接口：返回命中查询词项的完整行（附带正文）
     */
    public List<TermHit> searchHits(Long userId, Collection<String> terms, Collection<String> scopeTags) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        List<String> termList = List.copyOf(terms);
        String termPlaceholders = String.join(",", Collections.nCopies(termList.size(), "?"));

        boolean hasScope = scopeTags != null && !scopeTags.isEmpty();
        List<String> tagList = hasScope ? List.copyOf(scopeTags) : List.of();
        String scopeClause = hasScope
                ? " AND d.tag IN (" + String.join(",", Collections.nCopies(tagList.size(), "?")) + ")"
                : "";

        String sql = """
            WITH matched AS (
                SELECT b.chunk_id, dc.document_id, b.term, b.tf, dc.content, dc.chunk_index, d.title AS document_title
                FROM bm25_index b
                JOIN document_chunk dc ON dc.id = b.chunk_id
                JOIN document d ON d.id = dc.document_id
                WHERE b.user_id = ?
                  AND b.term IN (""" + termPlaceholders + """
                )
                  AND d.is_deleted = false
                  AND d.status = 'READY'
                """ + scopeClause + """
            ),
            chunk_lengths AS (
                SELECT b2.chunk_id, SUM(b2.tf) AS chunk_length
                FROM bm25_index b2
                WHERE b2.chunk_id IN (SELECT DISTINCT chunk_id FROM matched)
                GROUP BY b2.chunk_id
            )
            SELECT m.chunk_id, m.document_id, m.term, m.tf, m.content, m.chunk_index, m.document_title,
                   cl.chunk_length
            FROM matched m
            JOIN chunk_lengths cl ON cl.chunk_id = m.chunk_id
            """;

        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(termList);
        args.addAll(tagList);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new TermHit(
                rs.getLong("chunk_id"),
                rs.getLong("document_id"),
                rs.getString("term"),
                rs.getInt("tf"),
                rs.getInt("chunk_length"),
                rs.getString("document_title"),
                rs.getString("content"),
                (Integer) rs.getObject("chunk_index")
        ), args.toArray());
    }

    /**
     * 增量更新某用户受影响词项的 document_stats（IDF 统计）；若未指定受影响词项则回退全量重建
     */
    public void rebuildDocumentStats(Long userId, Collection<String> affectedTerms) {
        if (affectedTerms == null) {
            rebuildDocumentStats(userId);
            return;
        }
        if (affectedTerms.isEmpty()) {
            syncTotalDocsOrClearIfEmpty(userId);
            return;
        }
        if (affectedTerms.size() > 2000) {
            rebuildDocumentStats(userId);
            return;
        }
        long totalChunks = countChunks(userId);
        if (totalChunks == 0) {
            jdbcTemplate.update("DELETE FROM document_stats WHERE user_id = ?", userId);
            return;
        }
        List<String> termList = affectedTerms.stream().filter(Objects::nonNull).distinct().toList();
        if (termList.isEmpty()) {
            syncTotalDocs(userId, totalChunks);
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(termList.size(), "?"));
        List<Object> deleteArgs = new ArrayList<>(termList.size() + 1);
        deleteArgs.add(userId);
        deleteArgs.addAll(termList);
        jdbcTemplate.update("DELETE FROM document_stats WHERE user_id = ? AND term IN (" + placeholders + ")",
                deleteArgs.toArray());

        List<Object> insertArgs = new ArrayList<>(termList.size() + 2);
        insertArgs.add(totalChunks);
        insertArgs.add(userId);
        insertArgs.addAll(termList);
        jdbcTemplate.update("""
            INSERT INTO document_stats (user_id, term, doc_count, total_docs, updated_at)
            SELECT user_id, term, COUNT(DISTINCT chunk_id), ?, now()
            FROM bm25_index
            WHERE user_id = ? AND term IN (""" + placeholders + """
            )
            GROUP BY user_id, term
            """, insertArgs.toArray());
        syncTotalDocs(userId, totalChunks);
    }

    private void syncTotalDocsOrClearIfEmpty(Long userId) {
        long totalChunks = countChunks(userId);
        if (totalChunks == 0) {
            jdbcTemplate.update("DELETE FROM document_stats WHERE user_id = ?", userId);
        } else {
            syncTotalDocs(userId, totalChunks);
        }
    }

    private void syncTotalDocs(Long userId, long totalChunks) {
        jdbcTemplate.update(
                "UPDATE document_stats SET total_docs = ?, updated_at = now() WHERE user_id = ? AND total_docs <> ?",
                totalChunks, userId, totalChunks);
    }

    /**
     * 重建某用户的 document_stats（IDF 统计）
     */
    public void rebuildDocumentStats(Long userId) {
        jdbcTemplate.update("DELETE FROM document_stats WHERE user_id = ?", userId);
        long totalChunks = countChunks(userId);
        if (totalChunks == 0) {
            return;
        }
        jdbcTemplate.update("""
            INSERT INTO document_stats (user_id, term, doc_count, total_docs, updated_at)
            SELECT user_id, term, COUNT(DISTINCT chunk_id), ?, now()
            FROM bm25_index
            WHERE user_id = ?
            GROUP BY user_id, term
            """, totalChunks, userId);
    }
}
