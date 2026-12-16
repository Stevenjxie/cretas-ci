package com.cretas.aims.service;

import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.ConvertToFrozenRequest;
import com.cretas.aims.dto.material.UndoFrozenRequest;
import com.cretas.aims.dto.material.CreateMaterialBatchRequest;
import com.cretas.aims.dto.material.UpdateMaterialBatchRequest;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialStockSummaryDTO;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
/**
 * 原材料批次服务接口
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
public interface MaterialBatchService {

    enum PreviewOperation { RESERVE, RELEASE, CONSUME, ADJUST, UPDATE }

    Map<String, Object> previewChange(String factoryId, String batchId, PreviewOperation operation,
            BigDecimal quantity, String planId, Long actor, String reason, UpdateMaterialBatchRequest update);
    /**
     * 创建原材料批次（入库）
     */
    MaterialBatchDTO createMaterialBatch(String factoryId, CreateMaterialBatchRequest request, Long userId);
     /**
     * 更新原材料批次 (无角色守卫重载 — 内部/AI-tool 调用路径, 写操作另由 W0 WriteGuard 把关).
      */
    MaterialBatchDTO updateMaterialBatch(String factoryId, String batchId, UpdateMaterialBatchRequest request);
     /**
     * 更新原材料批次 (角色守卫重载 — HTTP 入口路径).
     *
     * <p>W4 红线 (张权 F006 仓管员): 纯操作员 (warehouse_worker / operator) 无库存自主权,
     * 不能经 PUT 修改入库量 (receiptQuantity)、单价、重量、总价值 等影响台账/出成率分母/成本的字段。
     * 这类库存量变更必须走盘点 (Stocktake) / 调整 (MaterialBatchAdjustment) 审批流。
     * 非库存字段 (storageLocation/notes/expireDate/qualityCertificate 等) 仓管可改。
     *
     * <p>默认实现忽略 callerRole 委托无守卫重载 (向后兼容现有 implementors/测试桩);
     * 生产 {@code MaterialBatchServiceImpl} override 本方法落地角色守卫。
     *
     * @param callerRole 调用者角色码 (小写, 见 FactoryUserRole)。null = 跳过角色守卫 (内部调用)。
      */
    default MaterialBatchDTO updateMaterialBatch(String factoryId, String batchId,
                                                 UpdateMaterialBatchRequest request, String callerRole) {
        return updateMaterialBatch(factoryId, batchId, request);
    }
     /**
     * 删除原材料批次 (无角色守卫重载 — 内部/AI-tool 调用路径).
      */
    void deleteMaterialBatch(String factoryId, String batchId);
     /**
     * 删除原材料批次 (角色守卫重载 — HTTP 入口路径).
     *
     * <p>W4 红线: 删除批次 = 无单据移除库存。纯操作员不可直接删, 需管理员 (factory_super_admin /
     * warehouse_manager / 平台管理员)。误录入批次的删除走管理员路径。
     *
     * <p>默认实现忽略 callerRole 委托无守卫重载; 生产 impl override 落地角色守卫。
     *
     * @param callerRole 调用者角色码 (小写)。null = 跳过角色守卫 (内部调用)。
      */
    default void deleteMaterialBatch(String factoryId, String batchId, String callerRole) {
        deleteMaterialBatch(factoryId, batchId);
    }
     /**
     * 获取原材料批次详情
      */
    MaterialBatchDTO getMaterialBatchById(String factoryId, String batchId);
     /**
     * 获取原材料批次列表（分页）
      */
    PageResponse<MaterialBatchDTO> getMaterialBatchList(String factoryId, PageRequest pageRequest);

    /**
     * 同上, 另加原料类型 / 入库日期范围筛选; 所有条件都在数据库里、分页之前生效,
     * 返回的总数是满足全部条件的真实条数。
     */
    PageResponse<MaterialBatchDTO> getMaterialBatchList(String factoryId, PageRequest pageRequest,
                                                        com.cretas.aims.dto.material.MaterialBatchListFilter filter);
     /**
     * 根据状态获取批次
      */
    List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status);

    /**
     * 按状态获取批次，可选 BOM 过滤 (防呆: 操作员只看产品所需原料).
     *
     * <p>当 {@code productTypeId} 非空时，查找该产品的 ACTIVE BOM 的 material_type_id 集合，
     * 仅返回那些原料类型的批次。
     *
     * <p><b>FALLBACK 铁律</b>: 若产品无 ACTIVE BOM 或 BOM 无明细行，
     * 回退返回全部 AVAILABLE 批次 (与无 productTypeId 行为一致)，绝不返回空列表阻断操作员。
     *
     * @param factoryId     工厂 ID
     * @param status        批次状态
     * @param productTypeId 产品类型 ID (可选, null = 不过滤)
     */
    List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status,
                                                      String productTypeId);

    default List<MaterialBatchDTO> getMaterialBatchesByStatus(String factoryId, MaterialBatchStatus status,
                                                              String productTypeId, String warehouseId) {
        return getMaterialBatchesByStatus(factoryId, status, productTypeId);
    }

     /**
     * 获取在制品 (WIP) 批次列表 — 状态 = PRODUCING_RESERVED, 当前工厂.
     * Sprint 4 Wave 2 M-WIP-1: 关联到进行中的生产批次的物料批次。
      */
    List<MaterialBatchDTO> getWipBatches(String factoryId);
     /**
     * 获取全部工厂的在制品 (WIP) 批次列表 — admin scope, 跨工厂.
     * Sprint 4 Wave 2 M-WIP-1: 平台超管 / 系统管理员的全局 WIP 视图。
      */
    List<MaterialBatchDTO> getAllWipBatches();
     /**
     * 获取可用批次（FIFO）
      */
    List<MaterialBatchDTO> getAvailableBatchesFIFO(String factoryId, String materialTypeId);
     /**
     * 获取即将过期的批次
      */
    List<MaterialBatchDTO> getExpiringBatches(String factoryId, Integer warningDays);
     /**
     * 获取已过期的批次
      */
    List<MaterialBatchDTO> getExpiredBatches(String factoryId);
     /**
     * 根据供应商获取批次
      */
    List<MaterialBatchDTO> getMaterialBatchesBySupplier(String factoryId, String supplierId);
     /**
     * 按 delta 调整批次数量 (newQuantity = current + adjustmentQuantity).
     *
     * <p>R5 audit §3 BUG#2 (T-R5-4, 2026-05-12): renamed from {@code adjustBatchQuantity}
     * to make the delta semantic explicit at the API boundary. Callers wanting
     * to <em>set</em> a batch to an absolute quantity must use the 5-arg
     * {@link #adjustBatchQuantity(String, String, BigDecimal, String, Long)}
     * overload (ABSOLUTE math).
      */
    MaterialBatchDTO applyBatchQuantityDelta(String factoryId, String batchId, BigDecimal adjustmentQuantity, String reason);
     /**
     * 标记批次过期
      */
    void markBatchAsExpired(String factoryId, String batchId);
     /**
     * 标记批次用完
      */
    void markBatchAsUsedUp(String factoryId, String batchId);
     /**
     * 预留批次数量
      */
    void reserveBatchQuantity(String factoryId, String batchId, BigDecimal quantity);
     /**
     * 释放预留数量
      */
    void releaseBatchQuantity(String factoryId, String batchId, BigDecimal quantity);
     /**
     * 使用批次数量
      */
    void useBatchQuantity(String factoryId, String batchId, BigDecimal quantity);
     /**
     * 计算库存总值
      */
    BigDecimal calculateInventoryValue(String factoryId);
     /**
     * 按原材料类型统计库存
      */
    Map<String, BigDecimal> getInventoryByMaterialType(String factoryId);
     /**
     * 获取低库存预警
      */
    List<Map<String, Object>> getLowStockWarnings(String factoryId);

    LowStockAssessment assessLowStock(String factoryId, String materialCategory);

    record LowStockAssessment(int visibleMaterialCount, List<Map<String, Object>> warnings,
                              List<UnconfiguredMaterial> missingThresholds) {}

    record UnconfiguredMaterial(String materialTypeId, String materialName) {}
     /**
     * 🟢 PURE DISPLAY (fool-proof-design Rule 1, 2026-07-05): 批量查未小结报工消耗量,
     * 供 报损/调拨 等前端弹窗预先算出「货架实物」= availableQuantity − 未小结消耗, 让仓管员在
     * 报损/调拨前就看到真实可动用量 (而不是账面未扣的 stale-high availableQuantity)。
     * 与 FactoryStocktakeServiceImpl#loadUnsettledByBatch 同一 SQL / 同一门控口径, 无待扣的批次
     * 不在返回 map 中 (调用方按 0 处理)。⛔ 只读, 不改任何库存/gate。
     * default 空 map 实现 (honest-null fallback): 其它测试用 stub 实现无需跟着改, 缺失时调用方
     * 按 0 处理, 只是不显示提示, 不影响任何既有行为。
      */
    default Map<String, BigDecimal> getUnsettledConsumptionByBatchIds(String factoryId, List<String> batchIds) {
        return new java.util.HashMap<>();
    }
     /**
     * 导出库存报表 (Excel).
     *
     * @deprecated callers must pass {@code maskPrice} explicitly (RBAC). Defaults to admin (no mask).
     *             Kept for binary-compat with existing internal callers.
      */
    @Deprecated
    default byte[] exportInventoryReport(String factoryId) {
        return exportInventoryReport(factoryId, null, null, false);
    }
     /**
     * 获取批次使用记录
      */
    List<Map<String, Object>> getBatchUsageHistory(String factoryId, String batchId);
     /**
     * 检查批次号是否存在
      */
    boolean checkBatchNumberExists(String batchNumber);
     /**
     * 自动检查并更新过期批次
      */
    void autoCheckAndUpdateExpiredBatches();
     /**
     * 导出库存报表（带日期范围）.
     *
     * @deprecated callers must pass {@code maskPrice} explicitly (RBAC). Defaults to admin (no mask).
      */
    @Deprecated
    default byte[] exportInventoryReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        return exportInventoryReport(factoryId, startDate, endDate, false);
    }

    /**
     * 导出库存报表 (Excel) with RBAC price-mask flag.
     *
     * <p>RBAC defense-in-depth (PR P0-C sweep, 2026-05-12): {@code maskPrice}=true 时
     * 采购单价 / 库存价值 列以 "—" 占位, 通过 {@link com.cretas.aims.dto.material.MaterialBatchMaskedExportDTO}
     * 渲染.
     *
     * @param factoryId  工厂 ID
     * @param startDate  起始日期 (可选, null = 不限)
     * @param endDate    结束日期 (可选, null = 不限)
     * @param maskPrice  {@code true} → 采购单价 / 库存价值 显示 "—"; {@code false} → 真实数值
     */
    byte[] exportInventoryReport(String factoryId, LocalDate startDate, LocalDate endDate, boolean maskPrice);
     /**
     * 按材料类型获取批次
      */
    List<MaterialBatchDTO> getMaterialBatchesByType(String factoryId, String materialTypeId);
     /**
     * 获取FIFO批次（先进先出）
      */
    List<MaterialBatchDTO> getFIFOBatches(String factoryId, String materialTypeId, BigDecimal requiredQuantity);

    /**
     * 获取FEFO批次（先到期先出，食品行业合规）
     */
    List<MaterialBatchDTO> getFEFOBatches(String factoryId, String materialTypeId, BigDecimal requiredQuantity);

     /**
     * 使用批次材料
     *
     * @param operatorId 操作人用户ID, 写入 MaterialConsumption.recordedBy (NOT NULL + FK users)。
      */
    MaterialBatchDTO useBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId, Long operatorId);

    /**
     * 使用批次材料, 并把领料备注写进 {@code MaterialConsumption.notes}。
     *
     * <p>🔴 2026-08-13: {@code UseMaterialBatchRequest} 一直公布 {@code purpose}/{@code notes}
     * 两个字段, 但 controller 从不透传, 实现也从不 set —— 生产库 39 条消耗记录
     * {@code notes} 全为空。这里加 default 重载而不是改原签名, 是为了不破坏既有实现方
     * (仓内另有 8 处测试桩实现本接口); 真实现覆写本方法, 5 参版委派过来。
      */
    default MaterialBatchDTO useBatchMaterial(String factoryId, String batchId, BigDecimal quantity,
                                              String productionPlanId, Long operatorId, String notes) {
        return useBatchMaterial(factoryId, batchId, quantity, productionPlanId, operatorId);
    }

    /**
     * AI 出库工具专用的数据范围检查 (#1606 审查 L8): 当前账号的数据范围 (只能看自己 / 本部门 …) 里没有这批料就拒绝。
     *
     * <p>⚠️ 不能复用 {@code DataScopeResolver.requireRecordAccess}: 它只在路由被拦截器标成
     * {@code material_batches} 资源时才判, AI 对话的路由不是, 那道检查在 AI 路径上从来没生效过。
     * 这里按调用身份直接判: HTTP 请求里的身份, 或 AI 异步线程上绑定的可信身份; 两者都没有就拒绝 (fail-closed)。
     * 默认实现拒绝, 只有真实现覆写 —— 测试桩没实现时不会被当成放行。
     */
    default void assertToolRecordAccess(String factoryId, String batchId) {
        throw new com.cretas.aims.exception.BusinessException(503, "数据范围检查未实现，访问已停止");
    }
     /**
     * 设置批次数量到绝对值 (newQuantity = param, NOT current + param).
     *
     * <p>R5 audit §3 BUG#2 (T-R5-4, 2026-05-12): this is the ABSOLUTE overload —
     * the param is the desired post-update quantity, not a delta. For delta math
     * (e.g. "consume 3 kg" / "add 5 kg" / "clear via -current"), call
     * {@link #applyBatchQuantityDelta(String, String, BigDecimal, String)}.
      */
    MaterialBatchDTO adjustBatchQuantity(String factoryId, String batchId, BigDecimal newQuantity, String reason, Long adjustedBy);

    /**
     * 更正批次入库日期 —— 唯一能改 {@code receiptDate} 的正路，<b>必留痕</b>。
     *
     * <p>2026-08-20 owner 裁定「入库日期也要管」。PUT 那条路本轮起会 403，而
     * {@code adjustBatchQuantity} 的语义白纸黑字是「调整批次数量」、盘点 apply 写的也只是
     * 数量差异 —— 三条既有路径没有一条能改日期。⇒ 锁与正路同一次落地，避免造死路。
     *
     * <p>本方法会写一行 {@code MaterialBatchDateCorrection}（含 oldValue / newValue / reason /
     * 操作人 / 当时角色）。⛔ 留痕失败就不许改：审计行与批次在同一个事务里，写不进去整笔回滚。
     *
     * <p>权限：与<b>盘点审批</b>同级（{@code finance_manager / factory_super_admin /
     * platform_admin}）。理由见实现类的 {@code RECEIPT_DATE_CORRECTION_ROLES} 注释 ——
     * 本动作是单步生效、没有审批环节，所以门槛要放在「让它生效」的那一档，
     * ⛔ 不是「发起盘点」那一档（那一档任何仓管都能进，本轮要挡的正是那个）。
     *
     * <p>⚠️ 这里是 {@code default throw} 而不是抽象方法：本接口在测试里另有桩实现
     * （{@code InventoryPostingIntegrityTest.StatefulMaterialBatchService}），加抽象方法会让它
     * 编不过。抛异常而不是返回 null —— 桩若被误用于这条路径，要当场炸，不能静默不留痕。
     *
     * @param newReceiptDate 更正后的入库日期 (必填)
     * @param reason         更正原因 (必填，写入审计台账)
     * @param operatorId     操作人 userId
     * @param callerRole     JWT 角色码；⛔ null 一律拒绝（本方法没有内部调用方）
     */
    default MaterialBatchDTO correctReceiptDate(String factoryId, String batchId, LocalDate newReceiptDate,
                                                 String reason, Long operatorId, String callerRole) {
        throw new UnsupportedOperationException(
                "correctReceiptDate 未实现 —— 这条路径必须留痕, 不允许桩实现静默放行");
    }

    /** 更正批次估值；必须写新旧单价、原因、操作人和当时角色的审计台账。 */
    default MaterialBatchDTO correctUnitPrice(String factoryId, String batchId, BigDecimal newUnitPrice,
                                              String reason, Long operatorId, String callerRole) {
        throw new UnsupportedOperationException(
                "correctUnitPrice 未实现 —— 这条路径必须留痕, 不允许桩实现静默放行");
    }

    /**
     * 解除批次与来源个体的挂载 (#1844 终审 L-d)。
     *
     * <p>编辑批次 (PUT) 里 {@code sourceIndividualId} 的 null = 不改、空白 = 400, 这一语义不动;
     * 解除走这条独立入口: 原因必填 (≤255), 带 factoryId 与数据范围校验, 同一事务写操作日志
     * (old/new 值 + 原因), 日志写不进去就一起回滚。
     */
    default MaterialBatchDTO unlinkSourceIndividual(String factoryId, String batchId, String reason,
                                                    Long operatorId, String callerRole) {
        throw new UnsupportedOperationException(
                "unlinkSourceIndividual 未实现 —— 这条路径必须留痕, 不允许桩实现静默放行");
    }

     /**
     * 更新批次状态 (仓库页 / AI 手动改状态)。
     *
     * <p>纪律排查 A3: 改动构成放行 (不可投产 → 可投产) 时按本厂放行规则判 (默认只能质检放行),
     * 放行成功必写放行台账。故意没有不带 {@code change} 的重载 —— 新入口必须说清是谁、为什么改。
     */
    MaterialBatchDTO updateBatchStatus(String factoryId, String batchId, MaterialBatchStatus status,
                                       com.cretas.aims.service.discipline.MaterialBatchReleaseGuard.ManualChange change);
     /**
     * 预留批次材料
      */
    void reserveBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId);
     /**
     * 释放预留材料
      */
    void releaseBatchReservation(String factoryId, String batchId, BigDecimal quantity, String productionPlanId);
     /**
     * 消耗批次材料（从预留中扣减）
     *
     * @param operatorId 操作人用户ID, 写入 MaterialConsumption.recordedBy (NOT NULL + FK users)。
      */
    void consumeBatchMaterial(String factoryId, String batchId, BigDecimal quantity, String productionPlanId, Long operatorId);

    /**
     * 消耗批次材料, 并把备注写进 {@code MaterialConsumption.notes}。理由同
     * {@link #useBatchMaterial(String, String, BigDecimal, String, Long, String)}。
      */
    default void consumeBatchMaterial(String factoryId, String batchId, BigDecimal quantity,
                                      String productionPlanId, Long operatorId, String notes) {
        consumeBatchMaterial(factoryId, batchId, quantity, productionPlanId, operatorId);
    }
     /**
     * 获取库存统计
      */
    Map<String, Object> getInventoryStatistics(String factoryId);
     /**
     * 获取库存价值
      */
    BigDecimal getInventoryValuation(String factoryId);
     /**
     * 工厂级原料总库存汇总 (按物料聚合, 跨所有仓库) — F006 六膳门 "总库存查询" 页。
     *
     * <p>每个原料类型一行: 把该物料在所有仓库的所有在库批次的当前剩余量 / 价值 汇总。
     * 仅统计在库批次 (status NOT IN DEPLETED/USED_UP/EXPIRED/SCRAPPED/DEFECTIVE 且剩余量 &gt; 0)。
     * avgUnitPrice = totalValue/totalQuantity (除零保护 → null)。无数据返回空列表。</p>
      */
    List<MaterialStockSummaryDTO> listStockSummary(String factoryId);
     /**
     * 处理过期批次
      */
    int handleExpiredBatches(String factoryId);

    /**
     * 转冻品
     * 将原材料批次从鲜品转换为冻品状态
     *
     * @param factoryId 工厂ID
     * @param batchId 批次ID
     * @param request 转换请求参数
     * @return 转换后的批次信息
     * @since 2025-11-20
     */
    MaterialBatchDTO convertToFrozen(String factoryId, String batchId, ConvertToFrozenRequest request);

    /**
     * 撤销转冻品操作
     *
     * 业务规则：
     * 1. 批次当前状态必须是FROZEN
     * 2. 转换时间必须在10分钟内
     * 3. 操作人必须是原转换操作人或管理员
     *
     * @param factoryId 工厂ID
     * @param batchId 批次ID
     * @param request 撤销请求参数
     * @return 撤销后的批次信息
     * @since 2025-11-20
     */
    MaterialBatchDTO undoFrozen(String factoryId, String batchId, UndoFrozenRequest request);

    /**
     * 重算并更新某原料类型的移动平均价
     *
     * 公式: newAvg = (existingQty × currentAvg + receiptQty × receiptPrice) / (existingQty + receiptQty)
     *
     * 入库链路若不走 createMaterialBatch (例如 PurchaseService.confirmReceive 直接 new MaterialBatch),
     * 必须显式调用本方法, 否则三价对比的"移动均价"列将永远为 null。
     *
     * @param materialTypeId 原料类型ID
     * @param receiptQty 本次入库数量
     * @param receiptPrice 本次入库单价
     * @param newBatchId 本次新建的批次ID, 用于在汇总现有量时把自己排除
     */
    void recalculateMovingAvgPrice(String materialTypeId, BigDecimal receiptQty,
                                   BigDecimal receiptPrice, String newBatchId);
}
