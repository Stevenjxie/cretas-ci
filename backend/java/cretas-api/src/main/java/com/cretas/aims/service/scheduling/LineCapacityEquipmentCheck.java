package com.cretas.aims.service.scheduling;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.ProductEquipmentRequirement;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.ProductionLineCapacityConfig.CapacityUnit;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.EquipmentRepository;
import com.cretas.aims.repository.ProductEquipmentRequirementRepository;
import com.cretas.aims.repository.ProductionLineCapacityConfigRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.service.ImpactAnalysisService.ResourceCheckResult;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * S4 插单可行性的产能与设备口径: 只读对话建厂 / 工厂配置写下的配置, 结果三态
 * READY (核对过且够) / MISSING (缺配置, 未验证) / CONFLICT (核对过且不够)。
 *
 * <p>不换算单位、不套默认产能 (旧的 hourly_capacity 500 kg 不算读数)、不靠字符串猜设备。
 * 设备的未来停机 / 占用窗口还没有建模, READY 的设备只说明「配置了且当前不在检修/报废」。
 */
@Service
@RequiredArgsConstructor
public class LineCapacityEquipmentCheck {

    public static final String READY = "READY";
    public static final String MISSING = "MISSING";
    public static final String CONFLICT = "CONFLICT";

    private static final Set<String> EQUIPMENT_DOWN = Set.of("maintenance", "scrapped");
    private static final Set<String> EQUIPMENT_UP = Set.of("idle", "running");
    private static final DateTimeFormatter CAPACITY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Comparator<ProductionLineCapacityConfig> CAPACITY_PRIORITY = Comparator
            .comparing((ProductionLineCapacityConfig config) -> config.getProductTypeId() != null)
            .thenComparing(ProductionLineCapacityConfig::getEffectiveFrom,
                    Comparator.nullsFirst(Comparator.naturalOrder()));

    private final ProductionLineCapacityConfigRepository capacityConfigs;
    private final ProductEquipmentRequirementRepository equipmentRequirements;
    private final ProductionLineRepository productionLines;
    private final EquipmentRepository equipment;

    /** READY / MISSING / CONFLICT, read off a check result built by this class. */
    public static String status(ResourceCheckResult r) {
        if (!r.isVerified()) {
            return MISSING;
        }
        return r.isAvailable() ? READY : CONFLICT;
    }

    /**
     * 在 [start, end) 这个时段里, 单条产线最多能做多少 (订单只排在一条线上, 所以取单线最大值)。
     *
     * @param unit 订单数量的单位 (PIECE / KG / BATCH, 大小写不敏感); 为空或不认识 ⇒ MISSING
     * @param preferredLineId 指定了产线就只看这条线
     */
    @Transactional(readOnly = true)
    public ResourceCheckResult checkCapacity(String factoryId, String productTypeId, BigDecimal quantity, String unit,
                                             String preferredLineId, LocalDateTime start, LocalDateTime end) {
        if (productTypeId == null || quantity == null) {
            return ResourceCheckResult.unverified("CAPACITY", "产能未验证: 缺少产品或插单数量", quantity);
        }
        CapacityUnit orderUnit = parseUnit(unit);
        if (orderUnit == null) {
            // D-S4-03-MSG: 单位是「袋」「盒」时旧文案写「没有单位」, 误导人去补单位。
            // 区分两种: 真没填 vs 填了但产线产能不按这个单位配置 (不换算, Owner 10-28)。
            String msg = (unit == null || unit.isBlank())
                    ? "产能未验证: 插单数量没有单位 (件 PIECE / 千克 KG / 批 BATCH)"
                    : "产能未验证: 产线产能只按 件 / kg / 批 配置, 插单单位「" + unit.trim()
                            + "」无法核对换线产能 (同线顺延不受影响)";
            return ResourceCheckResult.unverified("CAPACITY", msg, quantity);
        }
        return check(factoryId, productTypeId, quantity, preferredLineId, start, end,
                c -> c.getCapacityUnit() == orderUnit, unitLabel(orderUnit));
    }

