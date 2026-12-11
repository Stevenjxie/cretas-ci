package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger;
import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger.SourceType;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsInboundLedgerRepository;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitNormalizationResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * B291 入库流水汇总 (只读)。
 *
 * <p>口径: 入库时间在 [from, to] 内的入库流水数量合计, 原料与成品分开, 每一侧按单位分别合计
 * (kg 与箱等不同单位不相加, 也不做换算; kg / KG / 公斤 经 {@link UnitContractService#normalize} 归成同一行,
 * 认不出的单位原样单列, 不当成 kg)。所有查询都带 factory_id。</p>
 *
 * <ul>
 *   <li>原料: material_batches.inbound_date 在期间内。只把外部来料 (采购收货 / 客户来料 / 赠品 / 手工新建)
 *       计入「原料入库合计」; 调拨转入、期初录入、其他来源各自单列, 不并进合计;
 *       领料移库 / 在制品 / 副产品 / 委外 / 退料这些厂内流转只报批次数, 不计。</li>
 *   <li>成品: 读成品入库流水 finished_goods_inbound_ledger (每笔入库发生时写一行)。生产入库 = 生产首次实收 +
 *       同批号追加实收, 各自按发生时间计入所属期间; 调拨转入、移隔离转入、退货、委外、期初等按来源单列,
 *       不并进生产入库; 手工调整不写流水, 也就不计入入库。流水从建表上线起才有, 不回填: 期间早于记录起点时
 *       成品部分回答「不可用」并给出起点, 不给 0, 也不给倒推数。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class InventoryInboundSummaryService {

    public static final Set<String> CUSTOMER_MATERIAL_SOURCES = Set.of(
            "CUSTOMER_MATERIAL_ARRIVAL", "SALES_ORDER_CUSTOMER_SUPPLIED");
    /** 外部来料: 计入原料入库合计。null = 手工新建批次。 */
    static final Set<String> RAW_EXTERNAL = java.util.stream.Stream.concat(
            CUSTOMER_MATERIAL_SOURCES.stream(), java.util.stream.Stream.of("PURCHASE_RECEIVE", "FREE_GIFT"))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    /** 厂内流转: 不是入库流水, 只报批次数。 */
    static final Set<String> RAW_INTERNAL = Set.of(
            "MATERIAL_REQUISITION", "PRODUCTION_BATCH", "BYPRODUCT", "OUTSOURCE_ISSUE", "OUTSOURCE_RECEIVE",
            "MATERIAL_REQUISITION_RETURN");

    /** 成品非生产入库各来源的中文名 (单列, 不并进生产入库)。 */
    static final Map<SourceType, String> FINISHED_SIDE_LABELS;

    static {
        Map<SourceType, String> labels = new EnumMap<>(SourceType.class);
        labels.put(SourceType.TRANSFER_IN, "调拨转入");
        labels.put(SourceType.QUARANTINE_IN, "移入隔离仓");
        labels.put(SourceType.SALES_RETURN_IN, "销售退货回库");
        labels.put(SourceType.OUTSOURCE_RECEIPT, "委外收货");
        labels.put(SourceType.OPENING, "期初录入");
        labels.put(SourceType.MANUAL_CREATE, "手工新建");
        FINISHED_SIDE_LABELS = labels;
    }

    private static final String NO_UNIT = "未填单位";
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public enum Scope { RAW, FINISHED, ALL }

    private final MaterialBatchRepository materialBatchRepository;
    private final FinishedGoodsInboundLedgerRepository inboundLedgerRepository;
    private final UnitContractService unitContractService;

    @Transactional(readOnly = true)
    public Map<String, Object> summarize(String factoryId, LocalDate from, LocalDate to, Scope scope) {
        if (factoryId == null || factoryId.isBlank()) {
            throw new IllegalArgumentException("factoryId is required");
        }
        UnitResolver units = new UnitResolver(factoryId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metric", "入库时间在 " + from + " 至 " + to + " 内的入库流水数量合计；原料与成品分开，按单位分别合计，"
                + "不同单位不相加；不是当前库存余量");
        List<String> sentences = new ArrayList<>();
        if (scope != Scope.FINISHED) {
            Map<String, Object> raw = summarizeRaw(factoryId, from, to, units);
            result.put("rawMaterial", raw);
            sentences.add((String) raw.get("sentence"));
        }
        if (scope != Scope.RAW) {
            Map<String, Object> finished = summarizeFinished(factoryId, from, to, units);
            result.put("finishedGoods", finished);
            sentences.add((String) finished.get("sentence"));
        }
        result.put("message", String.join("\n", sentences));
        return result;
    }

    private Map<String, Object> summarizeRaw(String factoryId, LocalDate from, LocalDate to, UnitResolver units) {
        UnitTotals counted = new UnitTotals();
        UnitTotals transferIn = new UnitTotals();
        UnitTotals opening = new UnitTotals();
        UnitTotals other = new UnitTotals();
        long internalBatches = 0;
        long reconstructed = 0;
        for (Object[] row : materialBatchRepository.sumInboundFlowBySourceAndUnit(factoryId, from, to)) {
            String source = row[0] == null ? null : row[0].toString();
            UnitKey unit = units.resolve(row[1]);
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
        out.put("batchCount", counted.countTotal());
        out.put("totalsByUnit", counted.rows("batchCount"));
        out.put("transferInByUnit", transferIn.rows("batchCount"));
        out.put("openingByUnit", opening.rows("batchCount"));
        out.put("otherSourceByUnit", other.rows("batchCount"));
        out.put("internalMovementBatchCount", internalBatches);
        out.put("quantityAdjustedAfterInboundBatchCount", reconstructed);
        StringBuilder sb = new StringBuilder();
        if (counted.isEmpty()) {
            sb.append(from).append(" 至 ").append(to).append(" 没有原料入库记录（按入库日期）。");
        } else {
            sb.append("原料入库（入库日期 ").append(from).append(" 至 ").append(to)
                    .append("，按单位分别合计）：").append(counted.describe())
                    .append("，共 ").append(counted.countTotal()).append(" 批。");
        }
        appendSide(sb, "调拨转入", transferIn, "批");
        appendSide(sb, "期初录入", opening, "批");
        appendSide(sb, "其他来源", other, "批");
        if (internalBatches > 0) {
            sb.append("厂内领料移库/在制品/副产品/委外流转 ").append(internalBatches).append(" 批不算入库，未计入。");
        }
        out.put("sentence", sb.toString());
        return out;
    }

    private Map<String, Object> summarizeFinished(String factoryId, LocalDate from, LocalDate to, UnitResolver units) {
        LocalDateTime fromTime = from.atStartOfDay();
        LocalDateTime toTime = to.plusDays(1).atStartOfDay();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("basis", "成品入库流水（每笔入库发生时记录）；生产入库 = 生产首次实收 + 同批号追加实收，按发生时间计入期间；"
                + "调拨转入、移入隔离仓、退货、委外、期初单列不计入；手工调整不算入库");
        LocalDateTime recordingStart = recordingStart(factoryId);
        if (recordingStart == null || fromTime.isBefore(recordingStart)) {
            String since = recordingStart == null ? null : display(recordingStart);
            out.put("available", false);
            out.put("recordingStartedAt", since);
            out.put("sentence", since == null
                    ? "成品入库：该期间的成品入库流水不可用（本厂还没有成品入库流水记录）。"
                    : "成品入库：该期间的成品入库流水不可用（自 " + since + " 起记录）。");
            return out;
        }
        UnitTotals production = new UnitTotals();
        Map<SourceType, UnitTotals> sides = new EnumMap<>(SourceType.class);
        for (Object[] row : inboundLedgerRepository.sumBySourceAndUnit(factoryId, fromTime, toTime)) {
            SourceType source = SourceType.valueOf(row[0].toString());
            UnitKey unit = units.resolve(row[1]);
            long entries = ((Number) row[2]).longValue();
            BigDecimal quantity = decimal(row[3]);
            if (FinishedGoodsInboundLedger.PRODUCTION_SOURCES.contains(source)) {
                production.add(unit, entries, quantity);
            } else {
                sides.computeIfAbsent(source, s -> new UnitTotals()).add(unit, entries, quantity);
            }
        }
        // 批次数: 同一批次的首次实收与追加实收只算 1 批 (按归一后的单位去重)。
        Map<UnitKey, Set<String>> productionBatches = new HashMap<>();
        if (!production.isEmpty()) {
            Set<String> productionTypes = FinishedGoodsInboundLedger.PRODUCTION_SOURCES.stream()
                    .map(Enum::name).collect(Collectors.toSet());
            for (Object[] row : inboundLedgerRepository.batchesByUnit(factoryId, fromTime, toTime, productionTypes)) {
                productionBatches.computeIfAbsent(units.resolve(row[0]), u -> new HashSet<>()).add(row[1].toString());
            }
        }
        out.put("available", true);
        out.put("recordingStartedAt", display(recordingStart));
        long batchCount = productionBatches.values().stream().mapToLong(Set::size).sum();
        out.put("batchCount", batchCount);
        out.put("entryCount", production.countTotal());
        List<Map<String, Object>> totals = production.rows("entryCount");
        for (Map<String, Object> row : totals) {
            Set<String> batches = productionBatches.get((UnitKey) row.remove("_key"));
            row.put("batchCount", batches == null ? 0L : (long) batches.size());
        }
        out.put("totalsByUnit", totals);
        List<Map<String, Object>> nonProduction = new ArrayList<>();
        for (Map.Entry<SourceType, UnitTotals> side : sides.entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("sourceType", side.getKey().name());
            entry.put("label", FINISHED_SIDE_LABELS.getOrDefault(side.getKey(), side.getKey().name()));
            List<Map<String, Object>> sideRows = side.getValue().rows("entryCount");
            sideRows.forEach(r -> r.remove("_key"));
            entry.put("totalsByUnit", sideRows);
            nonProduction.add(entry);
        }
        out.put("nonProductionBySource", nonProduction);
        StringBuilder sb = new StringBuilder();
        if (production.isEmpty()) {
            sb.append(from).append(" 至 ").append(to).append(" 没有成品生产入库记录（按入库流水）。");
        } else {
            sb.append("成品生产入库（入库时间 ").append(from).append(" 至 ").append(to)
                    .append("，按单位分别合计）：").append(production.describe())
                    .append("，共 ").append(batchCount).append(" 批（").append(production.countTotal())
                    .append(" 笔入库）。");
        }
        for (Map.Entry<SourceType, UnitTotals> side : sides.entrySet()) {
            appendSide(sb, FINISHED_SIDE_LABELS.getOrDefault(side.getKey(), side.getKey().name()), side.getValue(), "笔");
        }
        out.put("sentence", sb.toString());
        return out;
    }

    /**
     * 成品入库流水从哪一刻起有记录: 建表迁移的执行时间 (库里有 flyway 历史时); 否则取本厂第一条流水的时间。
     * 两者都没有返回 null (= 本厂还没有任何流水, 回答不可用)。
     */
    private LocalDateTime recordingStart(String factoryId) {
        if (inboundLedgerRepository.hasFlywayHistory()) {
            LocalDateTime installedOn = toLocalDateTime(inboundLedgerRepository.ledgerMigrationInstalledOn());
            if (installedOn != null) {
                return installedOn;
            }
        }
        return toLocalDateTime(inboundLedgerRepository.firstOccurredAt(factoryId));
    }

    private static LocalDateTime toLocalDateTime(Object raw) {
        if (raw == null) return null;
        if (raw instanceof LocalDateTime t) return t;
        if (raw instanceof Timestamp t) return t.toLocalDateTime();
        if (raw instanceof java.time.OffsetDateTime t) return t.toLocalDateTime();
        if (raw instanceof java.time.Instant t) return LocalDateTime.ofInstant(t, java.time.ZoneId.systemDefault());
        return LocalDateTime.parse(raw.toString().replace(' ', 'T'));
    }

    private static String display(LocalDateTime time) {
        return time.toLocalTime().equals(LocalTime.MIDNIGHT) ? time.toLocalDate().toString() : time.format(MINUTE);
    }

    private static void appendSide(StringBuilder sb, String label, UnitTotals totals, String countWord) {
        if (!totals.isEmpty()) {
            sb.append("另有").append(label).append(" ").append(totals.describe())
                    .append("（").append(totals.countTotal()).append(" ").append(countWord).append("），未计入上面的合计。");
        }
    }

    private static BigDecimal decimal(Object raw) {
        if (raw == null) return BigDecimal.ZERO;
        return raw instanceof BigDecimal d ? d : new BigDecimal(raw.toString());
    }

    /** 归一后的单位: 认得出的用规范码 (kg / KG / 公斤 → kg), 认不出的原样单列。 */
    record UnitKey(String label, boolean recognized) implements Comparable<UnitKey> {
        @Override
        public int compareTo(UnitKey other) {
            int byLabel = label.compareTo(other.label);
            return byLabel != 0 ? byLabel : Boolean.compare(recognized, other.recognized);
        }
    }

    /** 每次汇总内缓存归一结果 (normalize 每次会读本厂单位表)。 */
    private final class UnitResolver {
        private final String factoryId;
        private final Map<String, UnitKey> cache = new HashMap<>();

        UnitResolver(String factoryId) {
            this.factoryId = factoryId;
        }

        UnitKey resolve(Object raw) {
            String trimmed = raw == null ? "" : raw.toString().trim();
            if (trimmed.isEmpty()) {
                return new UnitKey(NO_UNIT, false);
            }
            return cache.computeIfAbsent(trimmed, t -> {
                UnitNormalizationResult normalized = unitContractService.normalize(factoryId, t);
                return normalized != null && normalized.recognized() && normalized.code() != null
                        ? new UnitKey(normalized.code(), true)
                        : new UnitKey(t, false);
            });
        }
    }

    /** 按归一后的单位分别累加; 不同单位永远落在不同的行。count 是批次数 (原料) 或入库笔数 (成品)。 */
    static final class UnitTotals {
        private final Map<UnitKey, long[]> counts = new LinkedHashMap<>();
        private final Map<UnitKey, BigDecimal> quantities = new LinkedHashMap<>();

        void add(UnitKey unit, long count, BigDecimal quantity) {
            counts.computeIfAbsent(unit, u -> new long[1])[0] += count;
            quantities.merge(unit, quantity, BigDecimal::add);
        }

        boolean isEmpty() {
            return counts.isEmpty();
        }

        long countTotal() {
            return counts.values().stream().mapToLong(c -> c[0]).sum();
        }

        /** 每行: unit / quantity / countField; 认不出的单位多带 recognized=false。成品行另带内部键 _key 供调用方补批次数。 */
        List<Map<String, Object>> rows(String countField) {
            List<Map<String, Object>> rows = new ArrayList<>();
            quantities.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("unit", e.getKey().label());
                row.put("quantity", e.getValue().stripTrailingZeros().toPlainString());
                row.put(countField, counts.get(e.getKey())[0]);
                if (!e.getKey().recognized()) {
                    row.put("recognized", false);
                }
                if ("entryCount".equals(countField)) {
                    row.put("_key", e.getKey());
                }
                rows.add(row);
            });
            return rows;
        }

        String describe() {
            List<String> parts = new ArrayList<>();
            quantities.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                String label = e.getKey().label();
                boolean flagged = !e.getKey().recognized() && !NO_UNIT.equals(label);
                parts.add(e.getValue().stripTrailingZeros().toPlainString() + " " + label
                        + (flagged ? "（未识别单位，单列）" : ""));
            });
            return String.join("；", parts);
        }
    }
}
