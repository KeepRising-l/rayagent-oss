package cn.ray.runtime.infrastructure.adapter.repository.announcement;

import cn.ray.application.announcement.port.AnnouncementRepository;
import cn.ray.domain.identity.model.Announcement;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 公告仓储实现
 */
@Repository
@RequiredArgsConstructor
public class AnnouncementRepositoryImpl implements AnnouncementRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public Optional<Announcement> findById(Long id) {
        return jdbcTemplate.query("SELECT * FROM sys_announcement WHERE id = ?", this::map, id)
                .stream().findFirst();
    }

    @Override
    public List<Announcement> findAll() {
        return jdbcTemplate.query("SELECT * FROM sys_announcement ORDER BY id DESC", this::map);
    }

    @Override
    public Announcement save(Announcement announcement) {
        if (announcement.getId() == null) {
            Long id = jdbcTemplate.queryForObject("""
                INSERT INTO sys_announcement (title, content, publisher_id, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class,
                    announcement.getTitle(),
                    announcement.getContent(),
                    announcement.getPublisherId(),
                    announcement.getStatus(),
                    LocalDateTime.now(),
                    LocalDateTime.now());
            announcement.setId(id);
            announcement.setCreatedAt(LocalDateTime.now());
            announcement.setUpdatedAt(LocalDateTime.now());
            return announcement;
        }
        jdbcTemplate.update("""
            UPDATE sys_announcement SET title = ?, content = ?, status = ?, updated_at = ?
            WHERE id = ?
            """, announcement.getTitle(), announcement.getContent(), announcement.getStatus(),
                LocalDateTime.now(), announcement.getId());
        announcement.setUpdatedAt(LocalDateTime.now());
        return announcement;
    }

    private Announcement map(ResultSet rs, int rowNum) throws SQLException {
        return Announcement.builder()
                .id(rs.getLong("id"))
                .title(rs.getString("title"))
                .content(rs.getString("content"))
                .publisherId(rs.getObject("publisher_id") == null ? null : rs.getLong("publisher_id"))
                .status(rs.getString("status"))
                .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
                .updatedAt(rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime())
                .build();
    }
}
