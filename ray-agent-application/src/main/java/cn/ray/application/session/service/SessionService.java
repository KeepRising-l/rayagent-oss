package cn.ray.application.session.service;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.content.MessageContent;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.port.SessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Optional;

/**
 * 会话服务 - 会话/消息的读写编排（纯 POJO，由组装层注册 Bean）
 *
 * <p>REQ-V2：用户—会话 1:N，会话—消息 1:N；删除会话后消息不可见；归档仅改列表可见性。
 */
@Slf4j
@RequiredArgsConstructor
public class SessionService {

    private final SessionRepository sessionRepository;
    private final MessageRepository messageRepository;

    /**
     * 新建会话。scopeTag 为 null 表示「全库」。
     */
    public SessionEntity createSession(Long userId, String mode, String scopeTag, String title) {
        String normalizedTitle = (title == null || title.isBlank())
                ? "新会话"
                : (title.trim().length() > 30 ? title.trim().substring(0, 30) : title.trim());
        SessionEntity session = SessionEntity.builder()
                .userId(userId)
                .mode(normalizeMode(mode))
                // 空标题统一「新会话」，超长标题截断至 30 字，避免 null 或超长串进列
                .title(normalizedTitle)
                .scopeTag(scopeTag == null || scopeTag.isBlank() ? "ALL" : scopeTag)
                .status("ACTIVE")
                .build();
        SessionEntity saved = sessionRepository.save(session);
        log.info("[Session] created id={}, userId={}, mode={}", saved.getId(), userId, mode);
        return saved;
    }

    /**
     * 取已有会话；不存在或不属于该用户时返回 empty。
     */
    public Optional<SessionEntity> getSession(Long sessionId, Long userId) {
        return sessionRepository.findById(sessionId)
                .filter(s -> s.getUserId().equals(userId))
                // 软删/不可见的不返回
                .filter(s -> !"DELETED".equals(s.getStatus()));
    }

    /**
     * 我的会话列表（含归档，不含删除），按更新时间倒序。
     */
    public List<SessionEntity> listSessions(Long userId) {
        return sessionRepository.findByUserId(userId);
    }

    /**
     * 首问时若无标题则截断生成（取前 30 字）。
     */
    public void ensureTitle(Long sessionId, String firstQuestion) {
        sessionRepository.findById(sessionId).ifPresent(s -> {
            if ("新会话".equals(s.getTitle()) && firstQuestion != null && !firstQuestion.isBlank()) {
                String t = firstQuestion.trim().length() > 30
                        ? firstQuestion.trim().substring(0, 30)
                        : firstQuestion.trim();
                s.setTitle(t);
                sessionRepository.save(s);
            }
        });
    }

    /**
     * 保存一条消息；返回带 id 的实体。
     */
    public MessageEntity saveMessage(Long sessionId, Long userId, String role,
                                     String content, String status, String citationsJson) {
        return saveMessage(sessionId, userId, role, content, status, citationsJson, null);
    }

    public MessageEntity saveMessage(Long sessionId, Long userId, String role,
                                     String content, String status, String citationsJson, String attachmentsJson) {
        return saveMessage(sessionId, userId, role, content, status, citationsJson, attachmentsJson, null);
    }

    public MessageEntity saveMessage(Long sessionId, Long userId, String role,
                                     String content, String status, String citationsJson, String attachmentsJson,
                                     String conversationStateJson) {
        MessageEntity msg = MessageEntity.builder()
                .sessionId(sessionId)
                .userId(userId)
                .role(role)
                .content("ASSISTANT".equals(role) ? MessageContent.prepareGenerated(content) : content == null ? "" : content)
                .status(status == null ? "DONE" : status)
                .citationsJson(citationsJson)
                .attachmentsJson(attachmentsJson)
                .conversationStateJson(conversationStateJson)
                .build();
        return messageRepository.save(msg);
    }

    public List<MessageEntity> listMessages(Long sessionId) {
        return messageRepository.findBySessionId(sessionId);
    }

    public record QuizSubmission(String content, String prompt) {}