    /** PIECE on this product's own row is measured in the product's stored unit. */
    @Transactional(readOnly = true)
    public ResourceCheckResult checkProductSpecificPieceCapacity(
            String factoryId, String productTypeId, BigDecimal quantity, String productUnit,
            String preferredLineId, LocalDateTime start, LocalDateTime end) {
        return check(factoryId, productTypeId, quantity, preferredLineId, start, end,
                c -> productTypeId.equals(c.getProductTypeId()) && c.getCapacityUnit() == CapacityUnit.PIECE,
                productUnit);
    }

    /** Diagnostic for a slot that lacks effective product-specific PIECE capacity. */
    @Transactional(readOnly = true)
    public Optional<String> futureProductSpecificPieceCapacityMessage(
            String factoryId, String productTypeId, String lineId, LocalDateTime start) {
        boolean lineExists = productionLines.findByFactoryIdAndDeletedAtIsNull(factoryId).stream()
                .anyMatch(line -> lineId.equals(line.getId()));
        if (!lineExists) {
            return Optional.empty();
        }
        return futureCapacityMessage(factoryId, start, c -> lineId.equals(c.getProductionLineId())
                && productTypeId.equals(c.getProductTypeId()) && c.getCapacityUnit() == CapacityUnit.PIECE);
    }

    /**
     * 按工厂自己的包装单位 (如 袋 / 盒) 核对产能 —— 只在工厂开关 {@code production.capacity.package_unit_mode = FACTORY_UNIT}
     * 时由调用方使用。只认 {@link CapacityUnit#PACKAGE} 行且其 {@code packageUnit} 与计划单位等价 (由 {@code sameUnit} 判定,
     * 调用方传单位契约, ⛔ 不比字符串、⛔ 不换算)。
     */
    @Transactional(readOnly = true)
    public ResourceCheckResult checkCapacityInPackageUnit(String factoryId, String productTypeId, BigDecimal quantity,
                                                          String packageUnit, BiPredicate<String, String> sameUnit,
                                                          String preferredLineId, LocalDateTime start, LocalDateTime end) {
        if (productTypeId == null || quantity == null) {
            return ResourceCheckResult.unverified("CAPACITY", "产能未验证: 缺少产品或插单数量", quantity);
        }
        if (packageUnit == null || packageUnit.isBlank()) {
            return ResourceCheckResult.unverified("CAPACITY", "产能未验证: 计划数量没有单位", quantity);
        }
        String unit = packageUnit.trim();
        return check(factoryId, productTypeId, quantity, preferredLineId, start, end,
                c -> c.getCapacityUnit() == CapacityUnit.PACKAGE && c.getPackageUnit() != null
                        && sameUnit.test(c.getPackageUnit(), unit),
                unit);
    }

