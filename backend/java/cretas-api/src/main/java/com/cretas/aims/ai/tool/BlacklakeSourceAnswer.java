package com.cretas.aims.ai.tool;

import com.cretas.aims.client.BlacklakeMetricClient;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.integration.ExternalSystem;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * B476/B478: 统一 AI 入口按「工厂数据在哪」分工。
 *
 * <p>工厂有 ACTIVE 黑湖授权 = 它的生产/不良/出成率在黑湖快照 (SmartBI 事实表), 不在本系统表里。
 * 生产类 Tool 用决策模型给的结构化参数 (指标/起止日期) 调 Python 结构化接口作答; 不读句子、不新建 IntentHandler。
 * Python 不可用 ⇒ 如实报错, ⛔ 不回 0、不回本系统空表 (0 当没数据是错数)。
 *
 * <p>结果用 {@link #KEY} 标记, {@code ResultFormatterServiceImpl.format} 最先识别并原样作为回答。
 */
@Slf4j
public final class BlacklakeSourceAnswer {

    /** 结果标记: 黑湖来源的完整回答 (成功或明确失败)。 */
    public static final String KEY = "externalSourceAnswer";
    /** 结果标记: true = Python 黑湖读数失败 (回答是错误说明, 不含数字)。 */
    public static final String FAILED = "externalSourceFailed";

    private BlacklakeSourceAnswer() {
    }

    /**
     * 工厂没有 ACTIVE 黑湖授权 ⇒ null (调用方照旧走本系统表, 与 main 一致)。
     * 有授权 ⇒ 返回带 {@link #KEY} 的结果 (成功时是 Python 的回答, 失败时是明确错误文案)。
     *
     * @param what 失败文案里的指标名, 如「产量」「不良」「出成率」
     */
    public static Map<String, Object> answerIfBlacklake(ExternalIntegrationService integrations, BlacklakeMetricClient client,
                                                        String factoryId, String metric, String scope,
                                                        LocalDate from, LocalDate to, String what) {
        if (integrations == null || !integrations.hasActiveIntegration(factoryId, ExternalSystem.BLACKLAKE)) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("externalSource", ExternalSystem.BLACKLAKE.code());
        result.put("metric", metric);
        result.put("startDate", from.toString());
        result.put("endDate", to.toString());
        // Tool 已按这对日期查过 (TimeRangeFilter: 以工具回报的实际起止为准)
        result.put(TimeRangeFilter.APPLIED, Map.of("from", from.toString(), "to", to.toString()));
        try {
            if (client == null) throw new java.io.IOException("blacklake metric client unavailable");
            String text = client.answer(factoryId, metric, from, to, scope);
            result.put(KEY, text);
            result.put("message", text);
        } catch (Exception e) {
            log.warn("黑湖结构化指标读取失败 factory={} metric={} {}~{}: {}", factoryId, metric, from, to, e.getMessage());
            String text = failureText(what);
            result.put(KEY, text);
            result.put(FAILED, true);
            result.put("message", text);
        }
        return result;
    }

    public static String failureText(String what) {
        return "本厂生产数据来自外部系统（黑湖），这次没能读到黑湖数据，所以不报" + what
                + "（不是 0）。请稍后重试，或在 SmartBI 问数里查。";
    }

    /** 格式化器入口: 带 {@link #KEY} 的工具结果原样作为回答; 其余为 null。 */
    public static String reply(Object resultData) {
        Object data = TimeRangeFilter.toolResultOf(resultData);
        if (data instanceof Map<?, ?> map && map.get(KEY) instanceof String text && !text.isBlank()) {
            return text;
        }
        return null;
    }
}
