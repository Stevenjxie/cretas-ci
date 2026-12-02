package com.cretas.aims.service.inventory;

import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B291 入库流水汇总 (只读)。
 *
 * <p>口径: 入库时间在 [from, to] 内的入库流水数量合计, 原料与成品分开, 每一侧按单位分别合计
 * (kg 与箱等不同单位不相加, 也不做换算)。取的是入库当时的数量 (扣掉入库后对入库数量本身的调整),
 * 不是当前余量, 不和库存快照混用。所有查询都带 factory_id。</p>
 *
 * <ul>
 *   <li>原料: material_batches.inbound_date 在期间内。只把外部来料 (采购收货 / 客户来料 / 赠品 / 手工新建)
 *       计入「原料入库合计」; 调拨转入、期初录入、其他来源各自单列, 不并进合计;
 *       领料移库 / 在制品 / 副产品 / 委外 / 退料这些厂内流转只报批次数, 不计。</li>
 *   <li>成品: finished_goods_batches.created_at 在期间内、生产入库 (挂生产计划、非退货); 非生产入库
 *       (调拨 / 退货等) 单列, 不并进合计; 已撤回的不计。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class InventoryInboundSummaryService {

    /** 外部来料: 计入原料入库合计。null = 手工新建批次。 */
    static final Set<String> RAW_EXTERNAL = Set.of(
            "PURCHASE_RECEIVE", "CUSTOMER_MATERIAL_ARRIVAL", "SALES_ORDER_CUSTOMER_SUPPLIED", "FREE_GIFT");
    /** 厂内流转: 不是入库流水, 只报批次数。 */
    static final Set<String> RAW_INTERNAL = Set.of(
            "MATERIAL_REQUISITION", "PRODUCTION_BATCH", "BYPRODUCT", "OUTSOURCE_ISSUE", "OUTSOURCE_RECEIVE",
            "MATERIAL_REQUISITION_RETURN");

    public enum Scope { RAW, FINISHED, ALL }

    private final MaterialBatchRepository materialBatchRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;

    @Transactional(readOnly = true)
    public Map<String, Object> summarize(String factoryId, LocalDate from, LocalDate to, Scope scope) {
        if (factoryId == null || factoryId.isBlank()) {
            throw new IllegalArgumentException("factoryId is required");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metric", "入库时间在 " + from + " 至 " + to + " 内的入库流水数量合计；原料与成品分开，按单位分别合计，"
                + "不同单位不相加；不是当前库存余量");
        List<String> sentences = new ArrayList<>();
        if (scope != Scope.FINISHED) {
            Map<String, Object> raw = summarizeRaw(factoryId, from, to);
            result.put("rawMaterial", raw);
            sentences.add((String) raw.get("sentence"));
        }
        if (scope != Scope.RAW) {
            Map<String, Object> finished = summarizeFinished(factoryId, from, to);
            result.put("finishedGoods", finished);
            sentences.add((String) finished.get("sentence"));
        }
        result.put("message", String.join("\n", sentences));
        return result;
    }

    private Map<String, Object> summarizeRaw(String factoryId, LocalDate from, LocalDate to) {
        UnitTotals counted = new UnitTotals();
        UnitTotals transferIn = new UnitTotals();
        UnitTotals opening = new UnitTotals();
        UnitTotals other = new UnitTotals();
        long internalBatches = 0;
        long reconstructed = 0;
        for (Object[] row : materialBatchRepository.sumInboundFlowBySourceAndUnit(factoryId, from, to)) {
            String source = row[0] == null ? null : row[0].toString();
            String unit = unitOf(row[1]);
            boolean internalBatch = Boolean.TRUE.equals(row[2]);
            long batches = ((Number) row[3]).longValue();
            BigDecimal quantity = decimal(row[4]);
            reconstructed += ((Number) row[5]).longValue();
            if (internalBatch || (source != null && RAW_INTERNAL.contains(source))) {
                internalBatches += batches;
            } else if (source == null || RAW_EXTERNAL.contains(source)) {
                counted.add(unit, batches, quantity);
            } else if ("TRANSFER_IN".equals(source)) {
                transferIn.add(unit, batches, quantity);
            } else if ("OPENING".equals(source)) {
                opening.add(unit, batches, quantity);
            } else {
                other.add(unit, batches, quantity);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("basis", "原料批次入库日期 inbound_date；采购收货、客户来料、赠品、手工新建计入合计");
        out.put("batchCount", counted.batchCount());
        out.put("totalsByUnit", counted.rows());
        out.put("transferInByUnit", transferIn.rows());
        out.put("openingByUnit", opening.rows());
        out.put("otherSourceByUnit", other.rows());
        out.put("internalMovementBatchCount", internalBatches);
        out.put("quantityAdjustedAfterInboundBatchCount", reconstructed);
        StringBuilder sb = new StringBuilder();
        if (counted.isEmpty()) {
            sb.append(from).append(" 至 ").append(to).append(" 没有原料入库记录（按入库日期）。");
        } else {
            sb.append("原料入库（入库日期 ").append(from).append(" 至 ").append(to)
                    .append("，按单位分别合计）：").append(counted.describe())
                    .append("，共 ").append(counted.batchCount()).append(" 批。");
        }
        appendSide(sb, "调拨转入", transferIn);
        appendSide(sb, "期初录入", opening);
        appendSide(sb, "其他来源", other);
        if (internalBatches > 0) {
            sb.append("厂内领料移库/在制品/副产品/委外流转 ").append(internalBatches).append(" 批不算入库，未计入。");
        }
        out.put("sentence", sb.toString());
        return out;
    }

    private Map<String, Object> summarizeFinished(String factoryId, LocalDate from, LocalDate to) {
        UnitTotals production = new UnitTotals();
        UnitTotals nonProduction = new UnitTotals();
        long reconstructed = 0;
        for (Object[] row : finishedGoodsBatchRepository.sumInboundFlowByUnit(
                factoryId, from.atStartOfDay(), to.plusDays(1).atStartOfDay())) {
            String unit = unitOf(row[0]);
            boolean productionInbound = Boolean.TRUE.equals(row[1]);
            long batches = ((Number) row[2]).longValue();
            BigDecimal quantity = decimal(row[3]);
            reconstructed += ((Number) row[4]).longValue();
            (productionInbound ? production : nonProduction).add(unit, batches, quantity);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("basis", "成品批次入库时间 created_at；挂生产计划的生产入库计入合计，已撤回不计");
        out.put("batchCount", production.batchCount());
        out.put("totalsByUnit", production.rows());
        out.put("nonProductionByUnit", nonProduction.rows());
        out.put("quantityAdjustedAfterInboundBatchCount", reconstructed);
        StringBuilder sb = new StringBuilder();
        if (production.isEmpty()) {
            sb.append(from).append(" 至 ").append(to).append(" 没有成品生产入库记录（按入库时间）。");
        } else {
            sb.append("成品生产入库（入库时间 ").append(from).append(" 至 ").append(to)
                    .append("，按单位分别合计）：").append(production.describe())
                    .append("，共 ").append(production.batchCount()).append(" 批。");
        }
        appendSide(sb, "调拨/退货等非生产入库", nonProduction);
        out.put("sentence", sb.toString());
        return out;
    }

    private static void appendSide(StringBuilder sb, String label, UnitTotals totals) {
        if (!totals.isEmpty()) {
            sb.append("另有").append(label).append(" ").append(totals.describe())
                    .append("（").append(totals.batchCount()).append(" 批），未计入上面的合计。");
        }
    }

    private static String unitOf(Object raw) {
        String unit = raw == null ? "" : raw.toString().trim();
        return unit.isEmpty() ? "未填单位" : unit;
    }

    private static BigDecimal decimal(Object raw) {
        if (raw == null) return BigDecimal.ZERO;
        return raw instanceof BigDecimal d ? d : new BigDecimal(raw.toString());
    }

    /** 按单位分别累加; 键就是单位本身, 不同单位永远落在不同的行。 */
    static final class UnitTotals {
        private final Map<String, long[]> batches = new LinkedHashMap<>();
        private final Map<String, BigDecimal> quantities = new LinkedHashMap<>();

        void add(String unit, long batchCount, BigDecimal quantity) {
            batches.computeIfAbsent(unit, u -> new long[1])[0] += batchCount;
            quantities.merge(unit, quantity, BigDecimal::add);
        }

        boolean isEmpty() {
            return batches.isEmpty();
        }

        long batchCount() {
            return batches.values().stream().mapToLong(b -> b[0]).sum();
        }

        List<Map<String, Object>> rows() {
            List<Map<String, Object>> rows = new ArrayList<>();
            quantities.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("unit", e.getKey());
                row.put("quantity", e.getValue().stripTrailingZeros().toPlainString());
                row.put("batchCount", batches.get(e.getKey())[0]);
                rows.add(row);
            });
            return rows;
        }

        String describe() {
            List<String> parts = new ArrayList<>();
            for (Map<String, Object> row : rows()) {
                parts.add(row.get("quantity") + " " + row.get("unit"));
            }
            return String.join("；", parts);
        }
    }
}
