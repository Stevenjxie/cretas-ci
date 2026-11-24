package com.cretas.aims.service.consent;

import com.cretas.aims.entity.intent.IntentMatchRecord;
import com.cretas.aims.entity.learning.LearnedExpression;
import lombok.extern.slf4j.Slf4j;

/**
 * 系统「学」用户原话 (说法、关键词、短语映射、建议) 之前的统一判断 —— Steve 2026-10-29:
 * 工艺保密产品可以出现在授权用户的对话里, 但不许被学走、在别的工厂复现。
 *
 * <ul>
 *   <li>{@link #factoryLearnable}: 只写进<b>本厂</b>的东西。与训练样本 ({@code recordSample}) 同一套规则:
 *       撤回 / 查不到授权状态不学; 提到本厂工艺保密产品不学; 配方 / 工艺参数、具体客户名、人名、
 *       工资 / 考勤数值不学。</li>
 *   <li>{@link #isGlobalFactory}: 工厂字段为空、空白或 "*" 的行对所有工厂可见。</li>
 *   <li>{@link #servable}: 读出口 —— 系统学来的全局行 (不是人工预置 MANUAL) 来自某一家工厂, 不给任何工厂用。</li>
 * </ul>
 * 判断所需的服务缺失或查询出错, 一律按「不能学」处理 (fail-closed)。
 */
@Slf4j
public final class LearningContentRules {

    private LearningContentRules() {
    }

    /** 全局行: 工厂字段为空、空白或 "*" (种子用 "*", 历史写入有空)。 */
    public static boolean isGlobalFactory(String factoryId) {
        return factoryId == null || factoryId.isBlank() || "*".equals(factoryId.trim());
    }

    /**
     * 这段原话能不能学进本厂 (全局一律不行, 全局写入走人工预置 + 全厂保密名单检查)。
     *
     * <p>本厂名单 (保密词 + 人员 + 客户) 走 {@link ProcessSecretSampleFilter#checkTrainingSample}: 它挂起调用方事务查库,
     * 查库失败不会把调用方 (learnKeywords / learnExpression 等 {@code @Transactional} 方法) 的事务标成只能回滚
     * (2026-10-29 待办第 8 条: 以前在事务里 catch 名单查询的异常, 提交时抛 {@code UnexpectedRollbackException})。
     * 只有 {@link ProcessSecretSampleFilter.SampleVerdict#CLEAR} 才学 —— 学到的东西立即生效, 没有「挂起」可放,
     * 所以按上次成功名单判过的 (HELD) 也不学。
     */
    public static boolean factoryLearnable(TrainingConsentService consent, ProcessSecretSampleFilter filter,
                                           String factoryId, String text) {
        if (isGlobalFactory(factoryId) || text == null || text.isBlank()) {
            return false;
        }
        if (consent == null || filter == null) {
            log.warn("训练授权 / 保密产品判断未注入, 不学: factory={}", factoryId);
            return false;
        }
        // 该厂「训练数据过滤」(d) 关着: 不按「工艺词 + 数值」拦。工资 / 考勤词 + 数值这里照样拦, 人名 / 客户名下面
        // checkTrainingSample 照样拦 (隐私, 不归 d 管)
        if (TrainingSampleRules.utteranceBlocked(text, filter.trainingFilterOff(factoryId))) {
            return false;
        }
        try {
            if (!consent.status(factoryId).storable()) {      // status() 自己吞掉查询错误, 判为不可存
                return false;
            }
        } catch (RuntimeException e) {
            log.warn("学习前的授权判断失败, 不学: factory={}, error={}", factoryId, e.getClass().getSimpleName());
            return false;
        }
        ProcessSecretSampleFilter.SampleVerdict verdict = filter.checkTrainingSample("learning", factoryId, text);
        if (verdict != ProcessSecretSampleFilter.SampleVerdict.CLEAR) {
            log.info("原话提到本厂保密词 / 人员 / 客户, 或本厂名单判断不了, 不学: factory={}, verdict={}",
                    factoryId, verdict);
            return false;
        }
        return true;
    }

    /** 系统学来的全局行 (全局且不是 MANUAL): 不给任何工厂用。 */
    public static boolean systemLearnedGlobal(LearnedExpression e) {
        return e != null && isGlobalFactory(e.getFactoryId())
                && e.getSourceType() != LearnedExpression.SourceType.MANUAL;
    }

    /** 已核实的本厂表达，或人工维护的表达，可以进入匹配和召回。 */
    public static boolean servable(LearnedExpression e) {
        return e != null && !systemLearnedGlobal(e)
                && (Boolean.TRUE.equals(e.getIsVerified()) || e.getSourceType() == LearnedExpression.SourceType.MANUAL);
    }

    public static boolean confirmedMatchForFactory(IntentMatchRecord record, String factoryId) {
        return !isGlobalFactory(factoryId) && factoryId.equals(record.getFactoryId())
                && Boolean.TRUE.equals(record.getUserConfirmed()) && record.getMatchedIntentCode() != null;
    }
}
