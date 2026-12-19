package com.cretas.aims.service;

import com.cretas.aims.entity.conversation.ConversationSession;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Optional;

/**
 * 多轮对话服务接口
 *
 * 管理 Layer 5 的多轮对话流程，支持:
 * - 开始对话 (当 Layer 1-4 置信度 < 30%)
 * - 继续对话 (用户回复澄清问题)
 * - 结束对话 (成功识别意图并学习)
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-06
 */
public interface ConversationService {

    /**
     * 开始多轮对话 (意图识别模式)
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param userInput 用户输入
     * @return 对话响应 (包含澄清问题)
     */
    ConversationResponse startConversation(String factoryId, Long userId, String userInput);

    /**
     * 开始参数收集对话 (参数收集模式)
     *
     * 当意图已确定但缺少必需参数时调用，创建专门用于收集参数的会话。
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param intentCode 已确定的意图代码
     * @param intentName 意图名称 (用于生成友好提示)
     * @param requiredParameters 需要收集的参数列表
     * @param clarificationQuestions 初始澄清问题 (来自 Handler)
     * @return 对话响应 (包含参数收集问题)
     */
    ConversationResponse startParameterCollection(
            String factoryId,
            Long userId,
            String intentCode,
            String intentName,
            List<RequiredParameter> requiredParameters,
            List<String> clarificationQuestions);

    /**
     * 开始参数收集对话, 并把<b>这一句里已经抽到的参数</b>先记进会话 (2026-10-06)。
     *
     * <p>「做完了，产量0」抽到了 actualQuantity=0、缺 taskId: 下一句「1827」补齐时,
     * 执行要拿到的是 {taskId=1827, actualQuantity=0} —— 以前会话只记缺的那一个, 产量要靠
     * 从「1827」里重新抽, 实测被模型编成了 0 和一句备注。
     *
     * @param alreadyCollected 已抽到的参数 (只记非空值; 不会被当成待问槽位)
     */
    default ConversationResponse startParameterCollection(
            String factoryId,
            Long userId,
            String intentCode,
            String intentName,
            List<RequiredParameter> requiredParameters,
            List<String> clarificationQuestions,
            java.util.Map<String, Object> alreadyCollected) {
        return startParameterCollection(factoryId, userId, intentCode, intentName,
                requiredParameters, clarificationQuestions);
    }

    /**
     * 记下一次 NEED_CLARIFICATION 给用户列的选项 (按用户看到的序号顺序) 和原话, 返回会话 id。
     * 之后用户回「1」「完成工序」时由 {@link #resolveClarificationChoice} 对上号。
     * 不取消用户已有的会话 (进行中的缺参任务不能被一次澄清冲掉)。建不出来返回 null (调用方照旧不带会话)。
     */
    default String startClarificationChoice(String factoryId, Long userId, String originalInput,
                                            List<CandidateInfo> options, String shownMessage) {
        return null;
    }

    default String startClarificationChoice(String factoryId, Long userId, String originalInput,
                                            List<CandidateInfo> options, String shownMessage, String priorSlotSessionId) {
        return startClarificationChoice(factoryId, userId, originalInput, options, shownMessage);
    }

    /**
     * 这句回复是不是在回答某个澄清选项会话。对上: 会话记为完成并返回「选中的意图 + 原话」, 调用方按
     * 「点了按钮」处理; 没对上 (用户换话了): 会话作废, 返回空。不是澄清选项会话 / 找不到 / 过期 → 空。
     */
    default Optional<ClarificationPick> resolveClarificationChoice(
            String factoryId, Long userId, String sessionId, String userReply) {
        return Optional.empty();
    }

    /**
     * 只看不改: 这句回复会选中澄清选项会话里的哪个意图码 (B355-S1A: 上传表选项先验归属再落选)。
     * 不对上 / 找不到 / 过期 / 不是澄清选项会话 → 空; 任何情况都不改会话状态。
     */
    default Optional<String> peekClarificationChoice(
            String factoryId, Long userId, String sessionId, String userReply) {
        return Optional.empty();
    }

    /**
     * 给一个正在等回答的参数收集会话挂上「要从这几项里选」的选项 (按用户看到的序号顺序)。
     * 之后用户回「1」/ 说产品名, {@link #continueConversation} 把选中那项的值填进 {@code paramName},
     * 不再让模型去「理解」一个数字 (prod 2026-11-14: 「请提供工序任务编号」让一线报内部编号)。
     * {@code CandidateInfo.intentCode} = 回填的值, {@code intentName} = 给用户看的话, {@code description} = 关键词 (用 | 隔开)。
     *
     * {@code paramLabel} = 一线说法的参数名 (「哪一道工序」), 重问 / 恢复任务时用它, 不说「编号」。
     *
     * @return 挂上了 true; 会话不存在 / 不是本人本厂的 / 不在收集参数 / 没有这个待填参数 → false (调用方照旧只发追问)
     */
    default boolean attachParameterChoices(String factoryId, Long userId, String sessionId,
                                           String paramName, String paramLabel, List<CandidateInfo> choices) {
        return false;
    }

