package cn.ray.runtime.trigger.http.admin;

import cn.ray.application.admin.service.AdminQueryService;
import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理端：用户管理 / 密码重置与角色管理 / 公告管理 / 用户反馈 / 工具与服务密钥热配置 / 知识库入库运维
 *
 * <p>鉴权：{@code /api/admin/**} 由 AuthTokenInterceptor 强制 ADMIN 角色（非 ADMIN 一律 403）。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminQueryService adminQueryService;

    @Autowired(required = false)
    private AuthService authService;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    @Autowired(required = false)
    private EmbeddingPort embeddingPort;

    @Autowired(required = false)
    private WebSearchPort webSearchPort;

    @Autowired(required = false)
    private IngestionService ingestionService;

    @Autowired(required = false)
    private cn.ray.application.identity.port.LlmProbePort llmProbePort;

    // ─────────────────────────── 用户管理 ───────────────────────────

    @GetMapping("/users")
    public Result<Map<String, Object>> users(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status) {
        return Result.success(adminQueryService.listUsers(page, size, keyword, status));
    }

    @PostMapping("/users/{id}/status")
    public Result<Boolean> setUserStatus(@PathVariable Long id, @RequestBody Map<String, String> body,
                                         HttpServletRequest request) {
        String status = body == null ? null : body.get("status");
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            return Result.fail(400, "status 必须是 ACTIVE 或 DISABLED");
        }
        // 不允许禁用自己：否则管理员一次误操作就把自己锁在门外
        if ("DISABLED".equals(status) && isSelf(id, request)) {
            return Result.fail(400, "不能禁用当前登录的管理员账号");
        }
        boolean updated = adminQueryService.setUserStatus(id, status);
        if (!updated) {
            return Result.fail(404, "用户不存在");
        }
        if ("DISABLED".equals(status) && authService != null) {
            authService.adminRevokeTokens(id);
        }
        return Result.success(true);
    }

    @PostMapping("/users/{id}/role")
    public Result<Boolean> setUserRole(@PathVariable Long id, @RequestBody Map<String, String> body,
                                       HttpServletRequest request) {
        String role = body == null || body.get("role") == null ? "" : body.get("role").trim().toUpperCase();
        if (!"ADMIN".equals(role) && !"USER".equals(role)) {
            return Result.fail(400, "role 必须是 ADMIN 或 USER");
        }
        if ("USER".equals(role) && isSelf(id, request)) {
            return Result.fail(400, "不能取消当前登录管理员自身的管理员权限");
        }
        boolean updated = adminQueryService.setUserRole(id, role);
        if (!updated) {
            return Result.fail(404, "用户不存在");
        }
        if (authService != null) {
            authService.adminRevokeTokens(id);
        }
        return Result.success(true);
    }

    @PostMapping("/users/{id}/reset-password")
    public Result<Boolean> resetUserPassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        if (authService == null) {
            return Result.fail(500, "认证服务未就绪");
        }
        String newPassword = body == null ? null : body.get("newPassword");
        try {
            authService.adminResetPassword(id, newPassword);
            return Result.success(true);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/users/{id}/unlock")
    public Result<Boolean> unlockUser(@PathVariable Long id) {
        if (authService == null) {
            return Result.fail(500, "认证服务未就绪");
        }
        try {
            authService.adminUnlockUser(id);
            return Result.success(true);
        } catch (IllegalArgumentException e) {
            return Result.fail(404, e.getMessage());
        }
    }

    // ─────────────────────────── 公告管理 ───────────────────────────

    @PostMapping("/announcements")
    public Result<Map<String, Object>> saveAnnouncement(@RequestBody Map<String, Object> body) {
        Object id = body == null ? null : body.get("id");
        String title = body == null || body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        String content = body == null || body.get("content") == null ? "" : String.valueOf(body.get("content"));
        String status = body == null || body.get("status") == null || String.valueOf(body.get("status")).isBlank()
                ? "PUBLISHED" : String.valueOf(body.get("status")).trim();
        if (title.isBlank()) {
            return Result.fail(400, "标题不能为空");
        }
        Long idVal = null;
        if (id != null && !String.valueOf(id).isBlank()) {
            try {
                idVal = Long.parseLong(String.valueOf(id).trim());
            } catch (NumberFormatException e) {
                return Result.fail(400, "公告 id 格式无效");
            }
            if (idVal <= 0) {
                return Result.fail(400, "公告 id 必须为正整数");
            }
        }
        Map<String, Object> saved = adminQueryService.saveAnnouncement(idVal, title, content, status);
        if (saved == null) {
            return Result.fail(404, "公告不存在");
        }
        return Result.success(saved);
    }

    @GetMapping("/announcements")
    public Result<List<Map<String, Object>>> listAnnouncements() {
        return Result.success(adminQueryService.listAnnouncements());
    }

    @DeleteMapping("/announcements/{id}")
    public Result<Boolean> deleteAnnouncement(@PathVariable Long id) {
        return adminQueryService.deleteAnnouncement(id)
                ? Result.success(true)
                : Result.fail(404, "公告不存在");
    }

    // ─────────────────────────── 用户反馈管理 ───────────────────────────

    @GetMapping("/feedbacks")
    public Result<Map<String, Object>> listFeedbacks(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status) {
        return Result.success(adminQueryService.listFeedbacks(page, size, type, status));
    }

    @PostMapping("/feedbacks/{id}/status")
    public Result<Boolean> setFeedbackStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String status = body == null || body.get("status") == null ? "" : body.get("status").trim().toUpperCase();
        if (!"NEW".equals(status) && !"DONE".equals(status)) {
            return Result.fail(400, "status 必须是 NEW 或 DONE");
        }
        String reply = body != null && body.containsKey("reply") ? body.get("reply") : null;
        if (reply != null && reply.length() > 1000) {
            return Result.fail(400, "回复内容最多 1000 字");
        }
        return adminQueryService.setFeedbackStatus(id, status, reply)
                ? Result.success(true)
                : Result.fail(404, "反馈记录不存在");
    }

    // ─────────────────────────── 工具与服务配置中心 ───────────────────────────

    @GetMapping("/config")
    public Result<Map<String, Object>> getSystemConfig() {
        if (systemConfigService == null) {
            return Result.fail(500, "系统配置服务未就绪");
        }
        Map<String, Object> view = new LinkedHashMap<>(systemConfigService.getServicesAndToolsView());
        try {
            view.put("ingestionSummary", adminQueryService.getIngestionSummary());
        } catch (Exception e) {
            view.put("ingestionSummary", Map.of("ready", 0L, "processing", 0L, "pending", 0L, "failed", 0L, "total", 0L));
        }
        return Result.success(view);
    }

    @PostMapping("/services/{service}")
    public Result<Map<String, Object>> updateServiceConfig(
            @PathVariable String service,
            @RequestBody(required = false) Map<String, Object> body) {
        if (systemConfigService == null) {
            return Result.fail(500, "系统配置服务未就绪");
        }
        try {
            Map<String, Object> updated = new LinkedHashMap<>(systemConfigService.updateServiceConfig(service, body));
            try {
                updated.put("ingestionSummary", adminQueryService.getIngestionSummary());
            } catch (Exception ignored) {
            }
            return Result.success(updated);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    public Result<Map<String, Object>> testService(String service) {
        return testService(service, null);
    }

    @PostMapping("/services/{service}/test")
    public Result<Map<String, Object>> testService(
            @PathVariable String service,
            @RequestBody(required = false) Map<String, Object> body) {
        long start = System.currentTimeMillis();
        try {
            switch (service == null ? "" : service.trim().toLowerCase()) {
                case "embedding" -> {
                    if (embeddingPort == null) {
                        return Result.fail(500, "向量服务组件未注入");
                    }
                    EmbeddingPort.ProbeResult probe = embeddingPort.probeRemoteConnectivity();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("ok", probe.remoteOk());
                    data.put("fallbackActive", probe.fallbackActive());
                    data.put("dimensions", probe.dimensions());
                    data.put("latencyMs", probe.latencyMs());
                    data.put("message", probe.message());
                    return Result.success(data);
                }
                case "llm" -> {
                    if (systemConfigService == null) {
                        return Result.fail(500, "配置服务未就绪");
                    }
                    if (llmProbePort == null) {
                        return Result.fail(500, "对话模型探测组件未注入");
                    }
                    String baseUrl = bodyText(body, "baseUrl");
                    String apiKey = bodyText(body, "apiKey");
                    String model = bodyText(body, "model");
                    if (baseUrl.isBlank()) baseUrl = systemConfigService.getDefaultLlmBaseUrl();
                    if (apiKey.isBlank()) apiKey = systemConfigService.getDefaultLlmApiKey();
                    if (model.isBlank()) model = systemConfigService.getDefaultLlmModel();
                    if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
                        return Result.fail(400, "尚未完整配置平台默认对话模型（Base URL、API Key 与模型名均需填写）");
                    }
                    var probe = llmProbePort.probe(baseUrl, apiKey, model);
                    long latency = System.currentTimeMillis() - start;
                    if (!probe.ok()) {
                        return Result.fail(400, probe.message());
                    }
                    return Result.success(Map.of(
                            "ok", true,
                            "latencyMs", latency,
                            "message", probe.message() + "（耗时 " + latency + "ms）"
                    ));
                }
                case "search" -> {
                    if (webSearchPort == null) {
                        return Result.fail(500, "搜索服务组件未注入");
                    }
                    var hits = webSearchPort.search("RayAgent", 1);
                    long latency = System.currentTimeMillis() - start;
                    return Result.success(Map.of(
                            "ok", true,
                            "latencyMs", latency,
                            "message", "联网搜索服务连通正常（返回 " + (hits == null ? 0 : hits.size()) + " 条结果，耗时 " + latency + "ms）"
                    ));
                }
                default -> {
                    return Result.fail(400, "不支持的服务类型: " + service);
                }
            }
        } catch (Exception e) {
            String msg = e.getCause() != null && e.getCause().getMessage() != null
                    ? e.getCause().getMessage()
                    : e.getMessage();
            return Result.fail(400, "连通测试失败: " + (msg == null ? "未知错误" : msg));
        }
    }

    /** 拉取平台默认对话模型服务支持的模型列表（填写 Base URL 与 Key 即可拉取，留空回落已存配置） */
    @PostMapping("/services/llm/models")
    public Result<Map<String, Object>> fetchLlmModels(@RequestBody(required = false) Map<String, Object> body) {
        if (systemConfigService == null) {
            return Result.fail(500, "配置服务未就绪");
        }
        if (llmProbePort == null) {
            return Result.fail(500, "对话模型探测组件未注入");
        }
        String baseUrl = bodyText(body, "baseUrl");
        String apiKey = bodyText(body, "apiKey");
        if (baseUrl.isBlank()) baseUrl = systemConfigService.getDefaultLlmBaseUrl();
        if (apiKey.isBlank()) apiKey = systemConfigService.getDefaultLlmApiKey();
        if (baseUrl.isBlank()) return Result.fail(400, "请先填写 Base URL");
        if (apiKey.isBlank()) return Result.fail(400, "请先填写 API Key");
        var result = llmProbePort.models(baseUrl, apiKey);
        if (!result.ok()) {
            return Result.fail(400, result.message());
        }
        return Result.success(Map.of("models", result.models()));
    }

    private static String bodyText(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) return "";
        return String.valueOf(body.get(key)).trim();
    }

    @PostMapping("/tools/{toolName}/status")
    public Result<Map<String, Object>> updateToolStatus(
            @PathVariable String toolName,
            @RequestBody Map<String, Object> body) {
        if (systemConfigService == null) {
            return Result.fail(500, "系统配置服务未就绪");
        }
        boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
        try {
            Map<String, Object> updated = new LinkedHashMap<>(systemConfigService.updateToolStatus(toolName, enabled));
            try {
                updated.put("ingestionSummary", adminQueryService.getIngestionSummary());
            } catch (Exception ignored) {
            }
            return Result.success(updated);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/kb/retry-failed")
    public Result<Map<String, Object>> retryFailedIngestions() {
        List<Map<String, Object>> failedDocs = adminQueryService.listFailedDocuments();
        int retried = 0;
        if (ingestionService != null) {
            for (Map<String, Object> doc : failedDocs) {
                try {
                    Long docId = ((Number) doc.get("id")).longValue();
                    Long userId = ((Number) doc.get("userId")).longValue();
                    var latestTasks = ingestionService.latest(List.of(docId), userId);
                    boolean handled = false;
                    if (latestTasks != null && !latestTasks.isEmpty() && latestTasks.get(0).taskId() != null) {
                        try {
                            ingestionService.retry(latestTasks.get(0).taskId(), userId);
                            handled = true;
                        } catch (Exception retryEx) {
                            log.debug("[Admin] 任务直接重试未通过，回退源文件恢复 docId={}: {}", docId, retryEx.getMessage());
                        }
                    }
                    if (!handled && ingestionService.restoreFromSourceIfAvailable(docId, userId)) {
                        handled = true;
                    }
                    if (handled) {
                        retried++;
                    }
                } catch (Exception e) {
                    log.warn("[Admin] 重试失败文档 #{} 未成功: {}", doc.get("id"), e.getMessage());
                }
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("totalFailed", failedDocs.size());
        resp.put("retriedCount", retried);
        resp.put("ingestionSummary", adminQueryService.getIngestionSummary());
        return Result.success(resp);
    }

    private static boolean isSelf(Long targetUserId, HttpServletRequest request) {
        if (targetUserId == null || request == null) return false;
        Object authUserId = request.getAttribute(AuthAttributes.AUTH_USER_ID);
        return authUserId != null && targetUserId.equals(Long.valueOf(String.valueOf(authUserId)));
    }
}