    /** Own session, own saved quiz, existing option only; never trust a question supplied by a client. */
    public QuizSubmission submitQuiz(Long sessionId, Long userId, Long messageId, String blockId, String optionId) {
        if (getSession(sessionId, userId).isEmpty()) throw new IllegalArgumentException("会话不存在");
        MessageEntity message = messageRepository.findBySessionId(sessionId).stream()
                .filter(m -> java.util.Objects.equals(m.getId(), messageId) && java.util.Objects.equals(m.getUserId(), userId)
                        && "ASSISTANT".equals(m.getRole()) && "DONE".equals(m.getStatus()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("题目消息不存在或尚未完成"));
        var located = MessageContent.blocks(message.getContent()).stream()
                .filter(b -> b.id().equals(blockId) && "quiz".equals(b.block().path("type").asText()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("题目不存在"));
        var quiz = located.block();
        if (quiz.path("submitted").asBoolean()) throw new IllegalArgumentException("该题已经提交，请查看后续讲解");
        com.fasterxml.jackson.databind.JsonNode chosen = null;
        for (var option : quiz.path("options")) if (option.path("id").asText().equals(optionId)) chosen = option;
        if (chosen == null) throw new IllegalArgumentException("选项不存在");
        quiz.put("selectedOptionId", optionId);
        quiz.put("submitted", true);
        String updated = MessageContent.replace(message.getContent(), located);
        if (!messageRepository.compareAndSetContent(messageId, sessionId, userId, message.getContent(), updated))
            throw new IllegalArgumentException("题目状态已更新，请刷新会话");
        String prompt = "我提交了这道选择题的答案，请判断并讲解依据（不要重新生成同一道选择题）：\n题目："
                + quiz.path("question").asText() + "\n选项：" + quiz.path("options")
                + "\n我的选择：" + chosen.path("label").asText();
        return new QuizSubmission(updated, prompt);
    }

    /**
     * 最近 limit 条消息（KB 改写历史等只需最近几轮，LIMIT 下推到 SQL）
     */
    public List<MessageEntity> listRecentMessages(Long sessionId, int limit) {
        return messageRepository.findRecentBySessionId(sessionId, limit);
    }

    public void archiveSession(Long sessionId, Long userId) {
        getSession(sessionId, userId).ifPresent(s -> {
            sessionRepository.archive(sessionId);
            log.info("[Session] archived id={}", sessionId);
        });
    }

    public void unarchiveSession(Long sessionId, Long userId) {
        getSession(sessionId, userId).ifPresent(s -> {
            sessionRepository.unarchive(sessionId);
            log.info("[Session] unarchived id={}", sessionId);
        });
    }

    public Optional<SessionEntity> renameSession(Long sessionId, Long userId, String title) {
        String normalized = title == null ? "" : title.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("会话标题不能为空");
        }
        if (normalized.length() > 60) {
            normalized = normalized.substring(0, 60);
        }
        final String nextTitle = normalized;
        return getSession(sessionId, userId).map(s -> {
            s.setTitle(nextTitle);
            sessionRepository.save(s);
            return s;
        });
    }

    public void deleteSession(Long sessionId, Long userId) {
        getSession(sessionId, userId).ifPresent(s -> {
            sessionRepository.softDelete(sessionId);
            log.info("[Session] deleted id={}", sessionId);
        });
    }

    /**
     * 前端 mode 是小写（kb/agent），库内存大写码，统一在此归一化。
     */
    private String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "AGENT";
        }
        return switch (mode.toLowerCase()) {
            case "kb" -> "KB";
            default -> "AGENT";
        };
    }

    /**
     * 设置会话的应用场景（RAG V2）：chat / interview / deep_read
     */
    public void setApplicationType(Long sessionId, String applicationType) {
        sessionRepository.updateApplicationType(sessionId, applicationType);
        log.info("[Session] set applicationType={} for id={}", applicationType, sessionId);
    }

    /**
     * 按模式查会话（KB / AGENT），供会话列表按模式分开
     */
    public List<SessionEntity> listSessionsByMode(Long userId, String mode) {
        return sessionRepository.findByUserIdAndMode(userId, normalizeMode(mode));
    }
}
