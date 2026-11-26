package cn.ray.runtime.trigger.http.kb;

import cn.ray.application.kb.service.KnowledgeWriteService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.exception.BizException;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 知识库写入接口（REQ-V2 F-52）
 *
 * <p>智能问答回答完成后，前端弹出「要不要写入知识库」，用户确认后调本接口。
 * <p>只写入、不提供删除（Agent 无删除权限）。
 */
@Slf4j
@RestController
@RequestMapping("/api/kb/write")
@RequiredArgsConstructor
public class KnowledgeWriteController {

    private final KnowledgeWriteService knowledgeWriteService;

    /**
     * body:
     * {
     *   "userId": 1,
     *   "mode": "NEW" | "APPEND",
     *   "title": "可选，NEW 时用",
     *   "tag": "可选，归属标签（建议传会话 scopeTag）",
     *   "documentId": 123,   // APPEND 必填
     *   "content": "Markdown 正文"
     * }
     */
    @PostMapping
    public Result<Map<String, Object>> write(@RequestBody WriteRequest req,
                                             jakarta.servlet.http.HttpServletRequest http) {
        try {
            long userId = AuthAttributes.currentUserId(http, req.getUserId());
            KnowledgeWriteService.WriteResult result;
            if ("APPEND".equalsIgnoreCase(req.getMode())) {
                if (req.getDocumentId() == null) {
                    return Result.fail(400, "APPEND 模式必须提供 documentId");
                }
                result = knowledgeWriteService.appendTo(userId, req.getDocumentId(), req.getContent());
            } else {
                result = knowledgeWriteService.writeNew(userId, req.getTitle(), req.getTag(), req.getContent());
            }
            return Result.success(Map.of(
                    "documentId", result.documentId(),
                    "chunkCount", result.chunkCount(),
                    "mode", result.mode()
            ));
        } catch (BizException e) {
            return e.getCode() >= 500
                    ? Result.fail(e.getCode(), "写入失败，请稍后重试")
                    : Result.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("[Write] 入库失败", e);
            return Result.fail("写入失败，请稍后重试");
        }
    }

    @lombok.Data
    public static class WriteRequest {
        private Long userId;
        /** NEW / APPEND */
        private String mode;
        private String title;
        private String tag;
        private Long documentId;
        private String content;
    }
}
