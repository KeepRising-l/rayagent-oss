package cn.ray.application.announcement.port;

import cn.ray.domain.identity.model.Announcement;

import java.util.List;
import java.util.Optional;

/**
 * 公告仓储接口
 */
public interface AnnouncementRepository {

    Optional<Announcement> findById(Long id);

    List<Announcement> findAll();

    Announcement save(Announcement announcement);
}
