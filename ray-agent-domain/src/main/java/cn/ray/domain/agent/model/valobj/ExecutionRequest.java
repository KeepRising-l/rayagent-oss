package cn.ray.domain.agent.model.valobj;

import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.service.execution.ExecutionControl;
import java.util.Objects;

/** question 保留用户原句，retrievalQuery 仅为 RAG 提供可选检索输入。streamContent 控制增量输出。 */
public record ExecutionRequest(PreparedAgent prepared, String question, boolean streamContent,
                               java.util.List<String> imageUrls, String retrievalQuery, ExecutionControl control) {
    public ExecutionRequest(PreparedAgent prepared, String question, boolean streamContent) {
        this(prepared, question, streamContent, java.util.List.of(), null, null);
    }
    public ExecutionRequest(PreparedAgent prepared, String question, boolean streamContent, java.util.List<String> imageUrls) {
        this(prepared, question, streamContent, imageUrls, null, null);
    }
    public ExecutionRequest(PreparedAgent prepared, String question, boolean streamContent,
                            java.util.List<String> imageUrls, String retrievalQuery) {
        this(prepared, question, streamContent, imageUrls, retrievalQuery, null);
    }
    public ExecutionRequest {
        Objects.requireNonNull(prepared);
        Objects.requireNonNull(question);
        imageUrls = imageUrls == null ? java.util.List.of() : java.util.List.copyOf(imageUrls);
    }
}
