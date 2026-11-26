package cn.ray.application.session.port;

import cn.ray.application.session.model.MessageEntity;

import java.util.List;

/**
 * 消息仓储接口
 */
public interface MessageRepository {

    /** Atomic compare-and-set prevents two quiz submissions overwriting one another. */
    boolean compareAndSetContent(Long messageId, Long sessionId, Long userId, String expected, String updated);

    MessageEntity save(MessageEntity message);

    /**
     * 某会话全部消息，按 id 升序（时间顺序）
     */
    List<MessageEntity> findBySessionId(Long sessionId);

    /**
     * 某会话最近 limit 条消息，按 id 升序返回
     * （KB 改写历史等只需最近几轮，避免长会话全量加载）
     */
    List<MessageEntity> findRecentBySessionId(Long sessionId, int limit);
}
