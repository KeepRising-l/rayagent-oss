package cn.ray.runtime.trigger.http.common;

import cn.ray.domain.types.exception.BizException;
import cn.ray.domain.types.result.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * 全局异常兜底
 *
 * <p>此前没有 @RestControllerAdvice，控制器没显式 try/catch 的异常会以裸 500（ whitelabel / 堆栈）
 * 冒给前端。这里统一转成项目约定的 Result 信封；响应码仍走业务码（见 docs/B-缺陷清单.md B-10 的现状口径）。
 *
 * <p>注意：SSE（/api/chat/stream）不走这里——流已经开始后异常通过 SSE error 事件回传。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 业务异常：带业务码透传给前端展示 */
    @ExceptionHandler(BizException.class)
    public Result<Void> handleBiz(BizException e) {
        return Result.fail(e.getCode(), e.getMessage());
    }

    /** 请求参数/状态不合法：400 */
    @ExceptionHandler(IllegalArgumentException.class)
    public Result<Void> handleIllegalArgument(IllegalArgumentException e) {
        return Result.fail(400, e.getMessage());
    }

    /** 上传体积超出容器 multipart 上限（默认配置 20MB，与 kb.max-file-size 对齐） */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Result<Void> handleMaxUpload(MaxUploadSizeExceededException e) {
        return Result.fail(400, "文件大小超过限制（最大 20MB）");
    }

    /** 兜底：不把内部异常细节（类名/SQL/路径）回显给客户端，细节留在日志里 */
    @ExceptionHandler(Exception.class)
    public Result<Void> handleUnknown(Exception e) {
        log.error("[Unhandled] 未捕获异常", e);
        return Result.fail(500, "服务器内部错误，请稍后重试");
    }
}
