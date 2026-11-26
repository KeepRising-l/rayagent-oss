package cn.ray.application.usage.service;

import cn.ray.application.usage.model.UsageRecordEntity;
import cn.ray.application.usage.port.UsageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Token 用量旁路采集（REQ-V2 §5.6 / F-13）
 *
 * <p><b>旁路原则</b>：采集失败绝不影响问答主链路——所有异常吞掉只打日志。
 * <p>与会话删除解耦：用量表独立，不跟 session 外键级联。
 */
@Slf4j
@RequiredArgsConstructor
public class UsageCollector {

    private final UsageRepository usageRepository;

    /**
     * 记录一次问答消耗。任何异常都不抛出。
     */
    public void record(Long userId, Long sessionId, String mode,
                       int promptTokens, int completionTokens, int totalTokens) {
        try {
            UsageRecordEntity row = UsageRecordEntity.builder()
                    .userId(userId)
                    .sessionId(sessionId)
                    .mode(mode)
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .build();
            usageRepository.insert(row);
        } catch (Exception e) {
            // 旁路：吞掉，禁止中断回答
            log.warn("[Usage] 采集失败（不影响问答）: {}", e.getMessage());
        }
    }
}
