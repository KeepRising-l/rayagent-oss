package cn.ray.runtime.trigger.http.common.auth;

import cn.ray.application.identity.port.UserRepository;
import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.domain.identity.model.SysUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 鉴权拦截器单测：重点覆盖"管理员不能使用用户侧业务功能"（需求：管理员是运营身份，不可作为普通用户提问）。
 */
class AuthTokenInterceptorTest {

    private static final String TOKEN = "tok-abc";

    private UserRepository userRepository;
    private LoginTokenService loginTokenService;
    private AuthTokenInterceptor interceptor;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        loginTokenService = mock(LoginTokenService.class);
        interceptor = new AuthTokenInterceptor(userRepository, loginTokenService);
        ReflectionTestUtils.setField(interceptor, "tokenRequired", true);
    }

    private void loginAs(long id, String role, String status) {
        when(loginTokenService.resolve(TOKEN)).thenReturn(Optional.of(id));
        when(userRepository.findById(id)).thenReturn(Optional.of(
                SysUser.builder().id(id).role(role).status(status).build()));
    }

    private MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.addHeader("X-User-Token", TOKEN);
        return req;
    }

    private boolean call(MockHttpServletRequest req, MockHttpServletResponse res) throws Exception {
        return interceptor.preHandle(req, res, new Object());
    }

    // ───────────── 管理员不能用问答 / 知识库 / 面试 / 会话 ─────────────

    @Test
    void adminIsBlockedFromUserBusinessApis() throws Exception {
        loginAs(1L, "ADMIN", "ACTIVE");

        for (String uri : new String[]{
                "/api/chat/stream", "/api/chat/transfer-to-agent",
                "/api/kb/documents", "/api/kb/write",
                "/api/interviews", "/api/sessions", "/api/memory", "/api/memory/MEMORY.md"}) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            boolean allowed = call(request("POST", uri), res);

            assertFalse(allowed, uri + " 应拒绝管理员");
            assertEquals(403, res.getStatus(), uri);
            assertTrue(res.getContentAsString().contains("管理员"), uri + " 应给出明确提示");
        }
    }

    @Test
    void adminCanStillUseAdminAccountAnnouncementAndFeedbackApis() throws Exception {
        loginAs(1L, "ADMIN", "ACTIVE");

        for (String uri : new String[]{
                "/api/admin/usage/summary", "/api/admin/users",
                "/api/account/profile", "/api/announcements", "/api/feedback"}) {
            MockHttpServletResponse res = new MockHttpServletResponse();

            assertTrue(call(request("GET", uri), res), uri + " 应放行管理员");
            assertEquals(200, res.getStatus(), uri);
        }
    }

    // ───────────────────────── 普通用户 ─────────────────────────

    @Test
    void normalUserCanUseBusinessApis() throws Exception {
        loginAs(2L, "USER", "ACTIVE");

        for (String uri : new String[]{"/api/chat/stream", "/api/kb/documents",
                "/api/interviews", "/api/sessions", "/api/memory"}) {
            MockHttpServletResponse res = new MockHttpServletResponse();

            assertTrue(call(request("POST", uri), res), uri);
            assertEquals(200, res.getStatus(), uri);
        }
    }

    @Test
    void normalUserIsBlockedFromAdminApis() throws Exception {
        loginAs(2L, "USER", "ACTIVE");
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertFalse(call(request("GET", "/api/admin/usage/summary"), res));
        assertEquals(403, res.getStatus());
    }

    @Test
    void passingRequestExposesUserIdAndRoleToLaterLayers() throws Exception {
        loginAs(2L, "USER", "ACTIVE");
        MockHttpServletRequest req = request("POST", "/api/chat/stream");

        assertTrue(call(req, new MockHttpServletResponse()));

        assertEquals(2L, req.getAttribute(AuthAttributes.AUTH_USER_ID));
        assertEquals("USER", req.getAttribute(AuthAttributes.AUTH_USER_ROLE));
    }

    // ───────────────────────── 登录态问题 ─────────────────────────

    @Test
    void missingTokenIs401() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertFalse(call(req, res));
        assertEquals(401, res.getStatus());
    }

    @Test
    void disabledUserIsRejectedAndAllTokensRevoked() throws Exception {
        loginAs(3L, "USER", "DISABLED");
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertFalse(call(request("POST", "/api/chat/stream"), res));

        assertEquals(403, res.getStatus());
        verify(loginTokenService).revokeAllForUser(3L);
    }

    @Test
    void tokenOfDeletedUserIs401AndRevoked() throws Exception {
        when(loginTokenService.resolve(TOKEN)).thenReturn(Optional.of(9L));
        when(userRepository.findById(9L)).thenReturn(Optional.empty());
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertFalse(call(request("POST", "/api/chat/stream"), res));

        assertEquals(401, res.getStatus());
        verify(loginTokenService).revoke(TOKEN);
    }

    @Test
    void optionsPreflightIsAlwaysAllowed() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", "/api/chat/stream");

        assertTrue(call(req, new MockHttpServletResponse()));
        verifyNoInteractions(loginTokenService, userRepository);
    }
}
