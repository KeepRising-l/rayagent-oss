package cn.ray.application.kb.port;

import cn.ray.domain.types.enums.DocumentStatus;
import java.util.List;
import java.util.Optional;

/**
 * 文档仓储接口 - 定义在 application 层
 * 
 * 设计原则：
 * 1. 接口定义在 application，实现在 infrastructure
 * 2. 使用领域对象，不暴露数据库细节
 */
public interface DocumentRepository<T> {
    
    T save(T document);
    
    Optional<T> findById(Long id);

    /** 查询文档（包含已软删除记录），用于软删恢复与归属校验。 */
    default Optional<T> findByIdIncludingDeleted(Long id) { return findById(id); }

    /** 根据 ID 查找文档（包含已软删除的文档，用于恢复） */
    default Optional<T> findByIdIncludeDeleted(Long id) { return findByIdIncludingDeleted(id); }

    /** 在调用方事务内锁定文档，串行化覆盖、删除和任务提交。 */
    default Optional<T> findByIdForUpdate(Long id) { return findById(id); }

    /** 在调用方事务内锁定文档（包含已软删除记录），用于软删恢复串行化。 */
    default Optional<T> findByIdForUpdateIncludingDeleted(Long id) { return findByIdForUpdate(id); }

    /** 只更新标签，避免并发入库时用旧实体覆盖新正文和状态。 */
    default boolean updateTag(Long id, Long userId, String tag) {
        throw new UnsupportedOperationException("标签更新尚未实现");
    }

    /** 更新文档标题与重排序权重（doc_weight: 0.5 ~ 2.0）。 */
    default boolean updateMeta(Long id, Long userId, String title, Double docWeight) {
        throw new UnsupportedOperationException("文档元数据更新尚未实现");
    }
    
    List<T> findByUserId(Long userId);
    
    void deleteById(Long id);
    
    boolean existsById(Long id);

    /**
     * 统计用户非删除文档数量
     */
    long countByUserIdAndStatusNot(Long userId, DocumentStatus status);

    /**
     * 根据用户 ID 和标题查找文档（用于同名检测）
     */
    Optional<T> findByUserIdAndTitle(Long userId, String title);

    /**
     * 分页查询用户未删除文档（过滤/排序/分页在 SQL 完成，避免全量拉内存）
     *
     * @param keyword 标题模糊匹配；null/空 = 不过滤
     * @param sortBy  排序字段，仅允许 title / created_at（实现层需白名单校验）
     * @param order   asc / desc
     */
    List<T> findPageByUserId(Long userId, String keyword, String sortBy, String order, int offset, int limit);

    /**
     * 统计用户未删除文档数量（配合 findPageByUserId 做总数）
     */
    long countByUserId(Long userId, String keyword);

    /**
     * 恢复已删除的文档（将 is_deleted 置为 false）
     */
    void restoreById(Long id);
}
