package cn.ray.domain.agent.service.armory;

import cn.ray.domain.agent.model.entity.ArmoryContext;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.node.PromptNode;
import org.junit.jupiter.api.Test;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;

class PromptNodeTest {
    @Test void runtimeDateUsesShanghaiAndAdvancesAcrossMidnightEvenOnAUtcHost() {
        String before = prompt(Clock.fixed(Instant.parse("2026-10-20T15:59:59Z"), ZoneOffset.UTC));
        String after = prompt(Clock.fixed(Instant.parse("2026-10-20T16:00:00Z"), ZoneOffset.UTC));
        assertTrue(before.contains("当前日期：2026-10-20（Asia/Shanghai，北京时间）"));
        assertTrue(after.contains("当前日期：2026-10-21（Asia/Shanghai，北京时间）"));
        assertTrue(after.contains("用户指定的绝对年份或日期优先"));
        assertTrue(after.contains("训练知识截止时间不是当前日期"));
    }

    private String prompt(Clock clock) {
        var context = new ArmoryContext();
        context.setModelSettings(ModelConfig.builder().model("test").build());
        context.setOptions(AgentOptions.builder().model("test").build());
        var request = ArmoryRequest.builder().type(AgentExecutionType.REACT).searchEnabled(true).build();
        new PromptNode(clock).apply(request, context);
        return context.getOptions().getSystemPrompt();
    }
}
