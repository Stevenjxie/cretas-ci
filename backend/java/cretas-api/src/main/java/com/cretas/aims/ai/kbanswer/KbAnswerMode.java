package com.cretas.aims.ai.kbanswer;

/** ai.llm-path.kb 的三态。 */
public enum KbAnswerMode {
    /** 只走旧路径。 */
    OFF,
    /** 新旧都跑, 用户只看旧答案, 差异落日志。 */
    SHADOW,
    /** 检索公共法规，命中时用新答案；失败时不凭记忆作答。 */
    ON;

    /** 认不出的值按 OFF (保守回旧路径), 不静默当成 ON。 */
    public static KbAnswerMode parse(String raw, KbAnswerMode fallbackWhenBlank) {
        if (raw == null || raw.isBlank()) return fallbackWhenBlank;
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "on" -> ON;
            case "shadow" -> SHADOW;
            default -> OFF;
        };
    }
}
