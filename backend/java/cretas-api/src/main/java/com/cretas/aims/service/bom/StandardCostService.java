package com.cretas.aims.service.bom;

import lombok.Builder;
import lombok.Value;

import java.math.BigDecimal;
import java.time.YearMonth;

/**
 * 六扇门 D1: 同口径「标准成本」解析服务.
 *
 * <p><b>背景 (假阳性超支报警根因)</b>: BOM 配方按客户口径只含 料/辅料/包材, 不含人工
 * ({@code BomRecipe.totalCost} 实为纯料, 因 {@code totalLaborCost}/{@code totalOverheadCost}
 * 全库 0 调用)。而"实际成本" ({@code SalesOrderItem.costUnitPrice} /
 * {@code ProductionCostUpdatedEvent.actualUnitCost}) 来自报工 rollup = 料 + 实际人工 + 实际制费。
 * 用 <b>纯料标准</b> 去比 <b>含人工实际</b> → 每个产品方差系统性虚高 → 误报超支。
 *
 * <p><b>客户原话 (转录 [36:48-37:09])</b>: "我一定要当时报价的一盒对应的实际 SKU 的实际人工,
 * 报价两个人工和实际天差大小" → 标准侧必须含人工才能跟含人工的实际同口径比。
 *
 * <p><b>口径定义</b> (转录 [14:46-16:23] 一致):
 * <ul>
 *   <li>料成本 = {@code BomRecipe.totalMaterialCost} (BOM 配方料 only, 客户: "原料成本定死")</li>
 *   <li>标准人工 = 研发线下评估手填的预估人工 {@code QuotationTask.laborPerKg} (元/kg成品),
 *       按 {@code BomRecipe.outputQuantityPerUnit} 折算到每单位成品</li>
 *   <li>标准制费 (B520, Steve 2026-12-11) = 该月工厂启用的 FIXED 制费配置合计 ÷ 该月工厂实际完工成品数量
 *       (只数与本产品同单位的完工); 该月无完工 → null + {@link OverheadStatus#NO_COMPLETIONS}, 不默认 0。
 *       <b>制费单列, 不进 totalUnitCost</b>: 实际成本里没有按配置分摊的制费, 把它加进对比用的标准会让
 *       超支报警系统性变弱 (B520 评审 H1)。含制费的合计另见 {@code totalUnitCostWithOverhead}, 仅供展示。</li>
 * </ul>
 *
 * <p><b>⛔ 不改 BOM 配方本身</b>: 此服务只在 <b>对比/变体组装层</b> 补全标准人工, 不把人工写回
 * {@code BomRecipe} (转录 [107:29-33] "BOM 不需要人工的价格")。
 *
 * <p><b>诚实 null (红线)</b>: 某产品无研发预估人工 → 标准侧 {@code laborUnitCost} = null,
 * 整体 {@code totalUnitCost} 标缺 (不默认 0, 不静默只用料 — 那正是被修复的 bug)。
 * 超支报警在标准侧不完整时不误报 (caller 跳过)。
 */
public interface StandardCostService {

    /**
     * 解析产品的同口径标准单位成本 (料 + 标准人工; 标准制费单列).
     *
     * <p>没有期间入参: 制费按 Asia/Shanghai <b>上一个已结束的自然月</b>分摊 (整月制费 ÷ 整月完工,
     * 月内不随日期变动), 所用月份与口径写在 {@link StandardUnitCost#getOverheadMonth()} /
     * {@link StandardUnitCost#getOverheadMonthBasis()} / {@link StandardUnitCost#getOverheadHint()} 里。
     *
     * <p><b>缺配置 vs 查询失败</b>:
     * <ul>
     *   <li>正常缺配置 (无 ACTIVE BOM / 无研发报价任务 / laborPerKg 未填) → 对应字段诚实 null,
     *       返回结果对象, 永不返回 null 对象</li>
     *   <li>查询失败 (数据库异常) → <b>向上抛运行时异常</b> (fail-closed).
     *       临时故障不能伪装成"产品没有配置"导致超支报警静默漏报。</li>
     * </ul>
     *
     * <p>返回对象本身永不 null (有结果时)。
     *
     * @param factoryId     工厂 ID
     * @param productTypeId 产品类型 ID
     * @return 标准单位成本拆分 (各组分诚实 null), 永不返回 null 对象本身
     * @throws RuntimeException 底层仓储查询失败时 (DB 异常等) — 由 caller 的外层 catch 记录 ERROR
     */
    StandardUnitCost resolveStandardUnitCost(String factoryId, String productTypeId);

    /**
     * 同 {@link #resolveStandardUnitCost(String, String)}, 但由调用方指定制费分摊月份.
     *
     * <p>调用方给了期间就用该期间所在月 ({@link OverheadMonthBasis#REQUESTED});
     * 两参版本没有期间入参, 取上一个已结束月 ({@link OverheadMonthBasis#LAST_CLOSED_MONTH})。
     *
     * @param overheadMonth 制费分摊月份 (分子: 该月固定制费合计; 分母: 该月完工成品数量)
     */
    StandardUnitCost resolveStandardUnitCost(String factoryId, String productTypeId, YearMonth overheadMonth);

