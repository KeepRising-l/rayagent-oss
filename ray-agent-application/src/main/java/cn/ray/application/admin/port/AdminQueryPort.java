package cn.ray.application.admin.port;

import java.util.List;
import java.util.Map;

/** 管理功能所需的查询与操作能力，具体 SQL 由 infrastructure 提供。 */
public interface AdminQueryPort {
    Map<String, Object> listUsers(int page, int size, String keyword, String status);
    boolean setUserStatus(Long id, String status);
    Map<String, Object> saveAnnouncement(Long id, String title, String content, String status);
    List<Map<String, Object>> listAnnouncements();

    default boolean setUserRole(Long id, String role) {
        return false;
    }

    default boolean deleteAnnouncement(Long id) {
        return false;
    }

    default Map<String, Object> listFeedbacks(int page, int size, String type, String status) {
        return Map.of("total", 0L, "page", page, "size", size, "list", List.of());
    }

    default boolean setFeedbackStatus(Long id, String status) {
        return false;
    }

    default boolean setFeedbackStatus(Long id, String status, String reply) {
        return setFeedbackStatus(id, status);
    }

    default Map<String, String> loadSystemConfigs() {
        return Map.of();
    }

    default void saveSystemConfigs(Map<String, String> entries) {
    }

    default Map<String, Object> getIngestionSummary() {
        return Map.of("ready", 0L, "processing", 0L, "pending", 0L, "failed", 0L, "total", 0L);
    }

    default List<Map<String, Object>> listFailedDocuments() {
        return List.of();
    }
}
