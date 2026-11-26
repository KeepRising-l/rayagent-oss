package cn.ray.runtime.support;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher;
import cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode;
import cn.ray.domain.agent.service.execution.node.ReactExecutionNode;
import cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;

/** 使用真实分发器；仅把应用排队设为当前线程，模型与流仍保留真实异步边界。 */
public final class ChatTestSupport {
    private ChatTestSupport() {}
    public static AgentExecutionService executions() {
        return new AgentExecutionService(new ExecutionDispatcher(new ReactExecutionNode(), new KnowledgeExecutionNode()),
                new ExecutionLifecycleNode());
    }
    public static ChatApplicationService chats(AgentChatService agents, KbChatService knowledge, ChatIntentRouter router,
            DocumentReadPort documents, SessionService sessions, TagService tags, UsageCollector usage, AuthService auth) {
        return new ChatApplicationService(agents, knowledge, router, documents, sessions, tags, auth, executions(),
                new FinalizeNode(sessions, usage), Runnable::run);
    }
}