    private ResourceCheckResult check(String factoryId, String productTypeId, BigDecimal quantity, String preferredLineId,
                                      LocalDateTime start, LocalDateTime end,
                                      Predicate<ProductionLineCapacityConfig> unitMatches, String orderUnitLabel) {
        BigDecimal hours = BigDecimal.valueOf(Duration.between(start, end).toMinutes())
                .divide(BigDecimal.valueOf(60), 4, RoundingMode.HALF_UP);

        Map<String, ProductionLine> lines = productionLines.findByFactoryIdAndDeletedAtIsNull(factoryId).stream()
                .collect(Collectors.toMap(ProductionLine::getId, Function.identity()));

        // 专用优先于通用，同级取时段开始时最近生效的版本。
        Map<String, List<ProductionLineCapacityConfig>> perLine = new LinkedHashMap<>();
        for (ProductionLineCapacityConfig c : capacityConfigs.findEffectiveForProduct(factoryId, productTypeId, start)) {
            if (preferredLineId != null && !preferredLineId.equals(c.getProductionLineId())) {
                continue;
            }
            perLine.computeIfAbsent(c.getProductionLineId(), key -> new ArrayList<>()).add(c);
        }

        List<String> otherUnits = new ArrayList<>();
        List<String> lineDown = new ArrayList<>();
        ProductionLineCapacityConfig best = null;
        for (var entry : perLine.entrySet()) {
            ProductionLine line = lines.get(entry.getKey());
            if (line == null) {
                continue;
            }
            String name = line.getName();
            List<ProductionLineCapacityConfig> candidates = entry.getValue();
            candidates.sort(CAPACITY_PRIORITY.reversed());
            ProductionLineCapacityConfig c = candidates.getFirst();
            if (candidates.size() > 1 && CAPACITY_PRIORITY.compare(c, candidates.get(1)) == 0
                    && line.getStatus() == ProductionLine.LineStatus.active) {
                String effective = c.getEffectiveFrom() == null ? "未填" : c.getEffectiveFrom().format(CAPACITY_TIME);
                return ResourceCheckResult.unverified("CAPACITY",
                        "产能未验证: " + name + " 有多条同优先级、同生效时间（" + effective
                                + "）的产能配置，请在工厂配置中确认并只保留一条。", quantity);
            }
            if (!unitMatches.test(c)) {
                otherUnits.add(name + " 配的是 " + label(c) + "/小时");
                continue;
            }
            if (line.getStatus() != ProductionLine.LineStatus.active) {
                lineDown.add(name + " (" + line.getStatus() + ")");
                continue;
            }
            if (best == null || c.getCapacityPerHour().compareTo(best.getCapacityPerHour()) > 0) {
                best = c;
            }
        }

        if (best == null) {
            if (!lineDown.isEmpty()) {
                return ResourceCheckResult.unavailable("CAPACITY",
                        "产能不足: 配了" + orderUnitLabel + "产能的产线都不在运行: " + String.join("、", lineDown),
                        BigDecimal.ZERO, quantity);
            }
            var futureMessage = futureCapacityMessage(factoryId, start, c ->
                    lines.containsKey(c.getProductionLineId())
                            && (preferredLineId == null || preferredLineId.equals(c.getProductionLineId()))
                            && (c.getProductTypeId() == null || c.getProductTypeId().equals(productTypeId))
                            && unitMatches.test(c));
            if (futureMessage.isPresent()) {
                return ResourceCheckResult.unverified("CAPACITY", futureMessage.get(), quantity);
            }
            String scope = preferredLineId == null ? "本厂没有产线" : "指定产线";
            String detail = otherUnits.isEmpty() ? "" : " (" + String.join("; ", otherUnits) + ")";
            return ResourceCheckResult.unverified("CAPACITY",
                    "产能未验证: " + scope + "配置该产品按" + orderUnitLabel + "计的每小时产能" + detail
                            + ", 请在工厂配置或对话建厂里补上", quantity);
        }

        BigDecimal canDo = best.getCapacityPerHour().multiply(hours).setScale(3, RoundingMode.HALF_UP);
        String lineName = lines.get(best.getProductionLineId()).getName();
        if (canDo.compareTo(quantity) >= 0) {
            return ResourceCheckResult.available("CAPACITY", canDo, quantity,
                    lineName + " 每小时 " + plain(best.getCapacityPerHour()) + " " + orderUnitLabel
                            + ", 本时段最多 " + plain(canDo) + " " + orderUnitLabel);
        }
        return ResourceCheckResult.unavailable("CAPACITY",
                "产能不足: 需要 " + plain(quantity) + " " + orderUnitLabel + ", 本时段单线最多 "
                        + plain(canDo) + " " + orderUnitLabel + " (" + lineName + ")",
                canDo, quantity);
    }

    private Optional<String> futureCapacityMessage(
            String factoryId, LocalDateTime start, Predicate<ProductionLineCapacityConfig> matches) {
        return capacityConfigs.findByFactoryId(factoryId).stream()
                .filter(matches)
                .map(ProductionLineCapacityConfig::getEffectiveFrom)
                .filter(at -> at != null && at.isAfter(start))
                .min(Comparator.naturalOrder())
                .map(at -> ErrorMessages.text("scheduling.capacity.future_effective",
                        "effectiveAt", at.format(CAPACITY_TIME), "slotStart", start.format(CAPACITY_TIME)));
    }

