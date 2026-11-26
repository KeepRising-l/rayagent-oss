package cn.ray.runtime.trigger.http.chat.sse;

import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/** 断连异常只在流式响应上被截住，普通接口仍然交给 GlobalExceptionHandler。 */
class SseExceptionResolverTest {
    private final SseExceptionResolver resolver = new SseExceptionResolver();

    @Test void eventStreamResponseHandsTheExceptionToTheContainerWithoutRendering() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        var resolved = resolver.resolveException(new MockHttpServletRequest(), response, new Object(),
                new IOException("Connection reset by peer"));
        assertNotNull(resolved, "流式响应上的异常必须被标记为已处理");
        assertTrue(resolved.isEmpty(), "空 ModelAndView 才会让 DispatcherServlet 跳过渲染");
        assertEquals("", response.getContentAsString(), "不能往已断开的流里写任何内容");
    }

    @Test void asyncRequestAcceptingEventStreamIsTreatedAsStreaming() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Accept", MediaType.TEXT_EVENT_STREAM_VALUE);
        request.setAsyncSupported(true);
        request.startAsync();
        var resolved = resolver.resolveException(request, new MockHttpServletResponse(), new Object(),
                new IllegalStateException("流中途失败"));
        assertNotNull(resolved);
        assertTrue(resolved.isEmpty());
    }

    @Test void ordinaryJsonRequestStillFallsThroughToTheGlobalHandler() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        assertNull(resolver.resolveException(new MockHttpServletRequest(), response, new Object(),
                new IllegalStateException("boom")));
    }

    @Test void requestWithoutContentTypeAndWithoutAsyncFallsThrough() {
        assertNull(resolver.resolveException(new MockHttpServletRequest(), new MockHttpServletResponse(),
                new Object(), new IOException("reset")));
    }

    @Test void runsBeforeTheDefaultResolvers() {
        assertEquals(Ordered.HIGHEST_PRECEDENCE, resolver.getOrder());
    }
}
