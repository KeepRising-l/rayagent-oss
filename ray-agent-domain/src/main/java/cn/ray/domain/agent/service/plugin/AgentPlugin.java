package cn.ray.domain.agent.service.plugin;

/** 插件装配标识；当前只支持按注册名选择和绑定，运行回调按后续插件需求接入。 */
public interface AgentPlugin {
    String name();
}
