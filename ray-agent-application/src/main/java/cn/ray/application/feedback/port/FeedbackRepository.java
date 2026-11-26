package cn.ray.application.feedback.port;

import java.util.List;
import java.util.Map;

/**
 * 用户建议 / BUG 反馈仓储接口
 */
public interface FeedbackRepository {

    /**
     * 落库一条反馈
     *
     * @param type SUGGESTION | BUG（已由调用方归一化）
     */
    void save(Long userId, String type, String content);

    /**
     * 查询当前用户自己提交的反馈及管理员处理回复（按时间倒序）
     */
    default List<Map<String, Object>> listByUser(Long userId) {
        return List.of();
    }
}
