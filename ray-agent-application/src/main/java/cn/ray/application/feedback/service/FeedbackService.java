package cn.ray.application.feedback.service;

import cn.ray.application.feedback.port.FeedbackRepository;
import cn.ray.domain.types.exception.BizException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户建议 / BUG 反馈（铃铛「提交建议」Tab）
 */
@Service
@RequiredArgsConstructor
public class FeedbackService {

    /** 与前端 textarea 的 maxlength 对齐；后端也拦一道，避免绕过前端塞超长文本 */
    public static final int MAX_LENGTH = 2000;

    private static final Set<String> TYPES = Set.of("SUGGESTION", "BUG");

    private final FeedbackRepository feedbackRepository;

    /**
     * 落库一条反馈
     *
     * @param type 非法值统一归到 SUGGESTION，而不是报错——分类只是给后台看的标签，
     *             没必要因为它让用户白填一次正文
     */
    public void submit(Long userId, String type, String content) {
        String text = content == null ? "" : content.trim();
        if (text.isEmpty()) {
            throw new BizException(400, "反馈内容不能为空");
        }
        if (text.length() > MAX_LENGTH) {
            throw new BizException(400, "反馈内容最多 " + MAX_LENGTH + " 字");
        }
        feedbackRepository.save(userId, TYPES.contains(type) ? type : "SUGGESTION", text);
    }

    /** 查询当前用户的历史反馈与处理答复 */
    public List<Map<String, Object>> listByUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return feedbackRepository.listByUser(userId);
    }
}
