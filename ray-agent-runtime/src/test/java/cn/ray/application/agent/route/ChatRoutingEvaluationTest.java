package cn.ray.application.agent.route;

import cn.ray.application.agent.model.LlmOverride;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 固定的合成路由用例，只评估服务端范围决策，不将结果当作模型回答质量。 */
class ChatRoutingEvaluationTest {
    record RoutingCase(String id, String category, String mode, String message,
                       List<String> previous, ChatIntentRouter.Route expected) {
        @Override public String toString() { return category + "/" + id; }
    }

    static Stream<RoutingCase> cases() throws IOException {
        try (var input = ChatRoutingEvaluationTest.class.getResourceAsStream("/routing/source-routing-cases.json")) {
            assertNotNull(input, "缺少路由评测数据集");
            return Arrays.stream(new ObjectMapper().readValue(input, RoutingCase[].class));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void sourceDecisionMatchesDeclaredPolicy(RoutingCase sample) {
        var decision = new ChatIntentRouter().route(sample.mode(), sample.message(),
                new LlmOverride("https://model.invalid", "unused", "unused"),
                CancellationSignal.none(), sample.previous());
        assertEquals(sample.expected(), decision.route(), sample.id() + " / " + decision.reason());
    }
}
