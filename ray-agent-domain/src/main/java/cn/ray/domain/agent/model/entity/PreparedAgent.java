package cn.ray.domain.agent.model.entity;

import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.plugin.AgentPlugin;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** 类型明确的装配结果；这里只携带运行对象，不发起模型或检索调用。 */
public sealed interface PreparedAgent permits PreparedAgent.Chat, PreparedAgent.Knowledge {
    AgentExecutionType type();
    List<AgentPlugin> plugins();

    record Chat(ReactLoopAgent agent, List<AgentPlugin> plugins) implements PreparedAgent {
        public Chat {
            Objects.requireNonNull(agent, "agent");
            plugins = List.copyOf(plugins);
        }
        @Override public AgentExecutionType type() { return AgentExecutionType.REACT; }
    }

    record Knowledge(AgentExecutionType type, KnowledgeAnswerService answers, Long userId,
                     Collection<String> scopeTags, ModelConfig settings, String documentPrompt,
                     List<ModelMessage> history, List<AgentPlugin> plugins) implements PreparedAgent {
        public Knowledge {
            if (type != AgentExecutionType.RAG && type != AgentExecutionType.DOCUMENT) {
                throw new IllegalArgumentException("知识库装配结果的执行类型无效");
            }
            Objects.requireNonNull(answers, "answers");
            Objects.requireNonNull(settings, "settings");
            scopeTags = scopeTags == null ? null : List.copyOf(scopeTags);
            history = List.copyOf(history);
            plugins = List.copyOf(plugins);
        }
        @Override public String toString() { return "PreparedKnowledge[type=" + type + "]"; }
    }
}
