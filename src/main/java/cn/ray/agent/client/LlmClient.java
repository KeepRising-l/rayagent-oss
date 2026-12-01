package cn.ray.agent.client;

import cn.ray.agent.common.BizException;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * OpenAI Chat Completions 兼容大模型客户端（纯 JDK HttpClient + BufferedReader 直白实现）。
 *
 * 为什么拆掉原来的 JDK Flow.Publisher / Flow.Subscription 背压状态机？
 * 1. 大模型流式接口本质上就是一个普通的 HTTP 长连接，服务端按行推送 "data: {...}" 文本。
 * 2. 直接用 BufferedReader.readLine() 跑 while 循环，每读到一块文本立刻回调给 SseEmitter，
 *    代码不到百行，没有锁竞争和背压死锁隐患。
 * 3. 把 InputStream 放在 try-with-resources 中：一旦前端用户关掉网页（cancelled 为 true），
 *    直接 break 退出循环即可自动关闭底层 TCP 连接，让大模型服务端立刻停止计费生成。
 */
@Slf4j
@Component
public class LlmClient {

    @Value("${llm.base-url:https://api.deepseek.com}")
    private String baseUrl;

    @Value("${llm.api-key:}")
    private String apiKey;

    @Value("${llm.model:deepseek-chat}")
    private String model;

    @Value("${llm.temperature:0.5}")
    private double defaultTemperature;

    @Value("${llm.max-tokens:2048}")
    private int maxTokens;

    @Value("${llm.timeout-seconds:90}")
    private int timeoutSeconds;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    public record StreamResult(String content, List<LlmMessage.ToolCall> toolCalls, String finishReason) {}

    /**
     * 流式对话调用（支持同步吐字给前端 + 流式碎片拼接 tool_calls）。
     */
    public StreamResult streamChat(String systemPrompt,
                                   List<LlmMessage> messages,
                                   List<AgentTool> tools,
                                   Consumer<String> onDelta,
                                   AtomicBoolean cancelled) {
        return streamChat(systemPrompt, messages, tools, defaultTemperature, onDelta, cancelled);
    }

    public StreamResult streamChat(String systemPrompt,
                                   List<LlmMessage> messages,
                                   List<AgentTool> tools,
                                   double temperature,
                                   Consumer<String> onDelta,
                                   AtomicBoolean cancelled) {
        ensureConfigured();
        String endpoint = normalizeChatEndpoint(baseUrl);
        String requestBody = buildRequestBody(systemPrompt, messages, tools, temperature, true);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey.trim())
                .timeout(Duration.ofSeconds(Math.max(10, timeoutSeconds)))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        StringBuilder fullContent = new StringBuilder();
        // 为什么要按 index 用 Map<Integer, ToolCallAccumulator> 攒碎片？
        // OpenAI 流式返回工具调用时，第 1 个 chunk 给 id 和函数名，后续十几个 chunk 每次只吐几个字符的 arguments JSON 片段；
        // 且模型单轮可能同时发起多个工具调用（index=0, index=1），必须按 index 分别累加，流结束才是合法 JSON。
        Map<Integer, ToolCallAccumulator> toolCallMap = new LinkedHashMap<>();
        String finishReason = null;

        try {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                try (InputStream errIn = response.body()) {
                    String errBody = new String(errIn.readNBytes(2048), StandardCharsets.UTF_8);
                    log.warn("[LLM] 上游返回非 200 状态码 status={} body={}", response.statusCode(), errBody);
                }
                throw new BizException(502, "大模型服务调用失败（HTTP " + response.statusCode() + "）");
            }

            try (InputStream bodyStream = response.body();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelled != null && cancelled.get()) {
                        // 直接跳出，try-with-resources 会立即关闭底层 InputStream 中断网络流
                        break;
                    }
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if (data.isEmpty()) {
                        continue;
                    }
                    if ("[DONE]".equals(data)) {
                        break;
                    }

                    JsonNode root = objectMapper.readTree(data);
                    JsonNode choice = root.path("choices").path(0);
                    if (choice.isMissingNode()) {
                        continue;
                    }

                    JsonNode finishNode = choice.path("finish_reason");
                    if (finishNode.isTextual()) {
                        finishReason = finishNode.asText();
                    }

                    JsonNode delta = choice.path("delta");
                    // 1. 普通回答文本增量：边读边往外推，实现前端打字机效果
                    String contentDelta = delta.path("content").asText("");
                    if (!contentDelta.isEmpty()) {
                        fullContent.append(contentDelta);
                        if (onDelta != null) {
                            onDelta.accept(contentDelta);
                        }
                    }

