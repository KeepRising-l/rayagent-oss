package cn.ray.runtime;

import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;

import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.runtime.infrastructure.adapter.port.llm.MiMoModelAdapter;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 手动联调测试：真实调用小米 MiMo API。
 * 不设 MIMO_API_KEY 环境变量时自动跳过——密钥不入库（审计 P0-1 同类问题）。
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "MIMO_API_KEY", matches = ".+",
        disabledReason = "手动联调测试需真实 API key：设置 MIMO_API_KEY 环境变量后运行")
public class ReactLoopTest {

    @Test
    void testBasicChat() throws Exception {
        log.info("=== 测试：基本对话 ===");

        // 初始化模型
        MiMoModelAdapter adapter = new MiMoModelAdapter();
        var urlField = MiMoModelAdapter.class.getDeclaredField("apiUrl");
        urlField.setAccessible(true);
        urlField.set(adapter, "https://api.xiaomimimo.com/v1/chat/completions");
        var keyField = MiMoModelAdapter.class.getDeclaredField("apiKey");
        keyField.setAccessible(true);
        keyField.set(adapter, System.getenv("MIMO_API_KEY"));
        var modelField = MiMoModelAdapter.class.getDeclaredField("defaultModel");
        modelField.setAccessible(true);
        modelField.set(adapter, "mimo-v2.5-pro");
        
        // 创建 Agent
        AgentOptions options = AgentOptions.builder()
                .model("mimo-v2.5-pro")
                .systemPrompt("你是一个友好的助手。")
                .temperature(0.7)
                .maxTokens(500)
                .build();
        
        ReactLoopAgent agent = new ReactLoopAgent("test", options, 1L, adapter, new InMemoryToolRegistry());
        agent.setStreamDeltaSink(delta -> System.out.print(delta));
        
        // 发送消息
        CompletableFuture<String> future = agent.send("你好，请用一句话介绍Java。");
        String response = future.get(60, TimeUnit.SECONDS);
        
        log.info("响应: {}", response);
        assertNotNull(response);
        
        System.out.println("\n✅ 测试通过");
    }
}