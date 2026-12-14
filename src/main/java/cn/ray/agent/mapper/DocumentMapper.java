package cn.ray.agent.mapper;

import cn.ray.agent.entity.DocumentEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface DocumentMapper {

    int insertDocument(DocumentEntity doc);

    DocumentEntity findById(@Param("id") Long id);

    DocumentEntity findByIdIncludingDeleted(@Param("id") Long id);

    DocumentEntity findByUserIdAndTitle(@Param("userId") Long userId, @Param("title") String title);

    long countActiveByUserId(@Param("userId") Long userId);

    long countPageByUserId(@Param("userId") Long userId, @Param("keyword") String keyword);

    List<DocumentEntity> findPageByUserId(@Param("userId") Long userId,
                                          @Param("keyword") String keyword,
                                          @Param("offset") int offset,
                                          @Param("limit") int limit);

    List<String> listDistinctTagsByUserId(@Param("userId") Long userId);

    int prepareForIngest(@Param("id") Long id,
                         @Param("fileName") String fileName,
                         @Param("tag") String tag,
                         @Param("status") String status);

    int markReady(@Param("id") Long id,
                  @Param("expectedVersion") Long expectedVersion,
                  @Param("fullText") String fullText,
                  @Param("charCount") int charCount,
                  @Param("docType") String docType,
                  @Param("chunkCount") int chunkCount,
                  @Param("totalTokens") long totalTokens);

    int markFailed(@Param("id") Long id,
                   @Param("expectedVersion") Long expectedVersion,
                   @Param("errorMessage") String errorMessage);

    int softDelete(@Param("id") Long id, @Param("userId") Long userId);
}
