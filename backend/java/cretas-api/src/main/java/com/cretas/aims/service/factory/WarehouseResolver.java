package com.cretas.aims.service.factory;

import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.factory.FactoryWarehouseDefault;
import com.cretas.aims.entity.factory.WarehouseCodes;
import com.cretas.aims.entity.factory.WarehouseDefaultPurpose;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.factory.FactoryWarehouseDefaultRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.Set;

/**
 * D1 双仓流转 — warehouse code → warehouse_id 解析器 (2026-05-10 spec, PR #309 A1=A).
 *
 * <p>把逻辑 code (WH-LOG / WH-WKS / WH-RD) 解析为 {@code factory_warehouses.id} (UUID)。
 * 调用方传 code 表达业务意图; 这里转成 FK id 写入 batch。
 *
 * <p>FactoryWarehouse seed by V20260411_03 保证每个 factory 都有 WH-LOG + WH-WKS seed,
 * 所以默认 lookup 不应该 miss; miss 时抛 BusinessException (defensive)。
 *
 * <p><b>可配置默认仓 (V20261027_30)</b>: {@link #resolveLogisticsId}/{@link #resolveWorkshopId}/
 * {@link #resolveRdId} 先查 {@link FactoryWarehouseDefault} 覆盖配置; 有有效配置 → 用配置的仓库,
 * 否则回退到硬编码 code 查询 (向后兼容: 未配置的工厂行为与现状 100% 一致)。悬空配置
 * (指向已软删/不存在的仓库) 也回退, 不报错。参见 {@code WarehouseResolverTest}。
 */
@Service
@RequiredArgsConstructor
public class WarehouseResolver {

    private static final Logger log = LoggerFactory.getLogger(WarehouseResolver.class);

    private final FactoryWarehouseRepository factoryWarehouseRepository;
    private final FactoryWarehouseDefaultRepository factoryWarehouseDefaultRepository;

    /**
     * 解析 warehouse code → warehouse_id (UUID)。
     *
     * @param factoryId 工厂 ID
     * @param code      warehouse code (WH-LOG / WH-WKS / 其他)
     * @return factory_warehouses.id (UUID)
     * @throws BusinessException 当 factory 缺少对应 code 的 warehouse seed (defensive — 应由 V20260411_03 seed 保证)
     */
    public String resolveId(String factoryId, String code) {
        return factoryWarehouseRepository
                .findByFactoryIdAndCodeAndDeletedAtIsNull(factoryId, code)
                .map(FactoryWarehouse::getId)
                .orElseThrow(() -> new BusinessException(409,
                        String.format("工厂 %s 还没有建「%s」仓库, 无法确定库存从哪个仓取", factoryId, code))
                        .withCode("WAREHOUSE_NOT_CONFIGURED")
                        .withHint("请在「仓储管理 → 仓储空间」里建好该仓库 (或在工厂配置里指定默认仓) 后重试")
                        .withHintTarget(code));
    }

    /**
     * warehouse_id → 仓库中文名 (「主仓」「生产仓」…), 供界面说清"料在哪个仓"。
     *
     * <p>诚实-null: 查不到 / 已软删 / 名字为空一律返回 null —— 调用方据此**不提**这个仓,
     * 而不是渲染出「(未知仓)另有 200 只」那种说了等于没说的提示。</p>
     */
    public String displayName(String factoryId, String warehouseId) {
        if (factoryId == null || warehouseId == null || warehouseId.isBlank()) {
            return null;
        }
        return factoryWarehouseRepository.findById(warehouseId)
                .filter(wh -> factoryId.equals(wh.getFactoryId()))
                .filter(wh -> wh.getDeletedAt() == null)
                .map(FactoryWarehouse::getName)
                .filter(name -> name != null && !name.isBlank())
                .orElse(null);
    }

