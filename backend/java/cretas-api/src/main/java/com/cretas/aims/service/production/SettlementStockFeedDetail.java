package com.cretas.aims.service.production;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;

/**
 * 结单时按逐道录入行扣掉的常驻半成品 / 成品投料明细 (N1, 2026-11-09)。
 *
 * <p>结单扣这些料时 ({@code ProductionPlanServiceImpl#deductProcessSheetStockFeeds}) 逐笔记下
 * 「哪一行、扣了哪个批次、扣了多少 (来源原生单位)」, 存在结单上 ({@code production_settlements.stock_feed_detail})。
 * 整单撤回照着它原样还回, 并把这些行重新标成待扣 —— 再结单时它们才会且只会再扣一次。
 *
 * <p>⛔ 撤回时不从行上的 kg 现算: 结单到撤回之间每盒克重可能改过, 现算还回的盒数就和当时扣的对不上。
 *
 * <p>{@code null} 列 = 这个功能上线前的结单 (没有明细); 新结单一律写 (没有投料就是 {@code []}),
 * 所以撤回能分清「没扣过」和「扣过但没记」。
 */
public final class SettlementStockFeedDetail {

    /** 常驻半成品投料 ({@code WipInventoryService#consumeClerkSemiStrict})。 */
    public static final String KIND_SEMI = "SEMI_FINISHED";
    /** 成品投料 ({@code FinishedGoodsFeedService#consumeForFeedStrict})。 */
    public static final String KIND_FINISHED = "FINISHED_GOODS";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 一笔扣减。
     *
     * @param kind        {@link #KIND_SEMI} / {@link #KIND_FINISHED}
     * @param batchNumber 被扣的半成品批次号 / 成品批次号
     * @param feedKg      行上记的投料量 (kg), 只做核对展示
     * @param quantity    实际扣掉的量 (来源原生单位), 撤回按它还
     * @param rowId       哪一行逐道录入扣的
     */
    public record Entry(String kind, String batchNumber, BigDecimal feedKg, BigDecimal quantity, Long rowId) {
    }

    private SettlementStockFeedDetail() {
    }

    /**
     * 结单读哪些逐道行: 有载荷、不是草稿; 已提交的一律算; 没有提交状态的旧行按旧的行状态
     * (空 / SAVED / SUBMITTED) 算。⛔ 不看 {@code interim_settled_at} —— 结单扣投料从来不看戳。
     *
     * <p>结单扣料 ({@code deductProcessSheetStockFeeds}) 与撤回判定旧结单扣过什么用的是同一份判定;
     * 两边各写一份, 一边改了另一边就会漏判 (旧结单撤回放行, 重结再扣一次)。
     */
    public static boolean isSettlementRow(com.cretas.aims.entity.processentry.ProcessSheetRow row) {
        if (row == null || row.getRowPayload() == null || row.getRowPayload().isBlank()) {
            return false;
        }
        String status = trimToNull(row.getRowStatus());
        String submission = trimToNull(row.getSubmissionStatus());
        if (com.cretas.aims.entity.processentry.ProcessSheetRow.SUBMISSION_DRAFT.equals(submission)) {
            return false;
        }
        if (com.cretas.aims.entity.processentry.ProcessSheetRow.SUBMISSION_SUBMITTED.equals(submission)) {
            return true;
        }
        // 提交状态这一列出现之前写的行保留旧的行状态语义; 新的草稿行永远进不了结单。
        boolean legacy = submission == null
                || com.cretas.aims.entity.processentry.ProcessSheetRow.SUBMISSION_LEGACY.equals(submission);
        return legacy && (status == null || "SAVED".equals(status) || "SUBMITTED".equals(status));
    }

    public static boolean isDraft(ProcessSheetRow row) {
        String submission = trimToNull(row.getSubmissionStatus());
        return ProcessSheetRow.SUBMISSION_DRAFT.equals(submission)
                || ((submission == null || ProcessSheetRow.SUBMISSION_LEGACY.equals(submission))
                    && ProcessSheetRow.SUBMISSION_DRAFT.equals(trimToNull(row.getRowStatus())));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String write(List<Entry> entries) {
        try {
            return MAPPER.writeValueAsString(entries == null ? List.of() : entries);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("结单投料扣减明细无法写入结单", e);
        }
    }

    /**
     * @return 明细; {@code detail == null} 时返回 {@code null} (旧结单没有明细, 调用方自己决定能不能撤)
     */
    public static List<Entry> parse(String detail) {
        if (detail == null) {
            return null;
        }
        if (detail.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(detail, new TypeReference<List<Entry>>() { });
        } catch (JsonProcessingException e) {
            throw new BusinessException(409, "结单的投料扣减明细无法解析, 不能撤回")
                    .withCode("SETTLEMENT_STOCK_FEED_DETAIL_INVALID")
                    .withHint("请联系管理员核对这张结单的投料扣减明细");
        }
    }
}