    /** 制费分摊月份是怎么定的. */
    enum OverheadMonthBasis {
        /** 调用方给了期间, 用该期间所在月. */
        REQUESTED,
        /** 调用方没给期间, 用 Asia/Shanghai 上一个已结束的自然月. */
        LAST_CLOSED_MONTH
    }

    /**
     * 标准制费分摊状态. 只有 {@link #ALLOCATED} 时 overheadUnitCost / totalUnitCostWithOverhead 非 null.
     */
    enum OverheadStatus {
        /** 已分摊: 月固定制费合计 ÷ 当月同单位完工成品数量. */
        ALLOCATED,
        /** 有固定制费配置, 但分摊月没有与本产品同单位的完工成品 → 无法分摊 (不是 0). */
        NO_COMPLETIONS,
        /** 工厂没有启用的 FIXED 月度制费配置 (或合计不为正). */
        NOT_CONFIGURED,
        /** 副产品: 共担制费留在主产品/联产品上, 不重复分摊 (与标准人工同一政策). */
        NOT_APPLICABLE,
        /** 查不到产品或产品没有计量单位, 无法确定分母单位. */
        PRODUCT_UNIT_MISSING,
        /** 仅出口层使用: 调用者没有价格权限, 金额与真实状态一并隐藏. */
        HIDDEN_BY_PERMISSION
    }

    /**
     * 同口径标准单位成本拆分值对象 (不可变).
     *
     * <p>各组分独立诚实 null:
     * <ul>
     *   <li>{@link #materialUnitCost} — BOM 料标准单位成本 (无 ACTIVE BOM / 含未定价料 → null)</li>
     *   <li>{@link #laborUnitCost} — 标准人工单位成本 (无研发预估人工 → null)</li>
     *   <li>{@link #overheadUnitCost} — 标准制费单位成本 (仅 overheadStatus=ALLOCATED 时非 null, 其余诚实 null)</li>
     *   <li>{@link #totalUnitCost} — 同口径标准总成本 = 料 + 人工 (<b>不含制费</b>, 超支对比口径). 料或人工任一 null → null</li>
     *   <li>{@link #totalUnitCostWithOverhead} — 料 + 人工 + 制费, 仅展示, 不用于任何超支对比</li>
     *   <li>{@link #laborIncluded} — totalUnitCost 是否含人工 (true=同口径可比; false=口径不全, caller 应跳过报警)</li>
     *   <li>{@link #caliberHint} — 口径说明文案 (给财审看懂"标准成本含/不含人工")</li>
     * </ul>
     */
    @Value
    @Builder
    class StandardUnitCost {

        /** BOM 料标准单位成本 (= BomRecipe.totalMaterialCost). 无 BOM / 含未定价料 → null. */
        BigDecimal materialUnitCost;

        /** 标准人工单位成本 (研发预估 laborPerKg × 单位成品 kg). 无研发预估人工 → null. */
        BigDecimal laborUnitCost;

        /**
         * 标准制费单位成本 = 该月固定制费合计 ÷ 该月同单位完工成品数量.
         * 仅 {@link OverheadStatus#ALLOCATED} 时非 null; 无完工/未配置 → null (绝不默认 0).
         */
        BigDecimal overheadUnitCost;

        /** 制费分摊状态 (为何有值 / 为何 null). 缺工厂或产品标识时为 null. */
        OverheadStatus overheadStatus;

        /** 制费分摊所用月份, 形如 2026-11 (两参入口 = Asia/Shanghai 上一个已结束月). */
        String overheadMonth;

        /** overheadMonth 是调用方给的, 还是默认取的上一个已结束月. */
        OverheadMonthBasis overheadMonthBasis;

        /**
         * 制费说明 (状态 / 所用月份 / 未计入的配置条数), <b>不含金额</b>. 无可说明时为 null.
         * 与 caliberHint 分开, 出口层对无价格权限的调用者可以整段换成中性文案。
         */
        String overheadHint;

        /**
         * 同口径标准总成本 = 料 + 标准人工. <b>不含制费</b> — 这是所有超支对比 (报警推送 / 三价对比 /
         * 订单成本拆分) 用的标准, 与实际成本 (料 + 人工) 同口径, 与 B520 之前的取值完全一致。
         *
         * <p>诚实 null: 料 null 或 标准人工 null → totalUnitCost = null (口径不全, 不与含人工实际比)。
         */
        BigDecimal totalUnitCost;

        /**
         * 含制费的标准合计 = totalUnitCost + overheadUnitCost. 仅展示用, ⛔ 不得拿去和实际成本比
         * (实际成本不含按配置分摊的制费)。totalUnitCost 或 overheadUnitCost 任一 null → null。
         */
        BigDecimal totalUnitCostWithOverhead;

        /** totalUnitCost 是否含人工 (true=同口径可比报警; false=口径不全, caller 跳过报警). */
        boolean laborIncluded;

        /** 口径说明 (给财审/前端展示, 让用户看懂标准成本含/不含人工 + 缺什么). */
        String caliberHint;
    }
}
