package cn.ray.agent.mapper;

import cn.ray.agent.entity.KnowledgeGapEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface KnowledgeGapMapper {

    int insertGap(KnowledgeGapEntity gap);

    KnowledgeGapEntity findByIdAndUser(@Param("id") Long id, @Param("userId") Long userId);

    List<KnowledgeGapEntity> listByUser(@Param("userId") Long userId,
                                        @Param("status") String status,
                                        @Param("limit") int limit);

    int markResolved(@Param("id") Long id,
                     @Param("userId") Long userId,
                     @Param("userFeedback") String userFeedback,
                     @Param("resolvedRevisionId") Long resolvedRevisionId);
}
