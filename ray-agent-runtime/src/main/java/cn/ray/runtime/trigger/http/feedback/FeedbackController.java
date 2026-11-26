package cn.ray.runtime.trigger.http.feedback;

import cn.ray.application.feedback.service.FeedbackService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.exception.BizException;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 用户建议 / BUG 反馈（铃铛「提交建议」Tab）
 *
 * <p>userId 取令牌属性，避免有人替别人提交反馈。
 */
@Slf4j
@RestController
@RequestMapping("/api/feedback")
@RequiredArgsConstructor
public class FeedbackController {

    private final FeedbackService feedbackService;

    /** 当前用户提交的历史反馈与处理结果 */
    @GetMapping("/my")
    public Result<List<Map<String, Object>>> myFeedbacks(HttpServletRequest request) {
        Long userId = AuthAttributes.currentUserId(request, null);
        return Result.success(feedbackService.listByUser(userId));
    }

    /**
     * body: { "type": "SUGGESTION" | "BUG", "content": "正文" }
     */
    @PostMapping
    public Result<Boolean> submit(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            Long userId = AuthAttributes.currentUserId(request, null);
            feedbackService.submit(
                    userId,
                    text(body == null ? null : body.get("type")),
                    text(body == null ? null : body.get("content")));
            return Result.success(true);
        } catch (BizException e) {
            return Result.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("[Feedback] 提交失败", e);
            return Result.fail("提交失败，请稍后重试");
        }
    }

    /** body 里的值可能是 null / 数字 / 布尔，统一成字符串再交给业务层校验 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
