package com.cretas.aims.service.quality.quarantine;

import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.factory.FactoryWarehouseDefault;
import com.cretas.aims.entity.factory.WarehouseDefaultPurpose;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.factory.FactoryWarehouseDefaultRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy.QuarantineMoveMode;
import com.cretas.aims.service.factory.WarehouseResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * QC-F4-QUARANTINE-WH-1202: 隔离仓设置的<b>唯一写入口</b> (Steve 12-02 定乙方案)。
 *
 * <ul>
 *   <li>哪个仓是隔离仓: 现有「仓库默认用途」{@code factory_warehouse_default} 的新用途
 *       {@link WarehouseDefaultPurpose#QUARANTINE_DEFAULT}, 每厂至多一行 (部分唯一索引)。仓库类型和它的约束都不改。</li>
 *   <li>扣着的成品怎么处理: {@code factory_thresholds} 键 {@link ThresholdKeys#QUALITY_HOLD_QUARANTINE_MOVE_MODE},
 *       写入只经 {@code FactoryThresholdValueWriter#upsert} (配置页与建厂 AI 同一个方法, 与 F1 开关一样), 本类只读它。</li>
 * </ul>
 * 指定隔离仓: 配置页 ({@code QualityHoldSettingsController}) 与建厂 AI 落库 ({@code FactoryBuildApplyService})
 * 都调 {@link #designateQuarantineWarehouse}。
 *
 * <p>指定别厂的仓库与指定不存在的仓库是<b>同一个</b> 404 (同码同文案), 不泄露别厂仓库是否存在。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuarantineSettingsService {

    public static final String CODE_WAREHOUSE_NOT_FOUND = "QUARANTINE_WAREHOUSE_NOT_FOUND";
    public static final String CODE_WAREHOUSE_INACTIVE = "QUARANTINE_WAREHOUSE_INACTIVE";
    public static final String FIELD_WAREHOUSE = "quarantineWarehouseId";
    public static final String FIELD_MODE = "quarantineMoveMode";

    private final FactoryWarehouseDefaultRepository defaults;
    private final FactoryWarehouseRepository warehouses;
    private final WarehouseResolver warehouseResolver;
    private final FactoryDisciplinePolicy policy;

    /** 指定本厂隔离仓 (已指定过就改指向)。 */
    @Transactional
    public FactoryWarehouseDefault designateQuarantineWarehouse(String factoryId, String warehouseId) {
        requireFactory(factoryId);
        if (warehouseId == null || warehouseId.isBlank()) {
            throw new BusinessException(400, "请选择一个仓库作为隔离仓")
                    .withCode("QUARANTINE_WAREHOUSE_REQUIRED")
                    .withHint("请从本厂仓库列表里选一个仓再保存")
                    .withHintTarget(FIELD_WAREHOUSE);
        }
        String id = warehouseId.trim();
        FactoryWarehouse target = warehouses.findByIdAndFactoryIdAndDeletedAtIsNull(id, factoryId)
                .orElseThrow(QuarantineSettingsService::warehouseNotFound);
        if (Boolean.FALSE.equals(target.getIsActive())) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.warehouseInactive",
                    "warehouse", target.getName()))
                    .withCode(CODE_WAREHOUSE_INACTIVE)
                    .withHint(ErrorMessages.text("quarantine.warehouseInactiveHint"))
                    .withHintTarget(FIELD_WAREHOUSE);
        }
        FactoryWarehouseDefault row = defaults
                .findByFactoryIdAndPurposeAndDeletedAtIsNull(factoryId, WarehouseDefaultPurpose.QUARANTINE_DEFAULT)
                .orElseGet(() -> {
                    FactoryWarehouseDefault fresh = new FactoryWarehouseDefault();
                    fresh.setFactoryId(factoryId);
                    fresh.setPurpose(WarehouseDefaultPurpose.QUARANTINE_DEFAULT);
                    return fresh;
                });
        row.setWarehouseId(target.getId());
        FactoryWarehouseDefault saved = defaults.saveAndFlush(row);
        log.info("隔离仓指定 factoryId={} warehouse={} ({})", factoryId, target.getId(), target.getCode());
        return saved;
    }

    /** 取消本厂隔离仓 (之后扣着的货一律不移库)。没指定过 = no-op。 */
    @Transactional
    public void clearQuarantineWarehouse(String factoryId) {
        requireFactory(factoryId);
        defaults.findByFactoryIdAndPurposeAndDeletedAtIsNull(factoryId, WarehouseDefaultPurpose.QUARANTINE_DEFAULT)
                .ifPresent(row -> {
                    row.setDeletedAt(LocalDateTime.now());
                    defaults.saveAndFlush(row);
                    log.info("隔离仓取消 factoryId={} warehouse={}", factoryId, row.getWarehouseId());
                });
    }

    /** 当前生效值 (读取与扣留判据同一处)。 */
    @Transactional(readOnly = true)
    public Map<String, Object> view(String factoryId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(FIELD_MODE, policy.quarantineMoveMode(factoryId).name());
        out.put("quarantineMoveModeOptions",
                Arrays.stream(QuarantineMoveMode.values()).map(Enum::name).toList());
        out.put("quarantineMoveModeDefault", FactoryDisciplinePolicy.DEFAULT_QUARANTINE_MOVE_MODE.name());
        Optional<String> designated = warehouseResolver.resolveQuarantineWarehouseId(factoryId);
        out.put(FIELD_WAREHOUSE, designated.orElse(null));
        out.put("quarantineWarehouseName", designated
                .flatMap(id -> warehouses.findByIdAndFactoryIdAndDeletedAtIsNull(id, factoryId))
                .map(FactoryWarehouse::getName).orElse(null));
        return out;
    }

    /**
     * 建厂 AI 用: 按仓库<b>编号或名字精确</b>认出本厂一个仓; 认不出或对上多个返回空 (⛔ 不猜)。
     */
    public Optional<FactoryWarehouse> findByCodeOrName(String factoryId, String codeOrName) {
        if (codeOrName == null || codeOrName.isBlank()) {
            return Optional.empty();
        }
        String text = codeOrName.trim();
        Optional<FactoryWarehouse> byCode = warehouses.findByFactoryIdAndCodeAndDeletedAtIsNull(factoryId, text);
        if (byCode.isPresent()) {
            return byCode;
        }
        List<FactoryWarehouse> byName = warehouses.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId).stream()
                .filter(w -> text.equals(w.getName() == null ? null : w.getName().trim()))
                .toList();
        return byName.size() == 1 ? Optional.of(byName.get(0)) : Optional.empty();
    }

    static BusinessException warehouseNotFound() {
        return new BusinessException(404, ErrorMessages.text("quarantine.warehouseNotFound"))
                .withCode(CODE_WAREHOUSE_NOT_FOUND)
                .withHint("请从本厂仓库列表里选择")
                .withHintTarget(FIELD_WAREHOUSE);
    }

    private static void requireFactory(String factoryId) {
        if (factoryId == null || factoryId.isBlank() || "*".equals(factoryId)) {
            throw new BusinessException(403, "隔离仓只能按工厂设置，不能改全局");
        }
    }
}