    /**
     * 继续多轮对话
     *
     * 自动根据会话模式 (INTENT_RECOGNITION 或 PARAMETER_COLLECTION) 处理用户回复。
     *
     * @param sessionId 会话ID
     * @param userReply 用户回复
     * @return 对话响应 (包含下一个问题或最终结果)
     */
    ConversationResponse continueConversation(
            String factoryId, Long userId, String sessionId, String userReply);

    /**
     * 结束对话并学习
     *
     * 当用户确认意图后调用，将:
     * 1. 学习原始表达 (存入 LearnedExpression)
     * 2. 学习新关键词 (更新 AIIntentConfig)
     *
     * @param sessionId 会话ID
     * @param intentCode 确认的意图代码
     * @return 是否成功
     */
    boolean endConversation(String factoryId, Long userId, String sessionId, String intentCode);

    /**
     * 取消对话
     *
     * @param sessionId 会话ID
     * @return 是否成功
     */
    boolean cancelConversation(String factoryId, Long userId, String sessionId);

    /** Close only the unfinished slot explicitly linked to a settled clarification. */
    default void closeClarificationSlot(String factoryId, Long userId, String sessionId) { }

    /**
     * 获取活跃会话
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @return 活跃会话 (如果存在)
     */
    Optional<ConversationSession> getActiveSession(String factoryId, Long userId);

    /**
     * 获取会话详情
     *
     * @param sessionId 会话ID
     * @return 会话 (如果存在)
     */
    Optional<ConversationSession> getSession(String factoryId, Long userId, String sessionId);

    /**
     * 处理超时会话 (定时任务调用)
     *
     * @return 处理的会话数
     */
    int processExpiredSessions();

    /**
     * 获取对话统计
     *
     * @param days 最近天数
     * @return 统计信息
     */
    ConversationStatistics getStatistics(String factoryId, int days);

    // ========== 响应类 ==========

    /**
     * 对话响应
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ConversationResponse {
        /** 会话ID */
        private String sessionId;
        /** 当前轮次 */
        private int currentRound;
        /** 最大轮次 */
        private int maxRounds;
        /** 会话状态 */
        private ConversationSession.SessionStatus status;
        /** 是否完成 (成功识别意图) */
        private boolean completed;
        /** 助手消息 (澄清问题或最终回复) */
        private String message;
        /** 识别的意图代码 (完成时) */
        private String intentCode;
        /** 识别的意图名称 (完成时) */
        private String intentName;
        /** 置信度 */
        private Double confidence;
        /** 候选意图列表 */
        private List<CandidateInfo> candidates;
        /** 是否需要确认 */
        private boolean requiresConfirmation;
    }

    /**
     * 候选意图信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class CandidateInfo {
        private String intentCode;
        private String intentName;
        private Double confidence;
        private String description;
    }

    /** 澄清选择的结果: 选中的意图、当时的原话、当时列出的全部候选码 (给学习样本用)。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ClarificationPick {
        private String intentCode;
        private String originalInput;
        private List<String> candidateCodes;
        private String priorSlotSessionId;
    }

    /**
     * 对话统计
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ConversationStatistics {
        /** 总会话数 */
        private long totalSessions;
        /** 成功完成数 */
        private long completedCount;
        /** 超时数 */
        private long timeoutCount;
        /** 取消数 */
        private long cancelledCount;
        /** 达到最大轮次数 */
        private long maxRoundsCount;
        /** 成功率 */
        private double successRate;
        /** 平均轮次 */
        private double averageRounds;
        /** 活跃会话数 */
        private long activeSessions;
    }

    /**
     * 必需参数信息 (用于参数收集模式)
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class RequiredParameter {
        /** 参数名称 (API字段名) */
        private String name;
        /** 显示标签 (用于生成提示语) */
        private String label;
        /** 参数类型 (string, number, date, etc.) */
        private String type;
        /** 验证提示 (例如: "请输入有效的批次号") */
        private String validationHint;
        /** 是否已收集 */
        private boolean collected;
        /** 收集到的值 */
        private String value;
    }

    /**
     * 参数收集响应 (扩展 ConversationResponse)
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    class ParameterCollectionResponse {
        /** 会话ID */
        private String sessionId;
        /** 当前轮次 */
        private int currentRound;
        /** 最大轮次 */
        private int maxRounds;
        /** 会话状态 */
        private ConversationSession.SessionStatus status;
        /** 是否完成 (所有参数已收集) */
        private boolean completed;
        /** 助手消息 (参数收集问题) */
        private String message;
        /** 已知的意图代码 */
        private String intentCode;
        /** 已知的意图名称 */
        private String intentName;
        /** 已收集的参数 (可用于执行) */
        private java.util.Map<String, String> collectedParameters;
        /** 仍需收集的参数列表 */
        private List<RequiredParameter> pendingParameters;
        /** 澄清问题列表 */
        private List<String> clarificationQuestions;
    }
}
