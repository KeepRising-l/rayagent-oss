package cn.ray.agent.service.session;

import cn.ray.agent.common.BizException;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.mapper.SessionMessageMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SessionService {

    private final SessionMessageMapper sessionMessageMapper;

    public ChatSession createSession(Long userId, String mode, String scopeTag, String title) {
        String normalizedMode = "kb".equalsIgnoreCase(mode) ? "kb" : "agent";
        String normalizedTitle = (title == null || title.isBlank()) ? "新会话" : truncate(title.trim(), 60);
        ChatSession session = ChatSession.builder()
                .userId(userId)
                .mode(normalizedMode)
                .title(normalizedTitle)
                .scopeTag(scopeTag == null || scopeTag.isBlank() ? "ALL" : scopeTag.trim())
                .status("ACTIVE")
                .build();
        sessionMessageMapper.insertSession(session);
        return sessionMessageMapper.findSessionByIdAndUserId(session.getId(), userId);
    }

    public ChatSession getOrCreateSession(Long userId, String sessionIdStr, String mode) {
        if (sessionIdStr != null && !sessionIdStr.isBlank()) {
            try {
                long sessionId = Long.parseLong(sessionIdStr.trim());
                ChatSession existing = sessionMessageMapper.findSessionByIdAndUserId(sessionId, userId);
                if (existing != null) {
                    return existing;
                }
            } catch (NumberFormatException ignored) {
                // 非数字临时会话 ID 自动创建新会话
            }
        }
        return createSession(userId, mode, "ALL", "新会话");
    }

    public ChatSession requireSession(Long sessionId, Long userId) {
        ChatSession session = sessionMessageMapper.findSessionByIdAndUserId(sessionId, userId);
        if (session == null) {
            throw new BizException(404, "会话不存在或无权访问");
        }
        return session;
    }

    public List<ChatSession> listSessions(Long userId, String mode) {
        return sessionMessageMapper.listSessionsByUser(userId, mode);
    }

    public void ensureTitleFromFirstQuestion(Long sessionId, String question) {
        if (question == null || question.isBlank()) {
            return;
        }
        sessionMessageMapper.updateTitleIfDefault(sessionId, truncate(question.trim(), 30));
    }

    public ChatSession rename(Long sessionId, Long userId, String title) {
        if (title == null || title.isBlank()) {
            throw new BizException(400, "标题不能为空");
        }
        int updated = sessionMessageMapper.updateTitle(sessionId, userId, truncate(title.trim(), 60));
        if (updated == 0) {
            throw new BizException(404, "会话不存在");
        }
        return sessionMessageMapper.findSessionByIdAndUserId(sessionId, userId);
    }

    public void deleteSession(Long sessionId, Long userId) {
        sessionMessageMapper.updateStatus(sessionId, userId, "DELETED");
    }

    public ChatMessageEntity saveMessage(Long sessionId, Long userId, String role,
                                         String content, String status, String citationsJson) {
        ChatMessageEntity entity = ChatMessageEntity.builder()
                .sessionId(sessionId)
                .userId(userId)
                .role(role)
                .content(content == null ? "" : content)
                .status(status == null ? "DONE" : status)
                .citations(citationsJson)
                .build();
        sessionMessageMapper.insertMessage(entity);
        sessionMessageMapper.touchSession(sessionId);
        return entity;
    }

    public List<ChatMessageEntity> listMessages(Long sessionId) {
        return sessionMessageMapper.listMessagesBySession(sessionId);
    }

    /**
     * 按时间正序返回本轮之前最近 limit 条已完成消息（SQL 倒序取最近 N 条后再反转为正序喂给模型）。
     */
    public List<ChatMessageEntity> listRecentHistory(Long sessionId, Long beforeMessageId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<ChatMessageEntity> desc = sessionMessageMapper.listRecentDoneMessagesBefore(sessionId, beforeMessageId, limit);
        List<ChatMessageEntity> chronological = new ArrayList<>(desc);
        Collections.reverse(chronological);
        return chronological;
    }

    private static String truncate(String text, int maxLen) {
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }
}
