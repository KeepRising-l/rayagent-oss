package cn.ray.domain.agent.service.armory;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;

/** 一类装配职责，对请求独立的上下文写入产物。 */
public interface ArmoryNode {
    void apply(ArmoryRequest request, ArmoryContext context);
}
