package cn.ray.application.session.port;

import cn.ray.application.session.model.SessionEntity;

import java.util.List;
import java.util.Optional;

/**
 * 会话仓储接口
 */
public interface SessionRepository {

    SessionEntity save(SessionEntity session);

    Optional<SessionEntity> findById(Long id);

    /**
     * 用户会话列表（默认排除 DELETED），按更新时间倒序
     */
    List<SessionEntity> findByUserId(Long userId);

    /**
     * 按模式过滤的会话列表（KB / AGENT），按更新时间倒序
     * <p>会话列表按模式分开的需求在前端，这里下推到 SQL 避免全量拉取后再过滤。
     *
     * @param mode 库内大写码（KB / AGENT）
     */
    List<SessionEntity> findByUserIdAndMode(Long userId, String mode);

    /**
     * 设置会话的应用场景（chat / interview / deep_read）
     * <p>独立方法而不是走 {@link #save}：save 的 UPDATE 分支只更新 title，
     * 且 ensureTitle 也走 save，若在那里写该列会把建会话时设的场景覆盖掉。
     */
    void updateApplicationType(Long id, String applicationType);

    /**
     * 软删除
     */
    void softDelete(Long id);

    /**
     * 归档（F-22：手动归档，数据不丢）
     */
    void archive(Long id);

    /**
     * 取消归档（恢复为进行中）
     */
    default void unarchive(Long id) {}
}
