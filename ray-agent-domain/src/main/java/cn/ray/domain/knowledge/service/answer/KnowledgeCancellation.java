package cn.ray.domain.knowledge.service.answer;

import cn.ray.domain.agent.service.execution.ExecutionCancellation;

/** 保留知识库原有调用入口；实际使用统一的请求取消源。 */
public class KnowledgeCancellation extends ExecutionCancellation {}
