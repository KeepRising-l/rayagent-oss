package cn.ray.agent.mapper;

import cn.ray.agent.entity.EvolutionTaskEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface EvolutionTaskMapper {

    int insertTask(EvolutionTaskEntity task);

    EvolutionTaskEntity findById(@Param("id") String id);

    EvolutionTaskEntity findByIdempotentKey(@Param("idempotentKey") String idempotentKey);

    List<EvolutionTaskEntity> listByUser(@Param("userId") Long userId, @Param("limit") int limit);

    List<EvolutionTaskEntity> findPendingTasks(@Param("now") LocalDateTime now, @Param("limit") int limit);

    int claimTask(@Param("id") String id,
                  @Param("leaseToken") String leaseToken,
                  @Param("leaseUntil") LocalDateTime leaseUntil,
                  @Param("now") LocalDateTime now);

    int markPublished(@Param("id") String id);

    int markSucceeded(@Param("id") String id,
                      @Param("leaseToken") String leaseToken,
                      @Param("resultSummary") String resultSummary);

    int scheduleRetry(@Param("id") String id,
                      @Param("leaseToken") String leaseToken,
                      @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                      @Param("errorMessage") String errorMessage);

    int markFailed(@Param("id") String id,
                   @Param("leaseToken") String leaseToken,
                   @Param("errorMessage") String errorMessage);
}
