package cn.ray.runtime.trigger.http.admin;

import cn.ray.application.admin.port.AdminQueryPort;
import cn.ray.application.admin.service.AdminQueryService;
import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.identity.port.EmailCodeRepository;
import cn.ray.application.identity.port.LlmProbePort;
import cn.ray.application.identity.port.UserRepository;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.identity.service.LoginAttemptGuard;
import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.application.identity.service.MailService;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.runtime.infrastructure.security.AesSecretCipher;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminControllerTest {

    @Test
    void systemConfigServiceEncryptsKeysAppliesOverridesAndTogglesTools() {
        Map<String, String> storage = new HashMap<>();
        AdminQueryPort port = new AdminQueryPort() {
            @Override public Map<String, Object> listUsers(int p, int s, String k, String st) { return Map.of(); }
            @Override public boolean setUserStatus(Long id, String st) { return true; }
            @Override public Map<String, Object> saveAnnouncement(Long id, String t, String c, String st) { return Map.of(); }
            @Override public List<Map<String, Object>> listAnnouncements() { return List.of(); }
            @Override public Map<String, String> loadSystemConfigs() { return new HashMap<>(storage); }
            @Override public void saveSystemConfigs(Map<String, String> entries) {
                entries.forEach((k, v) -> {
                    if (v == null) storage.remove(k);
                    else storage.put(k, v);
                });
            }
        };

        AesSecretCipher cipher = new AesSecretCipher("test-master-secret-key-2026");
        SystemConfigService configService = new SystemConfigService(port, cipher);
        ReflectionTestUtils.setField(configService, "defaultEmbeddingKey", "sk-default-emb-1111");
        ReflectionTestUtils.setField(configService, "defaultTavilyKey", "tvly-default-2222");

        assertEquals("sk-default-emb-1111", configService.getEmbeddingApiKey());
        assertEquals("tvly-default-2222", configService.getTavilyApiKey());
        assertTrue(configService.isToolEnabled("web_search"));

        // 热更新向量服务密钥与模型
        Map<String, Object> updatedView = configService.updateServiceConfig("embedding", Map.of(
                "url", "https://api.siliconflow.cn/v1/embeddings",
                "model", "BAAI/bge-m3",
                "apiKey", "sk-override-emb-9999"
        ));
        assertEquals("sk-override-emb-9999", configService.getEmbeddingApiKey());
        assertTrue(storage.get(SystemConfigService.KEY_EMBEDDING_KEY).startsWith("enc:v1:"));

        @SuppressWarnings("unchecked")
        Map<String, Object> services = (Map<String, Object>) updatedView.get("services");
        @SuppressWarnings("unchecked")
        Map<String, Object> embMeta = (Map<String, Object>) services.get("embedding");
        assertEquals("OVERRIDE", embMeta.get("source"));
        assertEquals("sk-ov****9999", embMeta.get("apiKeyMasked"));

        // 恢复默认
        configService.updateServiceConfig("embedding", Map.of("reset", true));
        assertEquals("sk-default-emb-1111", configService.getEmbeddingApiKey());

        // 停用与启用工具
        configService.updateToolStatus("web_search", false);
        assertFalse(configService.isToolEnabled("web_search"));
        configService.updateToolStatus("web_search", true);
        assertTrue(configService.isToolEnabled("web_search"));
    }

    @Test
    void adminResetPasswordUpdatesHashRevokesTokensAndClearsLoginLockout() {
        UserRepository userRepo = mock(UserRepository.class);
        EmailCodeRepository codeRepo = mock(EmailCodeRepository.class);
        MailService mailService = mock(MailService.class);
        LoginTokenService tokenService = mock(LoginTokenService.class);
        AesSecretCipher cipher = new AesSecretCipher("test-secret");
        LoginAttemptGuard guard = new LoginAttemptGuard();

        for (int i = 0; i < 5; i++) {
            guard.onFailure("alice", "127.0.0.1");
        }
        assertThrows(IllegalArgumentException.class, () -> guard.assertAllowed("alice", "127.0.0.1"));

        SysUser alice = SysUser.builder()
                .id(9L)
                .username("alice")
                .email("alice@example.com")
                .status("ACTIVE")
                .role("USER")
                .build();
        when(userRepo.findById(9L)).thenReturn(Optional.of(alice));

        AuthService authService = new AuthService(userRepo, codeRepo, mailService, tokenService, cipher);
        ReflectionTestUtils.setField(authService, "loginAttemptGuard", guard);

        AdminQueryPort queryPort = mock(AdminQueryPort.class);
        AdminQueryService queryService = new AdminQueryService(queryPort);
        AdminController controller = new AdminController(queryService);
        ReflectionTestUtils.setField(controller, "authService", authService);

        Result<Boolean> res = controller.resetUserPassword(9L, Map.of("newPassword", "Ray12345678"));
        assertEquals(200, res.getCode());
        verify(userRepo).updatePassword(eq(9L), argThat(hash -> hash != null && hash.startsWith("$2a$")));
        verify(tokenService).revokeAllForUser(9L);
        assertDoesNotThrow(() -> guard.assertAllowed("alice", "127.0.0.1"));
    }

    @Test
    void adminControllerProtectsSelfRoleDemotionAndRetriesFailedIngestions() {
        AdminQueryPort queryPort = mock(AdminQueryPort.class);
        when(queryPort.setUserRole(2L, "ADMIN")).thenReturn(true);
        when(queryPort.listFailedDocuments()).thenReturn(List.of(
                Map.of("id", 101L, "userId", 5L, "title", "doc-a.md"),
                Map.of("id", 102L, "userId", 6L, "title", "doc-b.pdf")
        ));
        when(queryPort.getIngestionSummary()).thenReturn(Map.of("ready", 5L, "failed", 0L));

        AdminQueryService queryService = new AdminQueryService(queryPort);
        AdminController controller = new AdminController(queryService);
        IngestionService ingestionService = mock(IngestionService.class);
        java.util.UUID task1 = java.util.UUID.randomUUID();
        java.util.UUID task2 = java.util.UUID.randomUUID();
        when(ingestionService.latest(List.of(101L), 5L)).thenReturn(List.of(
                new cn.ray.application.kb.ingestion.IngestionTask.View(task1, 101L, 1L, cn.ray.application.kb.ingestion.IngestionTask.Status.FAILED, 1, "err", null, null)
        ));
        when(ingestionService.latest(List.of(102L), 6L)).thenReturn(List.of(
                new cn.ray.application.kb.ingestion.IngestionTask.View(task2, 102L, 1L, cn.ray.application.kb.ingestion.IngestionTask.Status.FAILED, 1, "err", null, null)
        ));
        EmbeddingPort embeddingPort = mock(EmbeddingPort.class);
        when(embeddingPort.probeRemoteConnectivity()).thenReturn(
                new EmbeddingPort.ProbeResult(true, false, 1024, 15L, "远端向量服务连通正常（维度 1024，耗时 15ms）")
        );
        WebSearchPort webSearchPort = mock(WebSearchPort.class);
        when(webSearchPort.search(anyString(), eq(1))).thenReturn(List.of());

        ReflectionTestUtils.setField(controller, "ingestionService", ingestionService);
        ReflectionTestUtils.setField(controller, "embeddingPort", embeddingPort);
        ReflectionTestUtils.setField(controller, "webSearchPort", webSearchPort);

        MockHttpServletRequest selfReq = new MockHttpServletRequest();
        selfReq.setAttribute(AuthAttributes.AUTH_USER_ID, 1L);

        // 禁止将自己降级为普通用户
        Result<Boolean> selfDemote = controller.setUserRole(1L, Map.of("role", "USER"), selfReq);
        assertEquals(400, selfDemote.getCode());

        // 允许修改他人角色
        Result<Boolean> promoteOther = controller.setUserRole(2L, Map.of("role", "ADMIN"), selfReq);
        assertEquals(200, promoteOther.getCode());

        // 测试向量与搜索服务连通性
        Result<Map<String, Object>> embTest = controller.testService("embedding");
        assertEquals(200, embTest.getCode());
        assertEquals(true, embTest.getData().get("ok"));
        assertEquals(false, embTest.getData().get("fallbackActive"));

        // 远端向量失败且开启本地兜底时应如实上报 ok=false, fallbackActive=true
        when(embeddingPort.probeRemoteConnectivity()).thenReturn(
                new EmbeddingPort.ProbeResult(false, true, 1024, 18L, "远端向量请求失败（当前仅本地兜底生效）")
        );
        Result<Map<String, Object>> embFallbackTest = controller.testService("embedding");
        assertEquals(200, embFallbackTest.getCode());
        assertEquals(false, embFallbackTest.getData().get("ok"));
        assertEquals(true, embFallbackTest.getData().get("fallbackActive"));

        Result<Map<String, Object>> searchTest = controller.testService("search");
        assertEquals(200, searchTest.getCode());
        assertEquals(true, searchTest.getData().get("ok"));

        // 一键重跑失败入库任务（含任务非 FAILED 状态时自动回退 restoreFromSourceIfAvailable）
        when(ingestionService.retry(task2, 6L)).thenThrow(new cn.ray.domain.types.exception.BizException(409, "仅失败任务可以重试"));
        when(ingestionService.restoreFromSourceIfAvailable(102L, 6L)).thenReturn(true);
        Result<Map<String, Object>> retryRes = controller.retryFailedIngestions();
        assertEquals(200, retryRes.getCode());
        assertEquals(2, retryRes.getData().get("retriedCount"));
        verify(ingestionService).retry(task1, 5L);
        verify(ingestionService).retry(task2, 6L);
        verify(ingestionService).restoreFromSourceIfAvailable(102L, 6L);

        // 公告保存显式传 null 标题时应返回 400 而非将 "null" 字符串入库
        Map<String, Object> nullTitleBody = new HashMap<>();
        nullTitleBody.put("title", null);
        nullTitleBody.put("content", "正文");
        Result<Map<String, Object>> badAnn = controller.saveAnnouncement(nullTitleBody);
        assertEquals(400, badAnn.getCode());
    }

    @Test
    void adminCanManageDefaultLlmAndFeedbackReply() {
        Map<String, String> storage = new HashMap<>();
        AdminQueryPort queryPort = spy(new AdminQueryPort() {
            @Override public Map<String, Object> listUsers(int p, int s, String k, String st) { return Map.of(); }
            @Override public boolean setUserStatus(Long id, String st) { return true; }
            @Override public Map<String, Object> saveAnnouncement(Long id, String t, String c, String st) { return Map.of(); }
            @Override public List<Map<String, Object>> listAnnouncements() { return List.of(); }
            @Override public Map<String, String> loadSystemConfigs() { return new HashMap<>(storage); }
            @Override public void saveSystemConfigs(Map<String, String> entries) {
                entries.forEach((k, v) -> {
                    if (v == null) storage.remove(k);
                    else storage.put(k, v);
                });
            }
            @Override public boolean setFeedbackStatus(Long id, String status, String reply) { return true; }
        });

        AesSecretCipher cipher = new AesSecretCipher("test-master-secret-key-2026");
        SystemConfigService configService = new SystemConfigService(queryPort, cipher);
        ReflectionTestUtils.setField(configService, "allowPrivateLlmEndpoints", true);
        AdminQueryService queryService = new AdminQueryService(queryPort);
        AdminController controller = new AdminController(queryService);

        LlmProbePort probePort = mock(LlmProbePort.class);
        when(probePort.probe("https://api.deepseek.com", "sk-platform-9999", "deepseek-chat"))
                .thenReturn(LlmProbePort.ProbeResult.success("连接成功"));
        when(probePort.probe("https://api.example.com/v1", "sk-draft-1234", "auto/deepseek-v4.1-flash"))
                .thenReturn(LlmProbePort.ProbeResult.success("草稿连接成功"));
        when(probePort.models("https://api.example.com/v1", "sk-draft-1234"))
                .thenReturn(LlmProbePort.ModelsResult.success(List.of("auto/deepseek-v4.1-flash", "deepseek-chat")));
        ReflectionTestUtils.setField(controller, "systemConfigService", configService);
        ReflectionTestUtils.setField(controller, "llmProbePort", probePort);

        // 未保存前可直接带表单草稿拉取支持模型并测试连接
        Result<Map<String, Object>> modelsRes = controller.fetchLlmModels(Map.of(
                "baseUrl", "https://api.example.com/v1",
                "apiKey", "sk-draft-1234"
        ));
        assertEquals(200, modelsRes.getCode());
        assertEquals(List.of("auto/deepseek-v4.1-flash", "deepseek-chat"), modelsRes.getData().get("models"));

        Result<Map<String, Object>> draftTest = controller.testService("llm", Map.of(
                "baseUrl", "https://api.example.com/v1",
                "apiKey", "sk-draft-1234",
                "model", "auto/deepseek-v4.1-flash"
        ));
        assertEquals(200, draftTest.getCode());
        assertEquals(true, draftTest.getData().get("ok"));

        Result<Map<String, Object>> saved = controller.updateServiceConfig("llm", Map.of(
                "baseUrl", "https://api.deepseek.com",
                "model", "deepseek-chat",
                "apiKey", "sk-platform-9999"
        ));
        assertEquals(200, saved.getCode());
        assertTrue(configService.hasConfiguredDefaultLlm());
        assertEquals("deepseek-chat", configService.getDefaultLlmModel());

        Result<Map<String, Object>> llmTest = controller.testService("llm");
        assertEquals(200, llmTest.getCode());
        assertEquals(true, llmTest.getData().get("ok"));

        Result<Boolean> feedbackRes = controller.setFeedbackStatus(12L, Map.of("status", "DONE", "reply", "已优化导出流程"));
        assertEquals(200, feedbackRes.getCode());
        verify(queryPort).setFeedbackStatus(12L, "DONE", "已优化导出流程");
    }

    @Test
    void llmConfigRejectsPrivateSsrfAndMissingCipher() {
        AdminQueryPort queryPort = mock(AdminQueryPort.class);
        when(queryPort.loadSystemConfigs()).thenReturn(Map.of());
        when(queryPort.setUserRole(2L, "USER")).thenReturn(true);
        when(queryPort.saveAnnouncement(eq(999L), anyString(), anyString(), anyString())).thenReturn(null);

        // 未配置加密器时允许保存非敏感 baseUrl/model，但禁止明文写回 apiKey
        SystemConfigService noCipher = new SystemConfigService(queryPort, new AesSecretCipher(""));
        assertThrows(IllegalArgumentException.class, () -> noCipher.updateServiceConfig("llm", Map.of(
                "baseUrl", "https://127.0.0.1/v1",
                "model", "m",
                "apiKey", ""
        )));
        IllegalArgumentException missingCipherEx = assertThrows(IllegalArgumentException.class, () -> noCipher.updateServiceConfig("llm", Map.of(
                "baseUrl", "https://203.0.113.10/v1",
                "model", "deepseek-chat",
                "apiKey", "sk-plain"
        )));
        assertTrue(missingCipherEx.getMessage().contains("APP_CRYPTO_SECRET"));

        AuthService authService = mock(AuthService.class);
        AdminController controller = new AdminController(new AdminQueryService(queryPort));
        ReflectionTestUtils.setField(controller, "authService", authService);

        Result<Boolean> roleRes = controller.setUserRole(2L, Map.of("role", "USER"), new MockHttpServletRequest());
        assertEquals(200, roleRes.getCode());
        verify(authService).adminRevokeTokens(2L);

        assertEquals(400, controller.saveAnnouncement(Map.of("id", "bad", "title", "t", "content", "c")).getCode());
        assertEquals(404, controller.saveAnnouncement(Map.of("id", 999L, "title", "t", "content", "c")).getCode());
    }
}
