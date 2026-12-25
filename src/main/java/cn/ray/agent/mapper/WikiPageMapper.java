package cn.ray.agent.mapper;

import cn.ray.agent.entity.WikiPageEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface WikiPageMapper {

    int insertPage(WikiPageEntity page);

    WikiPageEntity findByIdAndUser(@Param("id") Long id, @Param("userId") Long userId);

    WikiPageEntity findByUserAndSlug(@Param("userId") Long userId, @Param("slug") String slug);

    List<WikiPageEntity> listByUser(@Param("userId") Long userId,
                                    @Param("domain") String domain,
                                    @Param("keyword") String keyword,
                                    @Param("sortBy") String sortBy,
                                    @Param("limit") int limit);

    List<WikiPageEntity> searchByVector(@Param("userId") Long userId,
                                        @Param("queryVector") String queryVector,
                                        @Param("limit") int limit);

    List<WikiPageEntity> searchByKeywords(@Param("userId") Long userId,
                                          @Param("tokens") List<String> tokens,
                                          @Param("limit") int limit);

    /**
     * CAS 乐观锁更新：仅当 version 匹配时才写入新内容并自增 version。
     */
    int updatePageWithCas(@Param("id") Long id,
                          @Param("userId") Long userId,
                          @Param("expectedVersion") int expectedVersion,
                          @Param("title") String title,
                          @Param("domain") String domain,
                          @Param("summary") String summary,
                          @Param("contentMd") String contentMd,
                          @Param("summaryEmbeddingText") String summaryEmbeddingText,
                          @Param("linksJson") String linksJson,
                          @Param("tagsJson") String tagsJson,
                          @Param("sourceDocIds") String sourceDocIds,
                          @Param("sourceSessionIds") String sourceSessionIds,
                          @Param("askIncrement") int askIncrement);

    int patchUserMetadata(@Param("id") Long id,
                          @Param("userId") Long userId,
                          @Param("title") String title,
                          @Param("domain") String domain,
                          @Param("contentMd") String contentMd,
                          @Param("masteryStatus") String masteryStatus);

    int softDelete(@Param("id") Long id, @Param("userId") Long userId);

    int incrementAskCount(@Param("id") Long id, @Param("userId") Long userId);
}
