package cn.ray.agent.mapper;

import cn.ray.agent.entity.IngestionTaskEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface IngestionTaskMapper {

    int insertTask(IngestionTaskEntity task);

    IngestionTaskEntity findById(@Param("id") String id);

    IngestionTaskEntity findLatestByDocumentId(@Param("documentId") Long documentId,
                                               @Param("userId") Long userId);

    List<IngestionTaskEntity> findLatestByDocumentIds(@Param("userId") Long userId,
                                                      @Param("documentIds") List<Long> documentIds);

    int cancelActiveForDocument(@Param("documentId") Long documentId);

    List<IngestionTaskEntity> findPublishableTasks(@Param("now") LocalDateTime now,
                                                   @Param("republishBefore") LocalDateTime republishBefore,
                                                   @Param("limit") int limit);

    /**
     * 在短事务中为已被 FOR UPDATE SKIP LOCKED 锁定的待投递任务顺延投递租约，
     * 释放行锁后即便耗时发 MQ 期间被下一轮调度撞上也不会被重复捞取；若发 MQ 前进程崩溃，到期后自动恢复。
     */
    int deferPublishClaim(@Param("ids") List<String> ids,
                          @Param("pendingLeaseUntil") LocalDateTime pendingLeaseUntil,
                          @Param("now") LocalDateTime now);

    int markPublished(@Param("id") String id, @Param("now") LocalDateTime now);

    int markPublishFailed(@Param("id") String id, @Param("nextAttemptAt") LocalDateTime nextAttemptAt);

    /**
     * 乐观锁抢占消费租约：只有状态仍为 PENDING / PUBLISHED 的任务才能被抢占为 PROCESSING 并写入唯一 leaseToken。
     * 返回影响行数 1 代表抢锁成功；返回 0 代表重复消息或已被其他消费者领走，直接幂等跳过！
     */
    int claimTask(@Param("id") String id,
                  @Param("leaseToken") String leaseToken,
                  @Param("leaseUntil") LocalDateTime leaseUntil,
                  @Param("now") LocalDateTime now);

    /**
     * 校验 leaseToken 一致后提交 SUCCEEDED，防止旧消费者 GC 卡顿恢复后覆盖新消费者的结果（脑裂防护）。
     */
    int completeTask(@Param("id") String id, @Param("leaseToken") String leaseToken);

    int scheduleRetry(@Param("id") String id,
                      @Param("leaseToken") String leaseToken,
                      @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                      @Param("errorMessage") String errorMessage);

    int failTask(@Param("id") String id,
                 @Param("leaseToken") String leaseToken,
                 @Param("errorMessage") String errorMessage);

    int cancelTask(@Param("id") String id);

    List<IngestionTaskEntity> findExpiredProcessingTasks(@Param("now") LocalDateTime now);

    int resetExpiredTaskToPending(@Param("id") String id, @Param("leaseUntil") LocalDateTime leaseUntil);

    int markExpiredTaskFailed(@Param("id") String id,
                              @Param("leaseUntil") LocalDateTime leaseUntil,
                              @Param("errorMessage") String errorMessage);
}
