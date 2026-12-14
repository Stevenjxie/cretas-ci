package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.inventory.InventoryLedgerDTO;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;

import java.io.OutputStream;
import java.time.LocalDate;
import java.util.List;

/**
 * SP11: 进销存台账查询服务.
 *
 * <p>提供按日期范围/物料类型的进销存聚合查询.
 * 金额字段通过 @PriceSensitive 对非财务角色自动遮蔽 (PriceFieldResponseAdvice 处理).
 *
 * <p>W8: 盘盈/盘损分列 — InventoryLedgerLineDTO 新增 stocktakeProfitQty / stocktakeLossQty
 * 分列展示, 同时提供 {@link com.cretas.aims.service.inventory.impl.InventoryLedgerServiceImpl#buildKingdeeMovementSummary}
 * 静态方法用于生成金蝶 per-movement 凭证摘要.
 */
public interface InventoryLedgerService {
    /** A missing previous snapshot is only expected while the material is still unquantifiable. */
    /** Includes deleted batches when checking whether a legacy snapshot can be used. */
    boolean hasCustomerOwnedHistory(String factoryId, String materialId, LocalDate endInclusive);

    boolean hasInvalidReversalLinks(String factoryId, String materialId, String warehouseId);


    /**
     * Controls whether a ledger read may use presentation-only fallbacks.
     * STRICT_REPAIR is reserved for immutable period-snapshot repair and must
     * fail closed when any source component cannot be read coherently.
     */
    enum LedgerReadMode {
        NORMAL,
        STRICT_REPAIR,
        /**
         * Same fail-closed source reads as {@link #STRICT_REPAIR}, with one difference:
         * a material that has no earlier period-close snapshot takes the ledger's own
         * no-snapshot opening (batch balances rolled back to the start date) instead of
         * being rejected. Reserved for regenerating the snapshots of a CLOSED period
         * whose previous period never had snapshots.
         */
        STRICT_NO_SNAPSHOT_OPENING;

        /** True for every mode that must not use presentation-only fallbacks. */
        public boolean isStrict() {
            return this != NORMAL;
        }
    }

    /**
     * 查询进销存台账.
     *
     * @param factoryId      工厂 ID
     * @param startDate      期间开始日 (inclusive)
     * @param endDate        期间结束日 (inclusive)
     * @param materialTypeId 可选: 按物料类型ID过滤; null = 全部
     * @return 每种物料一行的台账 DTO 列表
     */
    List<InventoryLedgerLineDTO> getLedger(String factoryId, LocalDate startDate,
                                           LocalDate endDate, String materialTypeId);

    List<InventoryLedgerLineDTO> getWarehouseLedger(String factoryId, LocalDate startDate,
                                                    LocalDate endDate, String materialTypeId, String warehouseId);

    /**
     * Read the ledger with an explicit fallback policy. Existing callers use
     * {@link #getLedger(String, LocalDate, LocalDate, String)} and retain the
     * normal presentation behavior.
     */
    default List<InventoryLedgerLineDTO> getLedger(String factoryId, LocalDate startDate,
                                                   LocalDate endDate, String materialTypeId,
                                                   LedgerReadMode mode) {
        if (mode != null && mode.isStrict()) {
            throw new IllegalStateException("Strict historical ledger reads require an explicit implementation");
        }
        return getLedger(factoryId, startDate, endDate, materialTypeId);
    }

    /**
     * P11: 查询进销存台账 — 按物料大类(原料/辅料/包材)筛选.
     *
     * <p>materialKind 对应 raw_material_types.category 字段中的大类标签.
     * 常用值: "原料" / "辅料" / "包材". null 或空串 = 全部.
     *
     * @param factoryId    工厂 ID
     * @param startDate    期间开始日 (inclusive)
     * @param endDate      期间结束日 (inclusive)
     * @param materialKind 可选: 按物料类别标签筛选 (对应 category 字段); null = 全部
     * @return 每种物料一行的台账 DTO 列表 (仅含该类别的物料)
     */
    List<InventoryLedgerLineDTO> getLedgerByKind(String factoryId, LocalDate startDate,
                                                  LocalDate endDate, String materialKind);

    /**
     * 导出进销存台账 xlsx (写入 out 流).
     *
     * <p>导出内容基于 {@link #getLedger} 的同源台账数据 (期初/入库/生产领用/销售出货/
     * 调拨进出/盘盈损/期末), <b>不是</b>凭证序时账. 修复审计 Tier0 #04 "货不对板":
     * 旧实现错调 VoucherExportService.exportSequentialLedger 导出凭证流水.
     *
     * <p>金额列 ({@code @PriceSensitive}) 仅在 {@code includePrices == true} 时写入;
     * 非财务角色 (无 procurement:price:view + finance:read_write) 导出的 xlsx 不含金额列,
     * 与 PriceFieldResponseAdvice 在 JSON 响应上的遮蔽行为对齐 (binary 流绕过 advice, 必须手动遮蔽).
     *
     * @param factoryId      工厂 ID
     * @param startDate      期间开始日 (inclusive)
     * @param endDate        期间结束日 (inclusive)
     * @param materialTypeId 可选: 按物料类型过滤; null = 全部
     * @param includePrices  是否写入金额列 (由调用方根据用户权限计算)
     * @param out            输出流 (xlsx binary)
     * @return 文件名 (含扩展名)
     */
    String exportInventoryLedger(String factoryId, LocalDate startDate, LocalDate endDate,
                                 String materialTypeId, boolean includePrices,
                                 OutputStream out) throws Exception;

    String exportInventoryLedger(String factoryId, LocalDate startDate, LocalDate endDate,
                                 String materialTypeId, boolean includePrices,
                                 OutputStream out, String warehouseId) throws Exception;

    /**
     * P11: 导出进销存台账 xlsx — 按物料大类筛选版本.
     *
     * @param materialKind 按物料类别标签过滤 (null = 全部)
     */
    String exportInventoryLedgerByKind(String factoryId, LocalDate startDate, LocalDate endDate,
                                       String materialKind, boolean includePrices,
                                       OutputStream out) throws Exception;
}
