package com.cretas.aims.service.scheduling;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.ProductEquipmentRequirement;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.ProductionLineCapacityConfig.CapacityUnit;
import com.cretas.aims.entity.ProductionLineCapacityConfig.Source;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.EquipmentRepository;
import com.cretas.aims.repository.ProductEquipmentRequirementRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionLineCapacityConfigRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.security.ActorRef;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * S4 切片 2: 产线产能与产品所需设备的写入 (工厂配置页 / 对话建厂共用)。
 *
 * <p>改一条配置 = 软删现行行 + 插入立即生效的新行, 旧行留作审计。不支持预约未来生效:
 * 每条线 + 产品只有一条在用行, 而插单只认已生效的行, 预约会在生效前留下空窗。
 * 所有引用 (产线、产品、设备) 必须属于本厂, 否则 404, 不写任何东西。
 */
@Service
@RequiredArgsConstructor
public class LineCapacityConfigService {

    private final ProductionLineCapacityConfigRepository capacityConfigs;
    private final ProductEquipmentRequirementRepository equipmentRequirements;
    private final ProductionLineRepository productionLines;
    private final ProductTypeRepository productTypes;
    private final EquipmentRepository equipment;
    private final SchedulingResourceWriteLock resourceWriteLock;
    /** 包装单位产能是否允许 (工厂开关 production.capacity.package_unit_mode = FACTORY_UNIT)。 */
    private final FactoryDisciplinePolicy disciplinePolicy;

    /** 包装单位名最长 (= 列宽)。 */
    static final int PACKAGE_UNIT_MAX = 20;

    @Transactional(readOnly = true)
    public List<ProductionLineCapacityConfig> listCapacity(String factoryId) {
        return listCapacity(factoryId, LocalDateTime.now());
    }

    @Transactional(readOnly = true)
    public List<ProductionLineCapacityConfig> listCapacity(String factoryId, LocalDateTime at) {
        return capacityConfigs.findCurrentAndUpcoming(factoryId, at);
    }

    /**
     * 设定一条线 (可细到产品) 每小时产能; 未指定时间时立即生效。
     *
     * @param productTypeId 为空 = 该线通用
     */
    @Transactional
    public ProductionLineCapacityConfig setCapacity(String factoryId, String productionLineId, String productTypeId,
                                                    BigDecimal capacityPerHour, String unit, Source source,
                                                    ActorRef actor) {
        return setCapacity(factoryId, productionLineId, productTypeId, capacityPerHour, unit, source, actor, null);
    }

    @Transactional
    public ProductionLineCapacityConfig setCapacity(String factoryId, String productionLineId, String productTypeId,
                                                    BigDecimal capacityPerHour, String unit, Source source,
                                                    ActorRef actor, LocalDateTime effectiveFrom) {
        resourceWriteLock.lockFactory(factoryId);
        if (actor == null) {
            throw new BusinessException(401, "无法识别当前操作人, 未保存");
        }
        if (capacityPerHour == null || capacityPerHour.signum() <= 0) {
            throw new BusinessException(400, "每小时产能必须大于 0");
        }
        CapacityUnit capacityUnit = LineCapacityEquipmentCheck.parseUnit(unit);
        String packageUnit = null;
        if (capacityUnit == null) {
            // 工厂开关 FACTORY_UNIT: 允许按本厂自己的包装单位 (袋 / 盒 …) 配产能; 默认 NONE 维持原来的三选一
            boolean allowPackage = disciplinePolicy.packageUnitCapacityMode(factoryId)
                    == FactoryDisciplinePolicy.PackageUnitCapacityMode.FACTORY_UNIT;
            String raw = unit == null ? "" : unit.trim();
            if (!allowPackage || raw.isEmpty() || "PACKAGE".equalsIgnoreCase(raw)) {
                throw new BusinessException(400, allowPackage
                        ? "请填写具体的包装单位 (如 袋、盒), 或 PIECE (件) / KG (千克) / BATCH (批)"
                        : "产能单位只能是 PIECE (件) / KG (千克) / BATCH (批)")
                        .withHint(allowPackage ? "包装单位要和计划下单用的单位一致"
                                : "要按 袋 / 盒 等本厂单位配产能, 先到「业务阈值配置」页的「生产」分类，找到描述以「按「袋」「盒」等包装单位下单的计划」开头的那一项，把取值改为 FACTORY_UNIT");
            }
            if (raw.length() > PACKAGE_UNIT_MAX) {
                throw new BusinessException(400, "包装单位名太长 (最多 " + PACKAGE_UNIT_MAX + " 个字)");
            }
            capacityUnit = CapacityUnit.PACKAGE;
            packageUnit = raw;
        }
        ProductionLine line = productionLines.findByIdAndFactoryIdAndDeletedAtIsNull(productionLineId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "产线不存在或不属于本厂: " + productionLineId));
        String product = productTypeId == null || productTypeId.isBlank() ? null : productTypeId;
        if (product != null && productTypes.findByIdAndFactoryId(product, factoryId).isEmpty()) {
            throw new BusinessException(404, "产品不存在或不属于本厂: " + product);
        }

        LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        LocalDateTime at = effectiveFrom == null ? now : effectiveFrom.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (at.isBefore(now)) {
            throw new BusinessException(400, "生效时间不能早于当前时间，请选择未来时间或留空立即生效");
        }
        if (capacityConfigs.existsByFactoryIdAndProductionLineIdAndProductTypeIdAndEffectiveFrom(
                factoryId, line.getId(), product, at)) {
            throw new BusinessException(409, "该产线和产品在此时间已有产能配置，请选择其他生效时间")
                    .withHint(ErrorMessages.text("lineCapacity.duplicateEffectiveTimeHint"));
        }

        ProductionLineCapacityConfig row = new ProductionLineCapacityConfig();
        row.setFactoryId(factoryId);
        row.setProductionLineId(line.getId());
        row.setProductTypeId(product);
        row.setCapacityPerHour(capacityPerHour);
        row.setCapacityUnit(capacityUnit);
        row.setPackageUnit(packageUnit);
        row.setSource(source);
        row.setActor(actor);
        row.setEffectiveFrom(at);
        return capacityConfigs.saveAndFlush(row);
    }

    /** 软删一条在用的产能配置 (本厂之外 / 不存在 ⇒ 404)。 */
    @Transactional
    public void retireCapacity(String factoryId, Long configId) {
        resourceWriteLock.lockFactory(factoryId);
        ProductionLineCapacityConfig row = capacityConfigs.findByIdAndFactoryId(configId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "产能配置不存在或不属于本厂: " + configId));
        LocalDateTime now = LocalDateTime.now();
        if (row.getEffectiveFrom().isAfter(now)) {
            row.setDeletedAt(now);
        } else {
            // Removing the current version must not reactivate a superseded rate.
            var history = capacityConfigs.findByFactoryIdAndProductionLineIdAndProductTypeIdAndEffectiveFromLessThanEqual(
                    factoryId, row.getProductionLineId(), row.getProductTypeId(), now);
            if (history.stream().anyMatch(c -> c.getEffectiveFrom().isAfter(row.getEffectiveFrom()))) {
                throw new BusinessException(409, "该配置已被替换，请刷新后再操作")
                        .withHint(ErrorMessages.text("lineCapacity.replacedHint"));
            }
            history.forEach(c -> c.setDeletedAt(now));
        }
        capacityConfigs.flush();
    }

    @Transactional(readOnly = true)
    public List<ProductEquipmentRequirement> listEquipmentRequirements(String factoryId) {
        return equipmentRequirements.findByFactoryId(factoryId);
    }

    /**
     * 把一个产品所需设备整体换成给定集合: 不在新集合里的在用行软删, 新增的插入, 不变的保留。
     * 空集合 = 清空 (插单将判设备「未配置」)。
     */
    @Transactional
    public List<ProductEquipmentRequirement> replaceEquipment(String factoryId, String productTypeId,
                                                              Collection<Long> equipmentIds, Source source,
                                                              ActorRef actor) {
        resourceWriteLock.lockFactory(factoryId);
        if (actor == null) {
            throw new BusinessException(401, "无法识别当前操作人, 未保存");
        }
        if (productTypeId == null || productTypes.findByIdAndFactoryId(productTypeId, factoryId).isEmpty()) {
            throw new BusinessException(404, "产品不存在或不属于本厂: " + productTypeId);
        }
        Set<Long> wanted = new LinkedHashSet<>(equipmentIds == null ? List.of() : equipmentIds);
        wanted.remove(null);
        if (!wanted.isEmpty()) {
            Map<Long, FactoryEquipment> found = equipment.findByIdIn(wanted).stream()
                    .filter(e -> factoryId.equals(e.getFactoryId()))
                    .collect(Collectors.toMap(FactoryEquipment::getId, Function.identity()));
            List<Long> missing = wanted.stream().filter(id -> !found.containsKey(id)).toList();
            if (!missing.isEmpty()) {
                throw new BusinessException(404, "设备不存在或不属于本厂: " + missing);
            }
        }

        LocalDateTime now = LocalDateTime.now();
        List<ProductEquipmentRequirement> kept = new ArrayList<>();
        for (ProductEquipmentRequirement r : equipmentRequirements.findByFactoryIdAndProductTypeId(factoryId, productTypeId)) {
            if (wanted.remove(r.getEquipmentId())) {
                kept.add(r);
            } else {
                r.setDeletedAt(now);
                equipmentRequirements.saveAndFlush(r);
            }
        }
        for (Long id : wanted) {
            ProductEquipmentRequirement r = new ProductEquipmentRequirement();
            r.setFactoryId(factoryId);
            r.setProductTypeId(productTypeId);
            r.setEquipmentId(id);
            r.setSource(source);
            r.setActor(actor);
            kept.add(equipmentRequirements.saveAndFlush(r));
        }
        return kept;
    }
}
