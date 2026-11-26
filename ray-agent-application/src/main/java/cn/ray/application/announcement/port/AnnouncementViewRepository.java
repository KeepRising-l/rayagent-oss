package cn.ray.application.announcement.port;

import java.util.Set;

/**
 * 公告查看记录仓储接口
 */
public interface AnnouncementViewRepository {

    void markViewed(Long userId, Long announcementId);

    boolean hasViewed(Long userId, Long announcementId);

    /** 该用户已读的公告 ID 集合：列表一次取出，避免逐条 hasViewed 打 N 次库 */
    Set<Long> viewedAnnouncementIds(Long userId);

    /** 未读公告数（只统计已发布）；铃铛红点用 */
    long countUnread(Long userId);
}
