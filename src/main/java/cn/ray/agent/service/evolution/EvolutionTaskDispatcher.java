package cn.ray.agent.service.evolution;

import cn.ray.agent.entity.EvolutionTaskEntity;

public interface EvolutionTaskDispatcher {
    void publish(EvolutionTaskEntity.TaskMessage message) throws Exception;
}
