package cn.ray.application.admin.service;

import cn.ray.application.admin.port.AdminQueryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;

/** 管理功能入口；保留 Controller 调用契约，SQL 实现通过端口注入。 */
@Service
@RequiredArgsConstructor
public class AdminQueryService {
    private final AdminQueryPort queries;

    public Map<String, Object> listUsers(int page, int size, String keyword, String status) {
        return queries.listUsers(page, size, keyword, status);
    }

    public boolean setUserStatus(Long id, String status) {
        return queries.setUserStatus(id, status);
    }

    public boolean setUserRole(Long id, String role) {
        return queries.setUserRole(id, role);
    }

    public Map<String, Object> saveAnnouncement(Long id, String title, String content, String status) {
        return queries.saveAnnouncement(id, title, content, status);
    }

    public List<Map<String, Object>> listAnnouncements() {
        return queries.listAnnouncements();
    }

    public boolean deleteAnnouncement(Long id) {
        return queries.deleteAnnouncement(id);
    }

    public Map<String, Object> listFeedbacks(int page, int size, String type, String status) {
        return queries.listFeedbacks(page, size, type, status);
    }

    public boolean setFeedbackStatus(Long id, String status) {
        return queries.setFeedbackStatus(id, status);
    }

    public boolean setFeedbackStatus(Long id, String status, String reply) {
        return queries.setFeedbackStatus(id, status, reply);
    }

    public Map<String, Object> getIngestionSummary() {
        return queries.getIngestionSummary();
    }

    public List<Map<String, Object>> listFailedDocuments() {
        return queries.listFailedDocuments();
    }
}
