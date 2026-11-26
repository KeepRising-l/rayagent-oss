package cn.ray.application.announcement.service;

import cn.ray.application.announcement.port.AnnouncementRepository;
import cn.ray.application.announcement.port.AnnouncementViewRepository;
import cn.ray.domain.identity.model.Announcement;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 面向普通用户的公告服务（右上角铃铛）
 *
 * <p>管理端的发布 / 编辑仍归 {@code AdminQueryService}，这里只负责「读已发布 + 记已读」，
 * 避免同一张表出现两套写入逻辑。
 */
@Service
@RequiredArgsConstructor
public class AnnouncementService {

    private static final String PUBLISHED = "PUBLISHED";

    private final AnnouncementRepository announcementRepository;
    private final AnnouncementViewRepository announcementViewRepository;

    /**
     * 已发布公告列表，带当前用户的已读标记（最新发布的在前）
     *
     * <p>已读集合一次查出再内存比对，而不是逐条 {@code hasViewed}：
     * 公告条数虽少，但每页 N+1 次查询是没必要的。
     */
    public List<Map<String, Object>> listPublishedFor(Long userId) {
        Set<Long> viewed = userId == null
                ? Set.of()
                : announcementViewRepository.viewedAnnouncementIds(userId);

        List<Map<String, Object>> list = new ArrayList<>();
        for (Announcement item : announcementRepository.findAll()) {
            if (!isPublished(item)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.getId());
            row.put("title", item.getTitle());
            row.put("content", item.getContent());
            row.put("createdAt", item.getCreatedAt());
            row.put("viewed", viewed.contains(item.getId()));
            list.add(row);
        }
        return list;
    }

    /** 未读公告数；铃铛红点只依赖这个数字 */
    public long unreadCount(Long userId) {
        return userId == null ? 0L : announcementViewRepository.countUnread(userId);
    }

    /**
     * 标记已读
     *
     * <p>只接受「存在且已发布」的公告：否则客户端可以拿任意 ID 往已读表里灌记录，
     * 未读计数就被污染了（草稿被读、红点提前消失）。
     *
     * @return 是否标记成功（false 由 controller 转成 404）
     */
    public boolean markViewed(Long userId, Long announcementId) {
        if (userId == null || announcementId == null) {
            return false;
        }
        return announcementRepository.findById(announcementId)
                .filter(AnnouncementService::isPublished)
                .map(item -> {
                    announcementViewRepository.markViewed(userId, announcementId);
                    return true;
                })
                .orElse(false);
    }

    private static boolean isPublished(Announcement item) {
        return item != null && PUBLISHED.equalsIgnoreCase(String.valueOf(item.getStatus()));
    }
}
