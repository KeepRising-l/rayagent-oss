package cn.ray.runtime.trigger.http.interview;

import cn.ray.application.interview.service.InterviewService;
import cn.ray.application.interview.model.InterviewEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.service.SessionService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InterviewControllerTest {

    @Mock private InterviewService interviewService;
    @Mock private SessionService sessionService;

    private InterviewController controller;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        controller = new InterviewController(interviewService, sessionService);
    }

    @Test
    void startRejectsAnotherUsersSession() {
        when(interviewService.findInProgress(1L)).thenReturn(Optional.empty());
        when(sessionService.getSession(9L, 1L)).thenReturn(Optional.empty());

        InterviewController.StartRequest request = new InterviewController.StartRequest();
        request.setSessionId(9L);

        Result<?> result = controller.start(request, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals(404, result.getCode());
        verify(interviewService, never()).start(anyLong(), anyLong(), any(), any());
    }

    @Test
    void startCreatesOwnedInterviewSessionWhenMissing() {
        when(interviewService.findInProgress(1L)).thenReturn(Optional.empty());
        // 面试并入 KB 模式：建 kb 会话 + 作用域锁定素材文档，再标记 applicationType=interview
        when(sessionService.createSession(1L, "kb", "document:3", "模拟面试 · Java"))
                .thenReturn(SessionEntity.builder().id(8L).build());
        when(interviewService.start(1L, 8L, 3L, "Java"))
                .thenReturn(InterviewEntity.builder().id(5L).sessionId(8L).userId(1L).build());

        InterviewController.StartRequest request = new InterviewController.StartRequest();
        request.setDocumentId(3L);
        request.setDocumentTitle("Java");

        Result<?> result = controller.start(request, requestWithUser(1L));

        assertEquals(200, result.getCode());
        verify(sessionService).createSession(1L, "kb", "document:3", "模拟面试 · Java");
        verify(sessionService).setApplicationType(8L, "interview");
        verify(interviewService).start(1L, 8L, 3L, "Java");
    }

    @Test
    void startRejectsMissingDocumentId() {
        InterviewController.StartRequest request = new InterviewController.StartRequest();
        request.setDocumentTitle("Java");

        Result<?> result = controller.start(request, requestWithUser(1L));

        assertEquals(400, result.getCode());
        verify(sessionService, never()).createSession(anyLong(), any(), any(), any());
        verify(interviewService, never()).start(anyLong(), any(), any(), any());
    }

    @Test
    void startAutoClosesOrphanedInProgressInterviewWhenItsSessionWasDeleted() {
        InterviewEntity orphaned = InterviewEntity.builder()
                .id(4L).userId(1L).sessionId(99L).status("IN_PROGRESS").build();
        when(interviewService.findInProgress(1L)).thenReturn(Optional.of(orphaned));
        when(sessionService.getSession(99L, 1L)).thenReturn(Optional.empty());
        when(sessionService.createSession(1L, "kb", "document:3", "模拟面试 · 简历"))
                .thenReturn(SessionEntity.builder().id(18L).build());
        when(interviewService.start(1L, 18L, 3L, "简历"))
                .thenReturn(InterviewEntity.builder().id(6L).sessionId(18L).userId(1L).build());

        InterviewController.StartRequest request = new InterviewController.StartRequest();
        request.setDocumentId(3L);
        request.setDocumentTitle("简历");

        Result<?> result = controller.start(request, requestWithUser(1L));

        assertEquals(200, result.getCode());
        verify(interviewService).complete(4L, 1L, "");
        verify(interviewService).start(1L, 18L, 3L, "简历");
    }

    @Test
    void deleteRemovesOwnedInterviewRecord() {
        when(interviewService.delete(7L, 1L)).thenReturn(true);

        Result<?> result = controller.delete(7L, 1L, requestWithUser(1L));

        assertEquals(200, result.getCode());
        verify(interviewService).delete(7L, 1L);
    }

    private static MockHttpServletRequest requestWithUser(long userId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthAttributes.AUTH_USER_ID, userId);
        return request;
    }
}
