package cn.ray.runtime.infrastructure.adapter.repository.admin;

import cn.ray.application.admin.port.AdminQueryPort;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

/**
 * 管理查询与管理操作的 JDBC 实现（F-10/F-24/F-46 + 工具密钥热配置/反馈/入库运维）
 *
 * <p>SQL 留在 infrastructure，由应用端口调用。
 */
@Repository
@RequiredArgsConstructor
public class JdbcAdminQueryAdapter implements AdminQueryPort {

    private final DataSource dataSource;
    private volatile boolean sysConfigTableEnsured = false;

    @Override
    public Map<String, Object> listUsers(int page, int size, String keyword, String status) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.max(1, Math.min(size, 100));
        try (Connection conn = dataSource.getConnection()) {
            // 条件全部走占位符：手工 '' 转义依赖 standard_conforming_strings 等库端开关，不可依赖
            StringBuilder where = new StringBuilder(" WHERE 1=1 ");
            List<Object> params = new ArrayList<>();
            if (keyword != null && !keyword.isBlank()) {
                where.append(" AND (username ILIKE ? OR email ILIKE ?) ");
                String like = "%" + keyword.trim() + "%";
                params.add(like);
                params.add(like);
            }
            if (status != null && !status.isBlank()) {
                where.append(" AND status = ? ");
                params.add(status);
            }
            long total = 0;
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM sys_user" + where)) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) total = rs.getLong(1);
                }
            }
            List<Map<String, Object>> list = new ArrayList<>();
            String sql = "SELECT id, username, email, status, role, created_at, last_login_at FROM sys_user"
                    + where + " ORDER BY id DESC LIMIT ? OFFSET ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int i = 0;
                for (Object param : params) {
                    ps.setObject(++i, param);
                }
                ps.setInt(++i, safeSize);
                ps.setLong(++i, (long) (safePage - 1) * safeSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", rs.getLong("id"));
                        row.put("username", rs.getString("username"));
                        row.put("email", rs.getString("email"));
                        row.put("status", rs.getString("status"));
                        row.put("role", rs.getString("role"));
                        row.put("createdAt", rs.getTimestamp("created_at"));
                        row.put("lastLoginAt", rs.getTimestamp("last_login_at"));
                        list.add(row);
                    }
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("total", total);
            result.put("page", safePage);
            result.put("size", safeSize);
            result.put("list", list);
            return result;
        } catch (SQLException e) {
            throw new RuntimeException("查询用户失败", e);
        }
    }

    @Override
    public boolean setUserStatus(Long id, String status) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE sys_user SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
            ps.setString(1, status);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("更新用户状态失败", e);
        }
    }

    @Override
    public boolean setUserRole(Long id, String role) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE sys_user SET role = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
            ps.setString(1, role);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("更新用户角色失败", e);
        }
    }

    @Override
    public Map<String, Object> saveAnnouncement(Long id, String title, String content, String status) {
        try (Connection conn = dataSource.getConnection()) {
            if (id == null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO sys_announcement (title, content, status) VALUES (?, ?, ?) RETURNING id",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, title);
                    ps.setString(2, content);
                    ps.setString(3, status);
                    ps.execute();
                    try (ResultSet rs = ps.getGeneratedKeys()) {
                        if (rs.next()) {
                            return Map.of("id", rs.getLong(1), "title", title, "status", status);
                        }
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE sys_announcement SET title = ?, content = ?, status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
                    ps.setString(1, title);
                    ps.setString(2, content);
                    ps.setString(3, status);
                    ps.setLong(4, id);
                    if (ps.executeUpdate() == 0) {
                        return null;
                    }
                }
            }
            return Map.of("id", id == null ? 0 : id, "title", title, "status", status);
        } catch (SQLException e) {
            throw new RuntimeException("保存公告失败", e);
        }
    }

    @Override
    public List<Map<String, Object>> listAnnouncements() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id, title, content, status, created_at FROM sys_announcement ORDER BY id DESC");
             ResultSet rs = ps.executeQuery()) {
            List<Map<String, Object>> list = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getLong("id"));
                row.put("title", rs.getString("title"));
                row.put("content", rs.getString("content"));
                row.put("status", rs.getString("status"));
                row.put("createdAt", rs.getTimestamp("created_at"));
                list.add(row);
            }
            return list;
        } catch (SQLException e) {
            throw new RuntimeException("查询公告失败", e);
        }
    }

    @Override
    public boolean deleteAnnouncement(Long id) {
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement viewPs = conn.prepareStatement(
                    "DELETE FROM sys_announcement_view WHERE announcement_id = ?")) {
                viewPs.setLong(1, id);
                viewPs.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM sys_announcement WHERE id = ?")) {
                ps.setLong(1, id);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            throw new RuntimeException("删除公告失败", e);
        }
    }

    @Override
    public Map<String, Object> listFeedbacks(int page, int size, String type, String status) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.max(1, Math.min(size, 100));
        try (Connection conn = dataSource.getConnection()) {
            StringBuilder where = new StringBuilder(" WHERE 1=1 ");
            List<Object> params = new ArrayList<>();
            if (type != null && !type.isBlank()) {
                where.append(" AND f.type = ? ");
                params.add(type.trim().toUpperCase());
            }
            if (status != null && !status.isBlank()) {
                where.append(" AND f.status = ? ");
                params.add(status.trim().toUpperCase());
            }
            long total = 0;
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM sys_feedback f" + where)) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) total = rs.getLong(1);
                }
            }
            List<Map<String, Object>> list = new ArrayList<>();
            String sql = "SELECT f.id, f.user_id, u.username, u.email, f.type, f.content, f.status, "
                    + "f.admin_reply, f.created_at, f.replied_at "
                    + "FROM sys_feedback f LEFT JOIN sys_user u ON u.id = f.user_id"
                    + where + " ORDER BY f.id DESC LIMIT ? OFFSET ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int i = 0;
                for (Object param : params) {
                    ps.setObject(++i, param);
                }
                ps.setInt(++i, safeSize);
                ps.setLong(++i, (long) (safePage - 1) * safeSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", rs.getLong("id"));
                        row.put("userId", rs.getLong("user_id"));
                        row.put("username", rs.getString("username"));
                        row.put("email", rs.getString("email"));
                        row.put("type", rs.getString("type"));
                        row.put("content", rs.getString("content"));
                        row.put("status", rs.getString("status"));
                        row.put("adminReply", rs.getString("admin_reply"));
                        row.put("createdAt", rs.getTimestamp("created_at"));
                        row.put("repliedAt", rs.getTimestamp("replied_at"));
                        list.add(row);
                    }
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("total", total);
            result.put("page", safePage);
            result.put("size", safeSize);
            result.put("list", list);
            return result;
        } catch (SQLException e) {
            throw new RuntimeException("查询用户反馈失败", e);
        }
    }

    @Override
    public boolean setFeedbackStatus(Long id, String status) {
        return setFeedbackStatus(id, status, null);
    }

    @Override
    public boolean setFeedbackStatus(Long id, String status, String reply) {
        String trimmedReply = reply == null ? null : reply.trim();
        try (Connection conn = dataSource.getConnection()) {
            if (trimmedReply == null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE sys_feedback SET status = ? WHERE id = ?")) {
                    ps.setString(1, status);
                    ps.setLong(2, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (trimmedReply.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE sys_feedback SET status = ?, admin_reply = NULL, replied_at = NULL WHERE id = ?")) {
                    ps.setString(1, status);
                    ps.setLong(2, id);
                    return ps.executeUpdate() > 0;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE sys_feedback SET status = ?, admin_reply = ?, replied_at = CURRENT_TIMESTAMP WHERE id = ?")) {
                ps.setString(1, status);
                ps.setString(2, trimmedReply);
                ps.setLong(3, id);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            throw new RuntimeException("更新反馈状态失败", e);
        }
    }

    @Override
    public Map<String, String> loadSystemConfigs() {
        try (Connection conn = dataSource.getConnection()) {
            ensureSysConfigTable(conn);
            Map<String, String> map = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT config_key, config_value FROM sys_config");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String k = rs.getString("config_key");
                    String v = rs.getString("config_value");
                    if (k != null && v != null) {
                        map.put(k, v);
                    }
                }
            }
            return map;
        } catch (SQLException e) {
            throw new RuntimeException("加载系统配置失败", e);
        }
    }

    @Override
    public void saveSystemConfigs(Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) return;
        try (Connection conn = dataSource.getConnection()) {
            ensureSysConfigTable(conn);
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (key == null || key.isBlank()) continue;
                if (val == null) {
                    try (PreparedStatement del = conn.prepareStatement(
                            "DELETE FROM sys_config WHERE config_key = ?")) {
                        del.setString(1, key);
                        del.executeUpdate();
                    }
                } else {
                    try (PreparedStatement upsert = conn.prepareStatement(
                            "INSERT INTO sys_config (config_key, config_value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP) "
                                    + "ON CONFLICT (config_key) DO UPDATE SET config_value = EXCLUDED.config_value, updated_at = CURRENT_TIMESTAMP")) {
                        upsert.setString(1, key);
                        upsert.setString(2, val);
                        upsert.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("保存系统配置失败", e);
        }
    }

    @Override
    public Map<String, Object> getIngestionSummary() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT status, COUNT(*) AS cnt FROM document WHERE is_deleted = FALSE GROUP BY status");
             ResultSet rs = ps.executeQuery()) {
            long ready = 0, processing = 0, pending = 0, failed = 0;
            while (rs.next()) {
                String st = String.valueOf(rs.getString("status")).toUpperCase();
                long c = rs.getLong("cnt");
                switch (st) {
                    case "READY" -> ready += c;
                    case "PARSING", "PROCESSING", "PUBLISHED" -> processing += c;
                    case "PENDING" -> pending += c;
                    case "FAILED" -> failed += c;
                }
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("ready", ready);
            summary.put("processing", processing);
            summary.put("pending", pending);
            summary.put("failed", failed);
            summary.put("total", ready + processing + pending + failed);
            return summary;
        } catch (SQLException e) {
            throw new RuntimeException("查询入库统计失败", e);
        }
    }

    @Override
    public List<Map<String, Object>> listFailedDocuments() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id, user_id, title FROM document WHERE is_deleted = FALSE AND status = 'FAILED' ORDER BY updated_at DESC LIMIT 50");
             ResultSet rs = ps.executeQuery()) {
            List<Map<String, Object>> list = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getLong("id"));
                row.put("userId", rs.getLong("user_id"));
                row.put("title", rs.getString("title"));
                list.add(row);
            }
            return list;
        } catch (SQLException e) {
            throw new RuntimeException("查询失败文档列表异常", e);
        }
    }

    private void ensureSysConfigTable(Connection conn) throws SQLException {
        if (sysConfigTableEnsured) return;
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS sys_config (
                        config_key VARCHAR(100) PRIMARY KEY,
                        config_value TEXT,
                        updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            sysConfigTableEnsured = true;
        }
    }
}
