package cn.ray.runtime.infrastructure.adapter.repository.announcement;

import cn.ray.application.announcement.port.AnnouncementViewRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

/**
 * 公告查看记录仓储实现
 */
@Repository
@RequiredArgsConstructor
public class AnnouncementViewRepositoryImpl implements AnnouncementViewRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void markViewed(Long userId, Long announcementId) {
        jdbcTemplate.update("""
            INSERT INTO sys_announcement_view (user_id, announcement_id, viewed_at)
            VALUES (?, ?, ?)
            ON CONFLICT (user_id, announcement_id) DO UPDATE SET viewed_at = EXCLUDED.viewed_at
            """, userId, announcementId, LocalDateTime.now());
    }

    @Override
    public boolean hasViewed(Long userId, Long announcementId) {
        Integer n = jdbcTemplate.queryForObject("""
            SELECT COUNT(*) FROM sys_announcement_view
            WHERE user_id = ? AND announcement_id = ?
            """, Integer.class, userId, announcementId);
        return n != null && n > 0;
    }

    @Override
    public Set<Long> viewedAnnouncementIds(Long userId) {
        return new HashSet<>(jdbcTemplate.queryForList(
                "SELECT announcement_id FROM sys_announcement_view WHERE user_id = ?",
                Long.class, userId));
    }

    @Override
    public long countUnread(Long userId) {
        // 用 NOT EXISTS 反连接，而不是"总数 - 已读数"：公告下线（DRAFT）后
        // 已读表里的旧记录不该再参与计算，否则红点会算出负数或漂移。
        Long n = jdbcTemplate.queryForObject("""
            SELECT COUNT(*) FROM sys_announcement a
            WHERE a.status = 'PUBLISHED'
              AND NOT EXISTS (
                SELECT 1 FROM sys_announcement_view v
                WHERE v.user_id = ? AND v.announcement_id = a.id
              )
            """, Long.class, userId);
        return n == null ? 0L : n;
    }
}
