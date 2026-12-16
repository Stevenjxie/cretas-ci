package com.cretas.aims.dto.intent;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Request body to Python <code>POST /api/ai/intent/match</code> (Phase 2B-α).
 *
 * <p>Mirrors the Python Pydantic <code>IntentMatchRequest</code> declared in
 * <code>backend/python/ai/dto.py</code>. JSON serialization uses Jackson
 * defaults — {@link JsonInclude.Include#NON_NULL} drops absent optional
 * fields so Python's <code>extra='ignore'</code> Pydantic config receives a
 * minimal payload.
 *
 * @see PythonIntentMatchResponse
 * @see <code>backend/python/ai/dto.py</code> for the Pydantic source of truth
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PythonIntentMatchRequest {

    private String query;
    private String factoryId;
    private String userId;
    private String username;
    private String role;
    private String businessType;
    private List<Map<String, String>> history;
    private Options options;
    private List<String> phraseCandidateCodes;
    private Boolean requireDecision;

    /** Options already checked by Java's intent and tool permission gates for a read decision retry. */
    private List<String> allowedReadIntentCodes;

    /**
     * P1 读写分块: Python matcher 目录过滤参数 (P1-P 消费); null=不过滤。
     * READ=剔除写意图候选 | OPERATE=按 userPermissions 剔除无权限写意图。
     */
    private String mode;

    /**
     * P1 读写分块: Python matcher 目录过滤参数 (P1-P 消费); null=不过滤。
     * 调用者权限码集合 (module:action)。
     */
    private java.util.List<String> userPermissions;

    /**
     * INTENT-DISTILL-20261111 第二批: 任务状态摘要 (只含 tasks[].level / intentCode / params, 值已脱敏)。
     * null = 不带 (开关关 / 没有任务), 请求体与改动前相同。白名单见 TaskStateSummary / TaskStateEgress。
     */
    private Map<String, Object> taskState;

    /**
     * 本厂先问档位 (CONSERVATIVE / AGGRESSIVE), 来自 factory_thresholds {@code ai.intent.ask_policy}
     * (IntentAskPolicyResolver)。null = 老调用方 / 没装配解析器: Python 按默认档并计数。
     */
    private String askPolicy;
    private Double fallbackAcceptThreshold;

    /**
     * 意图蒸馏第③步 PR-4: 业务域表 {@code ai/intent-domain-table.json} 的 catalog_version
     * ({@link com.cretas.aims.ai.catalog.IntentDomainTable})。Python 同步副本版本相同才按业务域缩小决策层候选;
     * null / 不同 ⇒ 不收窄。业务域不授权任何东西。
     */
    private String catalogVersion;

    /**
     * B355-S1A 单一入口: Java 验过归属 / 未逾期的上传源。带了 Python 决策层才多一个 UPLOAD_ANALYSIS 候选;
     * null = 不带, 请求体与改动前相同。只有 id: 表头 / 取值 / 文件名不进决策层。
     */
    private UploadSource uploadSource;

    /**
     * WEIMEI-ASK-1212: 本 Java 能把「一句话几项只读数据」逐项执行并合成回答 ({@code MultiReadAnswerService})。
     * 不带 (老 Java) ⇒ Python 决策层不出多项结果, 免得只执行 bestMatch、悄悄少答一项。
     */
    private Boolean multiReadCapable;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class UploadSource {
        private Long uploadId;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Options {
        private Boolean enableLlmFallback;
        private Integer timeoutMs;
        private Double minConfidence;
        private Integer intentConfigVersion;
    }
}