                    // 2. 工具调用碎片增量：按 index 归并 id、name 和分段 arguments
                    JsonNode toolCallsNode = delta.path("tool_calls");
                    if (toolCallsNode.isArray()) {
                        for (JsonNode tcNode : toolCallsNode) {
                            int idx = tcNode.path("index").asInt(0);
                            ToolCallAccumulator acc = toolCallMap.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                            String id = tcNode.path("id").asText("");
                            if (!id.isEmpty()) {
                                acc.id = id;
                            }
                            JsonNode fnNode = tcNode.path("function");
                            String name = fnNode.path("name").asText("");
                            if (!name.isEmpty()) {
                                acc.name = name;
                            }
                            String argPart = fnNode.path("arguments").asText("");
                            if (!argPart.isEmpty()) {
                                acc.arguments.append(argPart);
                            }
                        }
                    }
                }
            }
        } catch (BizException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(499, "大模型调用已中断");
        } catch (Exception e) {
            if (cancelled != null && cancelled.get()) {
                return new StreamResult(fullContent.toString(), List.of(), "cancelled");
            }
            log.error("[LLM] 流式请求异常", e);
            throw new BizException(502, "连接大模型服务异常，请检查网络或配置");
        }

        List<LlmMessage.ToolCall> toolCalls = new ArrayList<>(toolCallMap.size());
        for (ToolCallAccumulator acc : toolCallMap.values()) {
            String args = acc.arguments.isEmpty() ? "{}" : acc.arguments.toString();
            String callId = (acc.id == null || acc.id.isBlank()) ? "call_" + System.nanoTime() : acc.id;
            toolCalls.add(new LlmMessage.ToolCall(callId, acc.name, args));
        }
        return new StreamResult(fullContent.toString(), toolCalls, finishReason);
    }

    /**
     * 非流式同步短调用（供多轮查询改写等轻量前置步骤使用）。
     */
    public String chat(String systemPrompt, List<LlmMessage> messages) {
        ensureConfigured();
        String endpoint = normalizeChatEndpoint(baseUrl);
        String requestBody = buildRequestBody(systemPrompt, messages, List.of(), 0.1, false);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey.trim())
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new BizException(502, "大模型同步调用失败（HTTP " + response.statusCode() + "）");
            }
            JsonNode root = objectMapper.readTree(response.body());
            return root.at("/choices/0/message/content").asText("");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(499, "大模型调用被中断");
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(502, "大模型调用失败: " + e.getMessage());
        }
    }

    String buildRequestBody(String systemPrompt, List<LlmMessage> messages,
                            List<AgentTool> tools, double temperature, boolean stream) {
        try {
            ObjectNode root = objectMapper.createObjectNode();
            root.put("model", model.trim());
            root.put("temperature", temperature);
            root.put("max_tokens", maxTokens);
            root.put("stream", stream);

            // 挂载工具 JSON Schema：没有这段定义，模型只会用嘴说“我帮你搜一下”，而不会产出结构化 tool_calls
            if (tools != null && !tools.isEmpty()) {
                ArrayNode toolsArray = root.putArray("tools");
                for (AgentTool tool : tools) {
                    ObjectNode toolNode = toolsArray.addObject();
                    toolNode.put("type", "function");
                    ObjectNode fn = toolNode.putObject("function");
                    fn.put("name", tool.name());
                    fn.put("description", tool.description());
                    fn.putPOJO("parameters", tool.parameterSchema());
                }
            }

            ArrayNode msgArray = root.putArray("messages");
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                ObjectNode sys = msgArray.addObject();
                sys.put("role", "system");
                sys.put("content", systemPrompt);
            }
            for (LlmMessage msg : messages) {
                ObjectNode node = msgArray.addObject();
                node.put("role", msg.getRole());
                if ("assistant".equals(msg.getRole()) && msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                    if (msg.getContent() != null && !msg.getContent().isEmpty()) {
                        node.put("content", msg.getContent());
                    } else {
                        node.putNull("content");
                    }
                    ArrayNode callsNode = node.putArray("tool_calls");
                    for (LlmMessage.ToolCall call : msg.getToolCalls()) {
                        ObjectNode c = callsNode.addObject();
                        c.put("id", call.getId());
                        c.put("type", "function");
                        ObjectNode fn = c.putObject("function");
                        fn.put("name", call.getName());
                        fn.put("arguments", call.getArguments() == null ? "{}" : call.getArguments());
                    }
                } else if ("tool".equals(msg.getRole())) {
                    node.put("tool_call_id", msg.getToolCallId());
                    node.put("content", msg.getContent() == null ? "" : msg.getContent());
                } else {
                    node.put("content", msg.getContent() == null ? "" : msg.getContent());
                }
            }
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("构造大模型请求体失败", e);
        }
    }

    /**
     * 兼容各家厂商不同的 baseUrl 填法（如 https://api.deepseek.com 或 https://api.siliconflow.cn/v1）。
     */
    static String normalizeChatEndpoint(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new BizException(500, "未配置大模型地址 llm.base-url");
        }
        String url = rawBaseUrl.trim().replaceAll("/+$", "");
        if (url.endsWith("/chat/completions")) {
            return url;
        }
        if (url.matches("^https?://[^/]+$")) {
            return url + "/v1/chat/completions";
        }
        return url + "/chat/completions";
    }

    private void ensureConfigured() {
        if (apiKey == null || apiKey.isBlank() || model == null || model.isBlank()) {
            throw new BizException(400, "请先在 application-local.yml 或环境变量中配置 LLM_API_KEY 与 LLM_MODEL");
        }
    }

    private static final class ToolCallAccumulator {
        String id;
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }
}
