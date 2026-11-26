package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.session.service.SessionService;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 未命中双出口 + 转智能问答（REQ-V2 F-15/F-48/F-49）
 *
 * <p>未命中时前端展示 5 张低分卡片 + 两个出口：
 * <ul>
 *   <li>全库再搜一次：新建作用域=ALL 的知识库会话，仅迁问题；</li>
 *   <li>转智能问答：新建 AGENT 会话并自动发起提问，仅带问题+作用域标签。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatTransferController {

    private final SessionService sessionService;

    /**
     * 转智能问答：新建会话，仅携带当前问题（不携带上下文）
     */
    @PostMapping("/transfer-to-agent")
    public Result<Map<String, Object>> transferToAgent(@RequestBody TransferRequest req,
                                                       jakarta.servlet.http.HttpServletRequest http) {
        long userId = AuthAttributes.currentUserId(http, req.getUserId());
        if (req.getQuestion() == null || req.getQuestion().isBlank()) {
            return Result.fail(400, "缺少问题文本");
        }
        String question = req.getQuestion().trim();
        // 只创建新会话并带上作用域标签（供写回知识库归属）；首条用户提问由前端流式发送时统一落库，避免重复插入两条 USER 消息
        SessionEntity s = sessionService.createSession(userId, "agent", req.getScopeTag(), question);
        sessionService.ensureTitle(s.getId(), question);
        return Result.success(Map.of(
                "sessionId", s.getId(),
                "mode", "AGENT",
                "scopeTag", s.getScopeTag(),
                "autoSend", true,
                "question", question,
                "hint", "已新建智能问答会话，仅迁移当前问题"
        ));
    }

    /**
     * 全库再搜一次：新建作用域=ALL 的知识库会话
     */
    @PostMapping("/retry-full-library")
    public Result<Map<String, Object>> retryFullLibrary(@RequestBody TransferRequest req,
                                                        jakarta.servlet.http.HttpServletRequest http) {
        long userId = AuthAttributes.currentUserId(http, req.getUserId());
        if (req.getQuestion() == null || req.getQuestion().isBlank()) {
            return Result.fail(400, "缺少问题文本");
        }
        String question = req.getQuestion().trim();
        SessionEntity s = sessionService.createSession(userId, "kb", "ALL", question);
        sessionService.ensureTitle(s.getId(), question);
        return Result.success(Map.of(
                "sessionId", s.getId(),
                "mode", "KB",
                "scopeTag", "ALL",
                "autoSend", true,
                "question", question,
                "hint", "已新建全库检索会话，仅迁移当前问题"
        ));
    }

    @lombok.Data
    public static class TransferRequest {
        private Long userId;
        private String question;
        private String scopeTag;
    }
}
