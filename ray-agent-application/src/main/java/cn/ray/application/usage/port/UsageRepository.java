package cn.ray.application.usage.port;

import cn.ray.application.usage.model.UsageRecordEntity;

import java.util.List;
import java.util.Map;

/**
 * 用量记录仓储
 */
public interface UsageRepository {

    void insert(UsageRecordEntity record);

    /**
     * 按日聚合（近 N 天）：日期 → prompt/completion/total/次数
     */
    List<Map<String, Object>> dailyAggregate(int days);

    /**
     * 按用户聚合排行（近 N 天）
     */
    List<Map<String, Object>> byUser(int days);

    /**
     * 平台汇总：总 token、问答次数、活跃用户数（近 N 天去重）
     */
    Map<String, Object> summary(int days);
}
