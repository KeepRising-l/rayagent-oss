package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.port.SessionRepository;
import cn.ray.application.session.service.SessionService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatTransferControllerTest {

    @Test
    void transferToAgentAndRetryFullLibraryCreateTruncatedTitleSessionWithoutDuplicateUserMessage() {
        SessionRepository sessionRepo = mock(SessionRepository.class);
        MessageRepository messageRepo = mock(MessageRepository.class);
        when(sessionRepo.save(any())).thenAnswer(inv -> {
            SessionEntity s = inv.getArgument(0);
            if (s.getId() == null) s.setId(88L);
            return s;
        });
        when(sessionRepo.findById(88L)).thenReturn(Optional.empty());

        SessionService sessionService = new SessionService(sessionRepo, messageRepo);
        ChatTransferController controller = new ChatTransferController(sessionService);

        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setAttribute(AuthAttributes.AUTH_USER_ID, 3L);

        String longQuestion = "这是一个超过三十个字符的超长知识库未命中提问文本用于验证会话标题截断不会溢出数据库字段";
        ChatTransferController.TransferRequest req = new ChatTransferController.TransferRequest();
        req.setQuestion(longQuestion);
        req.setScopeTag("Java");

        var agentRes = controller.transferToAgent(req, http);
        assertTrue(agentRes.isSuccess());
        assertEquals(88L, agentRes.getData().get("sessionId"));
        assertEquals("AGENT", agentRes.getData().get("mode"));
        assertEquals(longQuestion, agentRes.getData().get("question"));

        var kbRes = controller.retryFullLibrary(req, http);
        assertTrue(kbRes.isSuccess());
        assertEquals("KB", kbRes.getData().get("mode"));
        assertEquals("ALL", kbRes.getData().get("scopeTag"));

        verify(sessionRepo, atLeastOnce()).save(argThat(s -> s.getTitle() != null && s.getTitle().length() <= 30));
        verifyNoInteractions(messageRepo);
    }
}
