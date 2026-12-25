package cn.ray.agent.mapper;

import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface SessionMessageMapper {

    int insertSession(ChatSession session);

    ChatSession findSessionByIdAndUserId(@Param("id") Long id, @Param("userId") Long userId);

    List<ChatSession> listSessionsByUser(@Param("userId") Long userId, @Param("mode") String mode);

    int updateTitleIfDefault(@Param("id") Long id, @Param("title") String title);

    int updateTitle(@Param("id") Long id, @Param("userId") Long userId, @Param("title") String title);

    int updateStatus(@Param("id") Long id, @Param("userId") Long userId, @Param("status") String status);

    int touchSession(@Param("id") Long id);

    int insertMessage(ChatMessageEntity message);

    List<ChatMessageEntity> listMessagesBySession(@Param("sessionId") Long sessionId);

    /**
     * 查询本轮提问之前最近 N 条已完成（DONE）的历史消息，用于构造滑动窗口上下文。
     * 为什么必须带 id < beforeMessageId？
     * 因为进入异步线程前我们已经先把本轮 USER 消息插入了数据库，如果不加 id 上界，
     * 会把刚插入的本轮提问重复查出来拼两次，或者把同一会话并发发出的后一条提问串进来。
     */
    List<ChatMessageEntity> listRecentDoneMessagesBefore(@Param("sessionId") Long sessionId,
                                                         @Param("beforeMessageId") Long beforeMessageId,
                                                         @Param("limit") int limit);

    List<ChatSession> listPendingReviewSessions(@Param("userId") Long userId, @Param("limit") int limit);

    List<Long> listUsersWithPendingReviewSessions(@Param("limit") int limit);

    int updateReviewStatus(@Param("sessionIds") List<Long> sessionIds,
                           @Param("userId") Long userId,
                           @Param("reviewStatus") String reviewStatus);
}
