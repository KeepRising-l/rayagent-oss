package cn.ray.runtime.trigger.http.feedback;

import cn.ray.application.feedback.port.FeedbackRepository;
import cn.ray.application.feedback.service.FeedbackService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeedbackControllerTest {

    @Test
    void submitAndListMyFeedbacksPreserveUserScopeAndReply() {
        FeedbackRepository repo = mock(FeedbackRepository.class);
        when(repo.listByUser(7L)).thenReturn(List.of(
                Map.of("id", 3L, "type", "SUGGESTION", "content", "增加导出 Markdown", "status", "DONE", "adminReply", "已支持右上角一键导出")
        ));
        FeedbackService service = new FeedbackService(repo);
        FeedbackController controller = new FeedbackController(service);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(AuthAttributes.AUTH_USER_ID, 7L);

        Result<Boolean> submitRes = controller.submit(Map.of("type", "SUGGESTION", "content", "  增加导出 Markdown  "), req);
        assertEquals(200, submitRes.getCode());
        assertEquals(Boolean.TRUE, submitRes.getData());
        verify(repo).save(7L, "SUGGESTION", "增加导出 Markdown");

        Result<List<Map<String, Object>>> myRes = controller.myFeedbacks(req);
        assertEquals(200, myRes.getCode());
        assertEquals(1, myRes.getData().size());
        assertEquals("已支持右上角一键导出", myRes.getData().get(0).get("adminReply"));
    }
}
