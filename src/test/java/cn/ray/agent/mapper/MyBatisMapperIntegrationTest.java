package cn.ray.agent.mapper;

import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.service.auth.AuthService;
import cn.ray.agent.service.session.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class MyBatisMapperIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AuthService authService;

    @Autowired
    private SessionService sessionService;

    @Test
    void authAndSessionMyBatisXmlQueriesWorkEndToEnd() {
        String hash = new BCryptPasswordEncoder().encode("secret123");
        jdbcTemplate.update("INSERT INTO sys_user (username, email, password_hash, status) VALUES (?, ?, ?, 'ACTIVE')",
                "ray_test", "ray@example.com", hash);

        // 1. 验证登录签发 SHA-256 Token 与解析退出
        AuthService.LoginResult login = authService.login("ray_test", "secret123");
        assertNotNull(login.token());
        assertEquals(login.user().getId(), authService.resolveUserIdByToken(login.token()));

        authService.logout(login.token());
        assertNull(authService.resolveUserIdByToken(login.token()));

        // 2. 验证会话创建、自动标题更新与历史消息滑动窗口边界（id < beforeMessageId 且过滤 CANCELLED）
        Long uid = login.user().getId();
        ChatSession session = sessionService.getOrCreateSession(uid, null, "agent");
        assertEquals("新会话", session.getTitle());

        sessionService.ensureTitleFromFirstQuestion(session.getId(), "请解释一下 ReAct 循环为什么要有最大步数限制？");
        assertEquals("请解释一下 ReAct 循环为什么要有最大步数限制？",
                sessionService.requireSession(session.getId(), uid).getTitle());

        sessionService.saveMessage(session.getId(), uid, "USER", "第一问", "DONE", null);
        sessionService.saveMessage(session.getId(), uid, "ASSISTANT", "第一答", "DONE", "[{\"title\":\"参考1\"}]");
        sessionService.saveMessage(session.getId(), uid, "ASSISTANT", "半截取消回答", "CANCELLED", null);
        ChatMessageEntity current = sessionService.saveMessage(session.getId(), uid, "USER", "第二问", "DONE", null);

        List<ChatMessageEntity> history = sessionService.listRecentHistory(session.getId(), current.getId(), 10);
        assertEquals(2, history.size());
        assertEquals("第一问", history.get(0).getContent());
        assertEquals("第一答", history.get(1).getContent());
        assertTrue(history.get(1).getCitations().contains("参考1"));
    }
}