    /** 物流仓 (WH-LOG) id — 销售出货、原料持久库存默认仓。有配置覆盖则优先用配置。 */
    public String resolveLogisticsId(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.LOGISTICS_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_LOG));
    }

    /** 车间仓 (WH-WKS) id — 报工消耗、生产成品默认仓。有配置覆盖则优先用配置。 */
    public String resolveWorkshopId(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.WORKSHOP_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_WKS));
    }

    /**
     * 一条销售行能从哪些仓发货 —— 预留、缺料、备货看板认的仓必须等于发货扣减认的仓
     * ({@code SalesServiceImpl.deductFinishedGoodsAmounts} / 发货批次推荐)：
     * 指定来源仓 → 只认该仓；未指定 → 本厂全部可售仓，排除研发库 {@link WarehouseCodes#WH_RD}。
     *
     * <p>指定的来源仓不存在时返回空集合（没有可发的货），⛔ 不退回全部仓。
     */
    public Set<String> salesShipmentWarehouseIds(String factoryId, String sourceWarehouseCode) {
        boolean explicitSource = sourceWarehouseCode != null && !sourceWarehouseCode.isBlank();
        return factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId).stream()
                .filter(warehouse -> explicitSource
                        ? sourceWarehouseCode.equals(warehouse.getCode())
                        : warehouse.getCode() != null && !WarehouseCodes.WH_RD.equals(warehouse.getCode()))
                .map(FactoryWarehouse::getId)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Finished-goods warehouse (WH-FG) id for saleable finished-goods receipts. */
    public String resolveFinishedGoodsId(String factoryId) {
        return resolveId(factoryId, WarehouseCodes.WH_FG);
    }

    /**
     * 成品仓 (WH-FG) 的仓库名 — 供「待确认入库」屏告诉仓管这批货该收进哪个仓。
     *
     * <p><b>与 {@link #resolveFinishedGoodsId} 共用同一个 code 权威</b>
     * ({@link WarehouseCodes#WH_FG})，所以「屏上显示的仓」与「确认入库时实际写进的仓」
     * 不可能漂成两个 —— 后者正是 {@code ProductionPlanServiceImpl.createFinishedGoodsForOutputLine}
     * 调 {@code resolveFinishedGoodsId} 落的那个仓。
     *
     * <p>诚实-null: 工厂没有 WH-FG seed / 已软删 / 名字为空 → 返回 {@code null}，
     * 与 {@link #displayName} 的约定一致。
     *
     * <p>⛔ 与 {@link #resolveFinishedGoodsId} 不同，<b>这里不抛异常</b>：这是只读展示路径，
     * 一个没配成品仓的工厂不该让整屏待办列表 500。调用方负责把 {@code null} 翻成用户看得懂的
     * 「未指定」文案，⛔ 不是渲染成空白或 null。
     */
    public String resolveFinishedGoodsName(String factoryId) {
        if (factoryId == null || factoryId.isBlank()) {
            return null;
        }
        return factoryWarehouseRepository
                .findByFactoryIdAndCodeAndDeletedAtIsNull(factoryId, WarehouseCodes.WH_FG)
                .map(FactoryWarehouse::getName)
                .filter(name -> name != null && !name.isBlank())
                .orElse(null);
    }

    /**
     * 研发/中试库 (WH-RD) id — 试制批次 (is_trial=true) 产出专属仓库。
     * SP10 §RD-1, V20261023_01 seed。有配置覆盖则优先用配置。
     */
    public String resolveRdId(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.RD_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_RD));
    }

    // ==================== 用途拆分 resolver (2026-07-02, warehouse-purpose-split Part A) ====================
    // resolveLogisticsId 原本被采购入库 / 销售出货 / 生产报工三个冲突语义共用 → 拆成独立 resolver +
    // 独立 config purpose。三者 fallback 全部 WH-LOG = 现状, 未配置零行为变化 (向后兼容)。

    /**
     * 采购入库默认仓 id — 采购收货物化 raw MaterialBatch 的落点。
     * 有 {@link WarehouseDefaultPurpose#PURCHASE_INBOUND_DEFAULT} 配置则优先用配置, 否则回退 WH-LOG
     * (与拆分前 resolveLogisticsId 行为一致)。
     */
    public String resolvePurchaseInboundWh(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.PURCHASE_INBOUND_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_LOG));
    }

    /**
     * 销售出货默认仓 id — 成品发货 FIFO / 可用批次默认来源仓 (per-row sourceWarehouseCode 为空时的默认)。
     * 有 {@link WarehouseDefaultPurpose#SALES_OUTBOUND_DEFAULT} 配置则优先用配置, 否则回退 WH-LOG
     * (与拆分前 resolveLogisticsId 行为一致)。
     */
    public String resolveSalesOutboundWh(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.SALES_OUTBOUND_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_LOG));
    }

    /**
     * 生产领料/报工原料默认仓 id — 逐道报工消耗 raw 的来源仓。
     * 有 {@link WarehouseDefaultPurpose#PRODUCTION_RAW_DEFAULT} 配置则优先用配置, 否则回退 WH-LOG
     * (与拆分前 resolveLogisticsId 行为一致)。
     */
    public String resolveProductionRawWh(String factoryId) {
        return resolveConfiguredWarehouseId(factoryId, WarehouseDefaultPurpose.PRODUCTION_RAW_DEFAULT)
                .orElseGet(() -> resolveId(factoryId, WarehouseCodes.WH_LOG));
    }

    /**
     * 不论怎么配置都不算生产领料来源的仓类型: 质检仓 / 退货仓 / 报废仓 / 成品仓 / 研发仓。
     * 默认仓配置可以指向任何仓 (比如把采购入库默认仓配成待检仓), 这几类里的货不能拿去开工。
     */
    private static final Set<FactoryWarehouse.WarehouseType> NEVER_PICKABLE = EnumSet.of(
            FactoryWarehouse.WarehouseType.QC, FactoryWarehouse.WarehouseType.RETURNS,
            FactoryWarehouse.WarehouseType.SCRAP, FactoryWarehouse.WarehouseType.FINISHED,
            FactoryWarehouse.WarehouseType.RD);

    /**
     * 生产能领到料的仓 — 缺料核对 / 插单影响 / 就绪复检 / AI 展开算「可用库存」的范围 (只读口径),
     * 车间仓排第一 (先用车间余料)。⛔ 不用于扣料: 完工自动扣料仍只看车间仓 + 物流仓
     * ({@code BomExpansionService#checkMaterialAvailability})。
     *
     * <p>口径与生产领料同一个权威, ⛔ 不另列一份「可领料」类型清单: 车间默认仓、生产领料默认仓、采购入库默认仓
     * (领料单的来源仓就是它, 见 {@code FactoryMaterialRequisitionServiceImpl}), 本厂所有被
     * {@link #isRawOrLogisticsWarehouse} / {@link #isWorkshopWarehouse} 认作可报工取料的仓, 以及线边仓。
     * 停用的仓、以及 {@link #NEVER_PICKABLE} 类型的仓 (即使被配成默认仓) 一律不算。
     * 采购默认收进原料仓 (WH-RAW) 的工厂, 到货因此直接抵缺口, 不必先调拨到物流仓。
     */
    public List<String> productionPickingWarehouseIds(String factoryId) {
        Map<String, FactoryWarehouse> live = new LinkedHashMap<>();
        for (FactoryWarehouse wh : factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId)) {
            live.put(wh.getId(), wh);
        }
        Set<String> ids = new LinkedHashSet<>();
        ids.add(resolveWorkshopId(factoryId));
        ids.add(resolveProductionRawWh(factoryId));
        ids.add(resolvePurchaseInboundWh(factoryId));
        for (FactoryWarehouse wh : live.values()) {
            if (wh.getType() == FactoryWarehouse.WarehouseType.LINESIDE
                    || isRawOrLogisticsWarehouse(factoryId, wh.getId()) || isWorkshopWarehouse(factoryId, wh.getId())) {
                ids.add(wh.getId());
            }
        }
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            FactoryWarehouse wh = id == null ? null : live.get(id);
            if (wh != null && !Boolean.FALSE.equals(wh.getIsActive()) && !NEVER_PICKABLE.contains(wh.getType())) {
                out.add(id);
            }
        }
        return out;
    }

    /**
     * 判断某仓库是否为原料仓 (RAW) 或物流仓 (LOGISTICS) 类型 — 生产报工原料来源仓校验用。
     *
     * <p>{@code ProcessSheetServiceImpl.ensureRawMaterialWarehouse} 对齐文案「原料仓/物流仓」: 除了
     * 配置的生产领料默认仓 ({@link #resolveProductionRawWh}) 外, 任何 RAW / LOGISTICS 类型的<b>有效
     * (未软删、同工厂)</b> 仓库也允许作为报工原料来源。
     *
     * <p>诚实-null: {@code warehouseId} 为 null/blank 或指向已删除/跨工厂仓库 → 返回 {@code false}
     * (调用方据此 loud-fail, 不静默放行)。
     *
     * @return true 当且仅当 warehouseId 指向本工厂未软删的 RAW/LOGISTICS 类型仓库。
     */
    public boolean isRawOrLogisticsWarehouse(String factoryId, String warehouseId) {
        if (warehouseId == null || warehouseId.isBlank()) {
            return false;
        }
        return factoryWarehouseRepository
                .findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, factoryId)
                .map(FactoryWarehouse::getType)
                .filter(type -> type == FactoryWarehouse.WarehouseType.RAW
                        || type == FactoryWarehouse.WarehouseType.LOGISTICS)
                .isPresent();
    }

    /**
     * 判断某仓库是否为生产/车间仓 (WORKSHOP) 类型 — 生产报工原料来源仓校验用 (2026-07-03)。
     *
     * <p>生产领料把原料从原料仓迁到生产仓 (WH-WKS) 后, 报工从生产仓消耗是合法料流。因此
     * {@code ProcessSheetServiceImpl.ensureRawMaterialWarehouse} 在 Part B Gate 关闭 (宽松) 时,
     * 除 RAW/LOGISTICS 外也放行 WORKSHOP 类型仓库的批次。
     *
     * <p>诚实-null: warehouseId 为 null/blank 或指向已删除/跨工厂仓库 → 返回 {@code false}。
     */
    public boolean isWorkshopWarehouse(String factoryId, String warehouseId) {
        if (warehouseId == null || warehouseId.isBlank()) {
            return false;
        }
        return factoryWarehouseRepository
                .findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, factoryId)
                .map(FactoryWarehouse::getType)
                .filter(type -> type == FactoryWarehouse.WarehouseType.WORKSHOP)
                .isPresent();
    }

    /**
     * 本厂指定的隔离仓 id (QC-F4-QUARANTINE-WH-1202)。⛔ <b>不回退</b>: 没指定 / 指向已删、已停用、别厂的仓 → empty,
     * 调用方按「未设置隔离仓，未移库」处理, 绝不替工厂挑一个仓。
     */
    public Optional<String> resolveQuarantineWarehouseId(String factoryId) {
        return factoryWarehouseDefaultRepository
                .findByFactoryIdAndPurposeAndDeletedAtIsNull(factoryId, WarehouseDefaultPurpose.QUARANTINE_DEFAULT)
                .map(FactoryWarehouseDefault::getWarehouseId)
                .filter(warehouseId -> factoryWarehouseRepository
                        .findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, factoryId)
                        .filter(w -> !Boolean.FALSE.equals(w.getIsActive()))
                        .isPresent());
    }

    /**
     * 查 {@link FactoryWarehouseDefault} 覆盖配置, 并校验它仍指向同工厂有效 (未软删) 的
     * factory_warehouses 记录。
     *
     * @return 配置的 warehouse_id (若存在且有效); 否则 {@link Optional#empty()} → 调用方回退硬编码 code。
     */
    private Optional<String> resolveConfiguredWarehouseId(String factoryId, WarehouseDefaultPurpose purpose) {
        return factoryWarehouseDefaultRepository
                .findByFactoryIdAndPurposeAndDeletedAtIsNull(factoryId, purpose)
                .map(FactoryWarehouseDefault::getWarehouseId)
                .filter(warehouseId -> {
                    boolean live = factoryWarehouseRepository
                            .findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, factoryId)
                            .isPresent();
                    if (!live) {
                        // 悬空配置: 指向已软删/不存在/跨工厂的仓库 → 回退硬编码, 不报错。
                        log.warn("Factory [{}] purpose [{}] 默认仓配置指向失效仓库 [{}] — 回退硬编码默认仓",
                                factoryId, purpose, warehouseId);
                    }
                    return live;
                });
    }
}
