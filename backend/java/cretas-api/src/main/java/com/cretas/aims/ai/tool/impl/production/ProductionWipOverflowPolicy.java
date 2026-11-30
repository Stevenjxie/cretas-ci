package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.service.config.aiconfig.WipOverflowConfig;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * B285-N1: which in-progress policy a demand/shortage query or batch-create preview uses, and whether the
 * two follow-up questions are shown. Both are decided here by rules only (data scope, factory switch,
 * overflow present, config permission); the model never decides them from the sentence, and the
 * "this time" answer is only ever the user's explicit reply (the tool schema forbids filling it otherwise).
 */
final class ProductionWipOverflowPolicy {
    static final String PARAM = "wipOverflowThisTime";
    static final String QUESTION_THIS_TIME = "WIP_OVERFLOW_THIS_TIME";
    static final String QUESTION_ENABLE_DEFAULT = "WIP_OVERFLOW_ENABLE_DEFAULT";
    static final String NOTICE_NEEDS_ADMIN = "WIP_OVERFLOW_NEEDS_ADMIN";
    static final String PARAM_DESCRIPTION = "仅当用户对「本次是否把超出来源订单的在产挪去抵其他订单」明确回答后填写: "
            + "回答挪用填 true, 回答不挪填 false; 用户没回答就不填, 不得替用户选择。只对全厂数据范围生效。";

    enum Source { DEFAULT, FACTORY_SWITCH, THIS_TIME }

    /**
     * @param allScope full data scope (creators == null)
     * @param switchOn factory setting {@code wipOverflowOffsetsOtherOrders}
     * @param thisTime the user's explicit answer to question A, null when not answered
     */
    record Decision(boolean allScope, boolean switchOn, Boolean thisTime, Source source) {
        boolean overflow() {
            return source != Source.DEFAULT;
        }

        Map<String, Object> describe() {
            Map<String, Object> policy = new LinkedHashMap<>();
            policy.put("code", overflow() ? "OVERFLOW_OFFSETS_OTHER_ORDERS" : "OWN_ORDER_ONLY");
            policy.put("source", source.name());
            policy.put("label", label());
            return policy;
        }

        String label() {
            return switch (source) {
                case FACTORY_SWITCH -> "在产抵扣口径：超出来源订单的在产抵其他订单（工厂设置已开启）";
                case THIS_TIME -> "在产抵扣口径：超出来源订单的在产抵其他订单（仅本次，未改工厂设置）";
                case DEFAULT -> "在产抵扣口径：超出来源订单的在产只抵本单（默认）";
            };
        }
    }

    private ProductionWipOverflowPolicy() {}

    static Decision resolve(boolean allScope, boolean switchOn, Boolean thisTime) {
        Source source = Source.DEFAULT;
        if (allScope) {
            if (switchOn) {
                source = Source.FACTORY_SWITCH;
            } else if (Boolean.TRUE.equals(thisTime)) {
                source = Source.THIS_TIME;
            }
        }
        return new Decision(allScope, switchOn, thisTime, source);
    }

    /** Rule-only visibility of question A / B (or the plain needs-admin notice). */
    static List<Map<String, Object>> questions(Decision decision, boolean excessPresent, boolean canEditConfig) {
        if (!decision.allScope() || decision.switchOn() || !excessPresent) {
            return List.of();
        }
        List<Map<String, Object>> questions = new ArrayList<>();
        if (decision.thisTime() == null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("id", QUESTION_THIS_TIME);
            a.put("question", "有在产超出了来源订单的剩余需求。本次是否把超出部分挪去抵其他订单？");
            a.put("options", List.of(Map.of("value", true, "label", "本次挪用（不改工厂设置）"),
                    Map.of("value", false, "label", "不挪，只抵本单")));
            a.put("answerParam", PARAM);
            a.put("userMustAnswer", true);
            questions.add(a);
        }
        Map<String, Object> b = new LinkedHashMap<>();
        if (canEditConfig) {
            b.put("id", QUESTION_ENABLE_DEFAULT);
            b.put("question", "以后是否自动开启「超出来源订单的在产抵其他订单」？开启前会先预览，确认后才保存，可在工厂配置页关闭。");
            b.put("tool", "factory_config_agent");
            b.put("action", "update_wip_overflow");
            b.put("requiresConfirmation", true);
            b.put("userMustAnswer", true);
        } else {
            b.put("id", NOTICE_NEEDS_ADMIN);
            b.put("message", "需管理员开启");
        }
        questions.add(b);
        return questions;
    }

    /** The reply names the policy for every full-scope result (the only scope where it can differ). */
    static void appendText(StringBuilder text, Decision decision, List<Map<String, Object>> questions) {
        if (!decision.allScope()) {
            return;
        }
        text.append('\n').append(decision.label());
        for (Map<String, Object> q : questions) {
            Object line = q.containsKey("question") ? q.get("question") : q.get("message");
            text.append('\n').append(line);
        }
    }

    /** Fields every result carries; excess is only reported to a full-scope subject. */
    static void annotate(Map<String, Object> data, Decision decision, BigDecimal excess,
                         List<Map<String, Object>> questions) {
        data.put("wipPolicy", decision.describe());
        if (decision.allScope()) {
            data.put("wipExcessQuantity", excess);
        }
        data.put("pendingQuestions", questions);
    }

    static boolean canEditConfig(com.cretas.aims.security.AuthenticatedActor actor, String factoryId) {
        return WipOverflowConfig.canEdit(actor, factoryId);
    }
}
