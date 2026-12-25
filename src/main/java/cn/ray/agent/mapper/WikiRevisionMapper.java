package cn.ray.agent.mapper;

import cn.ray.agent.entity.WikiRevisionEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface WikiRevisionMapper {

    int insertRevision(WikiRevisionEntity revision);

    WikiRevisionEntity findByIdAndUser(@Param("id") Long id, @Param("userId") Long userId);

    List<WikiRevisionEntity> listByUser(@Param("userId") Long userId,
                                        @Param("pageId") Long pageId,
                                        @Param("status") String status,
                                        @Param("limit") int limit);

    int updateStatus(@Param("id") Long id,
                     @Param("userId") Long userId,
                     @Param("status") String status,
                     @Param("pageId") Long pageId,
                     @Param("targetVersion") Integer targetVersion);
}
