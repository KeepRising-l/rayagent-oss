package cn.ray.agent.service.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * ReAct 智能体工具调用循环守卫（LoopGuard）。
 *
 * 为什么仅靠 maxSteps=6 还不够？
 * 若模型卡死在重复调用同一条工具参数（如连查 5 次完全相同的 web_search({"query":"Spring Boot"})），
 * 或者在 A 与 B 之间来回震荡，只靠步数上限会让外部搜索接口白白空转完后半程全部额度。
 * 通过规范化参数签名（JSON 键字典序归一化），可在第 2 次重复或 A↔B 震荡出现时立即拦截，
 * 累计到达熔断阈值后直接触发无工具最终总结收尾。
 */
@Component
public class LoopGuard {

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper();

    @Value("${ray.agent.max-same-call:2}")
    private int maxSameCall = 2;

    @Value("${ray.agent.circuit-break-threshold:2}")
    private int circuitBreakThreshold = 2;

    public LoopGuard() {
    }

    public LoopGuard(int maxSameCall, int circuitBreakThreshold) {
        this.maxSameCall = maxSameCall;
        this.circuitBreakThreshold = circuitBreakThreshold;
    }

    public Tracker newTracker() {
        return new Tracker(Math.max(2, maxSameCall), Math.max(1, circuitBreakThreshold));
    }

    public record CheckOutcome(boolean allowed, boolean circuitBreak, String reason) {
        public static CheckOutcome pass() {
            return new CheckOutcome(true, false, null);
        }
    }

    public static final class Tracker {
        private final int maxSameCall;
        private final int circuitBreakThreshold;
        private final Map<String, Integer> callCounts = new HashMap<>();
        private final List<String> recentSignatures = new ArrayList<>();
        private int blockedCount = 0;

        Tracker(int maxSameCall, int circuitBreakThreshold) {
            this.maxSameCall = maxSameCall;
            this.circuitBreakThreshold = circuitBreakThreshold;
        }

        public CheckOutcome evaluate(String toolName, String rawArgumentsJson) {
            String signature = buildSignature(toolName, rawArgumentsJson);
            int count = callCounts.merge(signature, 1, Integer::sum);

            recentSignatures.add(signature);
            if (recentSignatures.size() > 8) {
                recentSignatures.remove(0);
            }
            boolean pingPong = isPingPong(recentSignatures);

            if (count >= maxSameCall || pingPong) {
                blockedCount++;
                String reason = pingPong
                        ? "检测到工具调用在两个参数间来回震荡，请换用全新检索角度或直接基于已有结果作答"
                        : "检测到连续重复调用同一工具与相同参数（" + toolName + "），请更换查询词或直接基于已有结果总结";
                return new CheckOutcome(false, blockedCount >= circuitBreakThreshold, reason);
            }
            return CheckOutcome.pass();
        }

        private static boolean isPingPong(List<String> seq) {
            int n = seq.size();
            return n >= 4
                    && seq.get(n - 1).equals(seq.get(n - 3))
                    && seq.get(n - 2).equals(seq.get(n - 4))
                    && !seq.get(n - 1).equals(seq.get(n - 2));
        }

        static String buildSignature(String toolName, String rawArgumentsJson) {
            String safeTool = toolName == null ? "" : toolName.trim();
            return safeTool + "::" + canonicalizeJson(rawArgumentsJson);
        }

        private static String canonicalizeJson(String raw) {
            if (raw == null || raw.isBlank()) {
                return "{}";
            }
            try {
                JsonNode node = CANONICAL_MAPPER.readTree(raw);
                return CANONICAL_MAPPER.writeValueAsString(sortNode(node));
            } catch (Exception ignored) {
                return raw.trim();
            }
        }

        private static JsonNode sortNode(JsonNode node) {
            if (node == null || node.isValueNode() || node.isNull()) {
                return node;
            }
            if (node.isArray()) {
                ArrayNode arr = CANONICAL_MAPPER.createArrayNode();
                for (JsonNode child : node) {
                    arr.add(sortNode(child));
                }
                return arr;
            }
            if (node.isObject()) {
                TreeMap<String, JsonNode> sorted = new TreeMap<>();
                node.fields().forEachRemaining(e -> sorted.put(e.getKey(), sortNode(e.getValue())));
                ObjectNode obj = CANONICAL_MAPPER.createObjectNode();
                sorted.forEach(obj::set);
                return obj;
            }
            return node;
        }
    }
}
