package cn.ray.application.session.service;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.port.SessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * SessionService 单元测试
 *
 * 覆盖 REQ-V2：
 * - 会话创建（模式归一化、默认标题/作用域）
 * - 归属校验（他人会话不可见）
 * - 首问标题截断
 * - 软删 / 归档
 */
class SessionServiceTest {

    private SessionService sessionService;

    @Mock
    private SessionRepository sessionRepository;

    @Mock
    private MessageRepository messageRepository;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        sessionService = new SessionService(sessionRepository, messageRepository);
    }

    // ---------- createSession ----------

    @Test
    void createSession_normalizesModeAndDefaults() {
        when(sessionRepository.save(any())).thenAnswer(inv -> {
            SessionEntity s = inv.getArgument(0);
            s.setId(10L);
            return s;
        });

        SessionEntity s = sessionService.createSession(1L, "kb", null, null);

        assertEquals("KB", s.getMode());
        assertEquals("新会话", s.getTitle());
        assertEquals("ALL", s.getScopeTag());
        assertEquals("ACTIVE", s.getStatus());
        assertEquals(1L, s.getUserId());
    }

    @Test
    void createSession_normalizesModeAndTreatsInterviewAsUnknown() {
        when(sessionRepository.save(any())).thenAnswer(inv -> {
            SessionEntity s = inv.getArgument(0);
            s.setId(1L);
            return s;
        });

        assertEquals("KB", sessionService.createSession(1L, "kb", "ALL", "t").getMode());
        assertEquals("AGENT", sessionService.createSession(1L, "agent", "计网", "t").getMode());
        // 模拟面试已并入 KB 模式（单文档作用域 + applicationType=interview），
        // "interview" 不再是合法的模式码，按未知值兜底为 AGENT
        assertEquals("AGENT", sessionService.createSession(1L, "interview", "ALL", "t").getMode());
        // 未知 mode 兜底为 AGENT
        assertEquals("AGENT", sessionService.createSession(1L, "whatever", "ALL", "t").getMode());
    }

    @Test
    void createSession_keepsScopeTagWhenProvided() {
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        SessionEntity s = sessionService.createSession(1L, "kb", "计网", "TCP 问题");

        assertEquals("计网", s.getScopeTag());
        assertEquals("TCP 问题", s.getTitle());
    }

    // ---------- getSession 归属与软删 ----------

    @Test
    void getSession_otherUser_returnsEmpty() {
        SessionEntity owned = SessionEntity.builder()
                .id(5L).userId(2L).status("ACTIVE").build();
        when(sessionRepository.findById(5L)).thenReturn(Optional.of(owned));

        assertTrue(sessionService.getSession(5L, 1L).isEmpty());
    }

    @Test
    void getSession_deleted_returnsEmpty() {
        SessionEntity deleted = SessionEntity.builder()
                .id(5L).userId(1L).status("DELETED").build();
        when(sessionRepository.findById(5L)).thenReturn(Optional.of(deleted));

        assertTrue(sessionService.getSession(5L, 1L).isEmpty());
    }

    @Test
    void getSession_ownerActive_returnsSession() {
        SessionEntity active = SessionEntity.builder()
                .id(5L).userId(1L).status("ACTIVE").build();
        when(sessionRepository.findById(5L)).thenReturn(Optional.of(active));

        assertTrue(sessionService.getSession(5L, 1L).isPresent());
    }

    // ---------- ensureTitle ----------

    @Test
    void ensureTitle_firstQuestion_setsTruncatedTitle() {
        SessionEntity s = SessionEntity.builder().id(7L).title("新会话").build();
        when(sessionRepository.findById(7L)).thenReturn(Optional.of(s));
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        String longQ = "这是一个非常长的知识库提问".repeat(10); // > 30 字
        sessionService.ensureTitle(7L, longQ);

        assertEquals(30, s.getTitle().length());
        verify(sessionRepository).save(s);
    }

    @Test
    void ensureTitle_alreadyNamed_doesNotOverwrite() {
        SessionEntity s = SessionEntity.builder().id(7L).title("已有标题").build();
        when(sessionRepository.findById(7L)).thenReturn(Optional.of(s));

        sessionService.ensureTitle(7L, "新问题");

        assertEquals("已有标题", s.getTitle());
        verify(sessionRepository, never()).save(any());
    }

    // ---------- saveMessage / archive / delete ----------

    @Test
    void saveMessage_defaultsStatusAndEmptyContent() {
        when(messageRepository.save(any())).thenAnswer(inv -> {
            MessageEntity m = inv.getArgument(0);
            m.setId(99L);
            return m;
        });

        MessageEntity m = sessionService.saveMessage(1L, 1L, "USER", null, null, null);

        assertEquals("", m.getContent());
        assertEquals("DONE", m.getStatus());
        assertEquals("USER", m.getRole());
    }

    @Test
    void archiveSession_onlyWhenOwned() {
        SessionEntity mine = SessionEntity.builder().id(3L).userId(1L).status("ACTIVE").build();
        when(sessionRepository.findById(3L)).thenReturn(Optional.of(mine));

        sessionService.archiveSession(3L, 1L);
        verify(sessionRepository).archive(3L);

        sessionService.archiveSession(3L, 2L); // 他人
        verify(sessionRepository, times(1)).archive(3L);
    }

    @Test
    void deleteSession_onlyWhenOwned() {
        SessionEntity mine = SessionEntity.builder().id(3L).userId(1L).status("ACTIVE").build();
        when(sessionRepository.findById(3L)).thenReturn(Optional.of(mine));

        sessionService.deleteSession(3L, 1L);
        verify(sessionRepository).softDelete(3L);

        sessionService.deleteSession(3L, 99L);
        verify(sessionRepository, times(1)).softDelete(3L);
    }

    @Test
    void listSessions_delegatesToRepository() {
        when(sessionRepository.findByUserId(1L)).thenReturn(List.of());
        assertTrue(sessionService.listSessions(1L).isEmpty());
    }

    @Test
    void unarchiveAndRenameSession_onlyWhenOwned() {
        SessionEntity mine = SessionEntity.builder().id(3L).userId(1L).title("旧标题").status("ARCHIVED").build();
        when(sessionRepository.findById(3L)).thenReturn(Optional.of(mine));
        when(sessionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        sessionService.unarchiveSession(3L, 1L);
        verify(sessionRepository).unarchive(3L);

        Optional<SessionEntity> renamed = sessionService.renameSession(3L, 1L, "  新标题  ");
        assertTrue(renamed.isPresent());
        assertEquals("新标题", renamed.get().getTitle());
        verify(sessionRepository).save(mine);

        assertThrows(IllegalArgumentException.class, () -> sessionService.renameSession(3L, 1L, "   "));
    }
}
