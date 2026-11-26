package cn.ray.runtime.trigger.http.chat.sse;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * SSE 响应上的异常不再走 {@code Result} 信封。
 *
 * <p>背景：客户端中途断开时，{@code SseEmitter.send} 抛 {@code IOException}，Spring 在异步派发时
 * 把它当作处理器异常交给 {@code @RestControllerAdvice}；而响应 {@code Content-Type} 已经是
 * {@code text/event-stream}，写 {@code Result} 必然失败，于是一次断连打出三条 ERROR
 * （未捕获异常、异常处理器失败、Servlet 异常）。
 *
 * <p>这里在默认解析链之前截住：只要响应是流式或请求已进入异步阶段，就返回空 ModelAndView
 * 标记"已处理、无需渲染"，把断连按传输层事件对待。非流式请求返回 {@code null}，
 * 继续交给默认链，行为不变。
 */
@Slf4j
public class SseExceptionResolver implements HandlerExceptionResolver, Ordered {

    private static final String EVENT_STREAM = "text/event-stream";

    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                         Object handler, Exception failure) {
        if (!isStreaming(request, response)) return null;
        if (failure instanceof IOException) {
            // 连接已断，写不回去任何东西，也不需要堆栈噪音
            log.debug("[SSE] 连接已断开，跳过异常信封: {}", failure.getMessage());
        } else {
            log.warn("[SSE] 流式响应期间异常，跳过异常信封: {}", failure.toString());
        }
        // 空 ModelAndView 表示"异常已处理且无需渲染"，DispatcherServlet 不会再调用异常通知器
        return new ModelAndView();
    }

    private static boolean isStreaming(HttpServletRequest request, HttpServletResponse response) {
        String contentType = response.getContentType();
        if (contentType != null && contentType.toLowerCase().startsWith(EVENT_STREAM)) return true;
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains(EVENT_STREAM) && request.isAsyncStarted();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
