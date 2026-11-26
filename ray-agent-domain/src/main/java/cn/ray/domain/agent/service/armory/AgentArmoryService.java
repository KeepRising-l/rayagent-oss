package cn.ray.domain.agent.service.armory;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;

import java.util.Objects;
import java.util.concurrent.CancellationException;

/** 单次调用创建单独上下文。装配失败时清理已经构造的 Agent。 */
public final class AgentArmoryService {
    private final DefaultArmoryFactory factory;
    public AgentArmoryService(DefaultArmoryFactory factory) { this.factory = Objects.requireNonNull(factory); }
    public PreparedAgent assemble(ArmoryRequest request) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(request.getCancellation(), "cancellation");
        ArmoryContext context = new ArmoryContext();
        try {
            for (ArmoryNode node : factory.nodes()) {
                if (request.getCancellation().isCancelled()) throw new CancellationException("装配已取消");
                node.apply(request, context);
            }
            return Objects.requireNonNull(context.getResult(), "装配没有产生运行对象");
        } catch (RuntimeException | Error failure) {
            if (context.getAgent() != null) context.getAgent().close();
            throw failure;
        }
    }
}