    /** 做这个产品要用到的设备是否都配置了、属于本厂、且不在检修/报废。 */
    @Transactional(readOnly = true)
    public ResourceCheckResult checkEquipment(String factoryId, String productTypeId) {
        if (productTypeId == null) {
            return ResourceCheckResult.unverified("EQUIPMENT", "设备未验证: 缺少产品", BigDecimal.ONE);
        }
        List<Long> ids = equipmentRequirements.findByFactoryIdAndProductTypeId(factoryId, productTypeId).stream()
                .map(ProductEquipmentRequirement::getEquipmentId).distinct().sorted().toList();
        BigDecimal required = BigDecimal.valueOf(ids.size());
        if (ids.isEmpty()) {
            return ResourceCheckResult.unverified("EQUIPMENT",
                    "设备未验证: 该产品没有配置所需设备, 请在工厂配置或对话建厂里补上", BigDecimal.ONE);
        }
        Map<Long, FactoryEquipment> found = equipment.findByIdIn(ids).stream()
                .filter(e -> factoryId.equals(e.getFactoryId()))
                .collect(Collectors.toMap(FactoryEquipment::getId, Function.identity()));

        List<String> gone = new ArrayList<>();
        List<String> down = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        List<String> up = new ArrayList<>();
        for (Long id : ids) {
            FactoryEquipment e = found.get(id);
            if (e == null) {
                gone.add("#" + id);
                continue;
            }
            String st = e.getStatus() == null ? "" : e.getStatus().toLowerCase(Locale.ROOT);
            String label = e.getEquipmentName() + " (" + e.getEquipmentCode() + ")";
            if (EQUIPMENT_DOWN.contains(st)) {
                down.add(label + " " + st);
            } else if (EQUIPMENT_UP.contains(st)) {
                up.add(label);
            } else {
                unknown.add(label + " 状态 " + (st.isEmpty() ? "空" : st));
            }
        }
        if (!down.isEmpty()) {
            return ResourceCheckResult.unavailable("EQUIPMENT", "设备不可用: " + String.join("、", down),
                    BigDecimal.valueOf(up.size()), required);
        }
        if (!gone.isEmpty() || !unknown.isEmpty()) {
            List<String> why = new ArrayList<>();
            if (!gone.isEmpty()) {
                why.add("配置的设备在本厂找不到 " + String.join("、", gone));
            }
            if (!unknown.isEmpty()) {
                why.add(String.join("、", unknown));
            }
            return ResourceCheckResult.unverified("EQUIPMENT", "设备未验证: " + String.join("; ", why), required);
        }
        return ResourceCheckResult.available("EQUIPMENT", required, required,
                "所需设备 " + String.join("、", up) + " 均不在检修/报废 (未核对设备排程)");
    }

    /**
     * 件 / kg / 批 三个通用代码。⛔ 不返回 {@link CapacityUnit#PACKAGE}: 包装单位产能必须带具体单位名,
     * 只能走 {@link #checkCapacityInPackageUnit} (工厂开关 FACTORY_UNIT), 不能当成一个通用单位被订单 / 插单直接认。
     */
    public static CapacityUnit parseUnit(String unit) {
        if (unit == null || unit.isBlank()) {
            return null;
        }
        try {
            CapacityUnit u = CapacityUnit.valueOf(unit.trim().toUpperCase(Locale.ROOT));
            return u == CapacityUnit.PACKAGE ? null : u;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Resolve the capacity dimension of the stored product unit without converting quantities. */
    public static String capacityUnitForProduct(String productUnit) {
        if (productUnit == null) {
            return null;
        }
        if (UnitContractServiceImpl.isBuiltInCountingUnit(productUnit)) {
            return CapacityUnit.PIECE.name();
        }
        return switch (productUnit.trim().toLowerCase(Locale.ROOT)) {
            case "kg", "公斤", "千克" -> CapacityUnit.KG.name();
            case "批", "batch" -> CapacityUnit.BATCH.name();
            default -> null;
        };
    }

    private static String label(ProductionLineCapacityConfig c) {
        return c.getCapacityUnit() == CapacityUnit.PACKAGE
                ? (c.getPackageUnit() == null ? "包装单位" : c.getPackageUnit())
                : unitLabel(c.getCapacityUnit());
    }

    public static String unitLabel(CapacityUnit u) {
        return switch (u) {
            case PIECE -> "件";
            case KG -> "kg";
            case BATCH -> "批";
            case PACKAGE -> "包装单位";
        };
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }
}
