package cn.ray.application.agent.context;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.application.session.model.MessageEntity;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 一次请求读取的历史快照。先做归属、消息边界检查，再使用结构化状态或兼容旧消息。 */
public record ConversationHistory(List<MessageEntity> questions, ConversationState state) {
    public static ConversationHistory resolve(List<MessageEntity> history, long userId, long sessionId,
                                               long currentMessageId, String scopeTag) {
        var owned = history.stream().filter(message -> Objects.equals(message.getUserId(), userId)
                        && Objects.equals(message.getSessionId(), sessionId)
                        && message.getId() != null && message.getId() < currentMessageId
                        && "DONE".equals(message.getStatus()))
                .sorted(Comparator.comparing(MessageEntity::getId).reversed()).toList();
        var questions = owned.stream().filter(message -> "USER".equals(message.getRole())
                && message.getContent() != null && !message.getContent().isBlank()).limit(6).toList();
        if (questions.isEmpty()) return new ConversationHistory(List.of(), null);
        String expectedScope = ConversationState.scope(scopeTag);
        for (int index = 0; index < questions.size(); index++) {
            MessageEntity candidate = questions.get(index);
            long questionId = candidate.getId();
            ConversationState matched = findCompletedState(owned, questionId);
            if (matched != null) {
                if (!matched.scopeTag().equals(expectedScope)) {
                    return new ConversationHistory(List.of(), null);
                }
                List<MessageEntity> effectiveQuestions = index == 0
                        ? questions
                        : List.copyOf(questions.subList(index, questions.size()));
                return new ConversationHistory(effectiveQuestions, matched);
            }
            // 最近一问尚未产生已完成的结构化回答（如用户中途取消或上游报错）：
            // 仅当该未完成消息是同话题省略式追问或澄清文档选择时，才允许跳过并恢复上一轮已完成状态；
            // 若该未完成消息已是独立新主题或记忆写入，立即阻断回借，防止旧主题串台。
            if (!isRecoverableAbortedFollowup(candidate.getContent(), questions, index, owned, expectedScope)) {
                break;
            }
        }
        // 已存在新格式但最近独立问题尚未成功收尾或作用域已变化，停止借用更早状态与主题。
        boolean structured = owned.stream().anyMatch(message -> message.getConversationStateJson() != null
                && !message.getConversationStateJson().isBlank());
        return new ConversationHistory(structured ? List.of() : questions, null);
    }

    private static ConversationState findCompletedState(List<MessageEntity> owned, long userMessageId) {
        for (MessageEntity answer : owned) {
            if (!"ASSISTANT".equals(answer.getRole()) || answer.getId() <= userMessageId) continue;
            var state = ConversationState.read(answer.getConversationStateJson());
            if (state != null && state.userMessageId() == userMessageId) {
                return state;
            }
        }
        return null;
    }

    private static boolean isRecoverableAbortedFollowup(String text, List<MessageEntity> questions, int index,
                                                        List<MessageEntity> owned, String expectedScope) {
        if (text == null || text.isBlank() || MemorySaveTool.requestedContent(text) != null) {
            return false;
        }
        if (ChatIntentRouter.isFollowup(text)) {
            return true;
        }
        if (index + 1 < questions.size()) {
            ConversationState earlier = findCompletedState(owned, questions.get(index + 1).getId());
            return earlier != null && earlier.scopeTag().equals(expectedScope) && earlier.isDocumentSelection(text);
        }
        return false;
    }
}
