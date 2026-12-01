package cn.ray.agent.mapper;

import cn.ray.agent.entity.Bm25TermEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

@Mapper
public interface Bm25IndexMapper {

    int deleteByDocumentId(@Param("documentId") Long documentId);

    int batchInsertTerms(@Param("terms") List<Bm25TermEntity> terms);

    record CorpusStats(long totalChunks, double avgChunkLength) {}

    record TermDfRow(String term, int df) {}

    /** 延迟物化第 1 阶段：只查轻量数值与词项列，不搬运长文本 content */
    record PostingHit(long chunkId, long documentId, String term, int tf, int chunkLength) {}

    /** 延迟物化第 2 阶段：仅对打分胜出的 Top-K chunkId 批量回表拉取正文与标题 */
    record ChunkPayload(long chunkId, long documentId, String documentTitle, String content, int chunkIndex) {}

    CorpusStats getCorpusStats(@Param("userId") Long userId);

    List<TermDfRow> listDocumentFrequencies(@Param("userId") Long userId,
                                            @Param("terms") Collection<String> terms);

    List<PostingHit> searchPostings(@Param("userId") Long userId,
                                    @Param("terms") Collection<String> terms,
                                    @Param("scopeTags") Collection<String> scopeTags);

    List<ChunkPayload> loadChunkPayloads(@Param("chunkIds") Collection<Long> chunkIds);
}
