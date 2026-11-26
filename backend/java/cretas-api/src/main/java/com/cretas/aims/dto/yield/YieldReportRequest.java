package com.cretas.aims.dto.yield;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 工人逐道报工 投入+产出双量 — POST /reports */
@Data
public class YieldReportRequest {
    private Long workProcessTaskId;

    /**
     * 客户端提交幂等键 (可选, 旧版 App 不传 → 保持现状不拦)。
     * 同一次点击的【重试】带同一个号; 用户真的再报一笔时前端重新生成。
     */
    private String clientRequestId;
    private BigDecimal inputQuantity;     // 本道投入 (前端预填上道产出, 可改)
    private String inputUnit;
    private BigDecimal outputQuantity;    // 本道产出
    private String outputUnit;
    private Integer workMinutes;          // 本道工时(分钟), 选填
    private Integer workerCount;          // 本道人数, 选填 (张权 G4: "用了多少人")
    private Boolean forceSubmit;          // A4 超收软告警后强制提交
    /** 纪律排查 A10: 强制超收提交的原因 (forceSubmit=true 且确实超收时必填, 留痕在 customFields.overReceipt)。 */
    private String forceSubmitReason;
    /** 跨批来源 (张权 A3), 见 ProductionReport.sourceBatchRefs 形状 */
    private List<Map<String, Object>> sourceBatchRefs;
    private String reporterName;
    private Long targetWorkerId;          // 代报工 (主管替工人提交)
    /** A2b: 首道领料批次引用 (与 materialBatchRefs 字段合并到报工单, 不再单独调用 recordMaterialInput) */
    private List<MaterialBatchRef> materialBatchRefs;

    /**
     * G7 部分领用 (Wave 2): 本道领用哪个上道 WIP (semi_finished_inventory.intermediate_batch_no)。
     * 非空时: 报工保存后扣减该 WIP 的 available_quantity (防呆 inputQuantity ≤ available);
     * null 走旧路径 (首道领原料 / 老批次, 向后兼容零回归)。
     */
    private String sourceWipNo;
    /**
     * N2 双领: 当一次投入同时包含原料批次和半成品时, inputQuantity 表示本次总投入,
     * sourceWipQuantity 表示其中实际领用的半成品数量。为空时沿用 inputQuantity, 保持旧行为。
     */
    private BigDecimal sourceWipQuantity;

    /**
     * 三阶段报工 (单元1): 本次报工的阶段 INPUT/SEGMENT/OUTPUT。
     * <p>null/缺省 = 旧式整合报工 (一次提交投入+产出, 向后兼容零回归)。
     * 按阶段隔离字段 (INPUT 忽略 output, SEGMENT 忽略 input/output, OUTPUT 忽略 input),
     * 避免误填污染同 task 跨报工累加。</p>
     */
    private String reportKind;

    /**
     * 同单未完结续报 (部分产出/继续产出): 控制 OUTPUT 报工后是否把工序任务置 COMPLETED。
     *
     * <p>客户场景 (六扇门 t2b): "先出 300 盒成品单子留着, 明天再出 200 盒" —— 一道工序可以
     * <b>多次产出</b>, 不是一次 OUTPUT 就完工。累计产出 = Σ 各次 OUTPUT, 出成率按累计算。</p>
     *
     * <ul>
     *   <li>{@code null} / 不传 = <b>向后兼容</b>: OUTPUT/legacy 报工后任务立即 COMPLETED
     *       (与历史行为完全一致, 零回归)。</li>
     *   <li>{@code false} = 部分产出, 留单继续: 累加本次产出但任务保持 IN_PROGRESS, 可后续再报。</li>
     *   <li>{@code true} = 显式标记完工: 累加本次产出后任务 COMPLETED (出成率锁定)。</li>
     * </ul>
     *
     * <p>仅对 OUTPUT/legacy 报工 (有产出) 生效; INPUT/SEGMENT 报工不触碰任务状态 (本就不完工)。</p>
     */
    private Boolean markComplete;

    // ==================== SP1 双产出字段 ====================
    /**
     * SP1 产出种类: FINISHED / SEMI / BOTH / null(旧式兼容).
     * null → 旧路径 (普通 WIP 产出); SEMI/BOTH → 同时写 SemiFinishedInventory 台账。
     */
    private String outputKind;

    /** SP1 半成品产出量 (outputKind=SEMI/BOTH 时填写) */
    private BigDecimal semiOutputQuantity;

    /** SP1 半成品产出单位 */
    private String semiOutputUnit;

    /**
     * SP1 半成品编码 (可选, 不填则继承 WorkProcess.semiFinishedOutputCode).
     * 用于指定本次产出归入哪个半成品编号前缀。
     */
    private String semiCode;

    /**
     * 本道不良品数量 (金检/X光 剔出的量)。
     *
     * <p>⚠️ 口径: {@code outputQuantity} 已经是<b>良品</b>产出量, 本字段是<b>额外</b>剔出的量,
     * ⛔ 不是从 outputQuantity 里再扣一次。投入 = outputQuantity + defectQuantity + 损耗。
     *
     * <p>{@code null} = 旧版 App / 本道不分流不良品, 过账走原路径零回归。
     * ⛔ {@code null} 不许回填成 0 —— 「没清点」和「确认零不良」是两件事
     * (见 {@code DefectCountOutcome} 的类注释, 那是 2026-08-26 事故的产物)。
     */
    private BigDecimal defectQuantity;

    /**
     * 迁移 P5 称重报工: 皮重 kg (容器 / 托盘)。{@code outputQuantity} 照旧是<b>良品净重</b> (= 良品毛重 − 皮重),
     * 皮重单独落 production_reports.tare_weight 留痕。null = 没录皮重 (⛔ 不回填 0); 负数 400。
     */
    private BigDecimal tareWeight;

    /**
     * 本道的多个半成品产出 (画布 1 进 N 出)。
     *
     * <p>与旧的单个 {@code semiCode}/{@code semiOutputQuantity} <b>并存</b>:
     * 本字段非空时以本字段为准, 为空时走旧字段 —— 旧版 App 零回归。
     */
    private List<SemiOutput> semiOutputs;

    /**
     * 缺口 13 (审查中 7): 本道挂了关键控制点时, 完工出成要把 CCP 实测值<b>随报工一起</b>提交 ——
     * 服务端在同一事务里先校验 (少录一项整笔拒绝) 再落库, 不再是报工成功后另发一次。
     */
    private List<com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.Reading> ccpReadings;

    // ==================== 传统报工适配 (适配单元1 地基; 算法在后续任务) ====================

    /** 图片证据 URL 列表 (前端先传 OSS 拿 URL, 存入 ProductionReport.photos) */
    private List<String> evidenceImages;

    /** T161 per-photo annotation; parallel to evidenceImages, same order.
     *  null or absent = no annotations (backward-compat). */
    private List<PhotoAnnotation> photoAnnotations;

    /** 多时段×人数工时 (张权 多段开工/收工) */
    private List<LaborSegment> laborSegments;

    /** 副产物明细 (料头/肥油/骨头), 可多行; 行内 productTypeId 限产品目录 */
    private List<Byproduct> byproducts;

    /** 不良按字典项分摊 (defectId + kg), Σkg ≤ defectQuantity; null/空 = 没分摊 */
    private List<DefectShare> defectBreakdown;

    /** Dictionary allocations in the same unit as defectQuantity. */
    private List<DefectItemQuantity> defectItems;

    public record DefectItemQuantity(java.util.UUID defectItemId, BigDecimal quantity) {}

    /** 损耗量; null=未录 */
    private BigDecimal wasteQuantity;

    /** 留样(盒/份, 末道装盒) */
    private Integer sampleRetainQuantity;

    /** CALC-003 成本类别 RAW_MATERIAL/SEASONING/AUXILIARY/PACKAGING/OTHER; null=按 step-index 启发式分类 */
    private String costCategory;

    /** AUDIT-002 包装明细 [{name,cost}] (膜/气体/标签/其他); 通常仅包装道; null=未拆 */
    private List<Map<String, Object>> packagingDetail;

    /** AUDIT-004 共享锅标识 (同号报工共用一锅辅料, 按产出量分摊); null=不分摊 */
    private String auxPotNo;
    /** AUDIT-004 该锅辅料总成本 */
    private BigDecimal auxPotTotalCost;
    /** AUDIT-004 分摊方式 BY_OUTPUT/FIXED_RATIO */
    private String auxAllocMethod;

    /**
     * C-074/C-075/X-10 补录时效锁: 报工业务日期 (可选)。
     * <ul>
     *   <li>null / 不传 = 服务层取今天 (正常实时报工, 不拦)</li>
     *   <li>今天或未来 = 不拦</li>
     *   <li>T-1 / T-2 = 补录窗口内, 允许</li>
     *   <li>T-3 及更早 = 超窗口, 拒绝 409 BACKDATE_WINDOW_EXCEEDED</li>
     * </ul>
     */
    @JsonFormat(pattern = "yyyy-MM-dd")
    private LocalDate businessDate;

    /**
     * 缺口 06 汇合配比: 多主料投料偏离配方份额超 ±2 个百分点时必填的原因 (reason/note);
     * 服务端算出的快照落在 production_reports.custom_fields.blendRatio。
     */
    private com.cretas.aims.dto.workflow.BlendRatioDeviation blendRatio;

    /**
     * 缺口 03 回料比例上限: 领用的源半成品是回料、占比超过本道产品上限时必填的原因 (reason/note);
     * 服务端算出的快照落在 production_reports.custom_fields.reworkRatio。
     */
    private com.cretas.aims.dto.workflow.ReworkRatioDeviation reworkRatio;

    /**
     * 工序自定义字段 / 工艺参数的实际值 (key 对应 WorkProcess.customFieldSchema)。只在产出报工 (OUTPUT / 旧式整合) 上收;
     * 落 custom_fields.clerkCustomFields, 服务端按当时的标准生成 custom_fields.paramChecks 快照 (与 web 工序表同口径)。
     */
    private java.util.Map<String, Object> customFields;

    /** T161: per-photo annotation attached to each evidence image. */
    @Data
    public static class PhotoAnnotation {
        /** The OSS URL this annotation belongs to (must match evidenceImages[i]). */
        private String url;
        /** Preset label chip. One of: 称重投入/称重产出/装盒/副产物/损耗/托盘重/工序中/留样/其它 */
        private String label;
        /** Optional free-text note, e.g. "猪舌第1车 320盒". May be null. */
        private String note;
    }

    @Data
    public static class LaborSegment {
        private String startTime;   // "HH:mm"
        private String endTime;     // "HH:mm"
        private Integer headcount;
        private String note;
        /** 本段实际处理量, 如修油/清洗/装盒过程中的本段处理 kg/盒数. */
        private BigDecimal processedQuantity;
        private String processedUnit;
        /** 本段阶段产出量, 只代表过程产出, 不等于完工入库产出. */
        private BigDecimal stageOutputQuantity;
        private String stageOutputUnit;
        /** 本段过程损耗, 与完工损耗分开记录. */
        private BigDecimal segmentWasteQuantity;
        private String segmentWasteUnit;
        /** 本段过程副产物, 如料头/肥油/骨头. */
        private List<Byproduct> byproducts;
    }

    @Data
    public static class Byproduct {
        /**
         * 副产品对应的产品目录项 (product_types.id)。给了就必须是本厂启用中的产品;
         * 不给 = 旧版 App 只传名称, 保持原行为 (零回归), 但新版称重页必须选目录项。
         */
        private String productTypeId;
        private String name;
        private BigDecimal quantity;
        private String unit;
    }

    /**
     * 不良按字典项分摊的一行: 哪个不良项、多少、什么单位。
     * 单位与产出单位 (= 不良总量的单位) 一致时, 全部行之和不得超过 {@link YieldReportRequest#defectQuantity};
     * 单位不一致则不比较, 落库时标 defectBreakdownCheck=UNIT_MISMATCH (见 WeighingEntryRules#assertDefectBreakdown)。
     * 落 custom_fields.defectBreakdown。
     * defectId 暂不校验字典存在性 (不良项字典由质量线 E 建, 建成后在 WeighingEntryRules 接入)。
     */
    @Data
    public static class DefectShare {
        private String defectId;
        /** 数量, 单位见 {@link #unit}。 */
        private BigDecimal quantity;
        /** quantity 的单位; 空 = 不知道 (不与不良总量比较)。 */
        private String unit;
        /** 旧字段: 以 kg 计的数量 (quantity 为空时才用, 单位视为 kg)。 */
        private BigDecimal kg;

        public BigDecimal effectiveQuantity() {
            return quantity != null ? quantity : kg;
        }

        public String effectiveUnit() {
            if (quantity != null) return unit == null || unit.isBlank() ? null : unit.trim();
            return kg != null ? "kg" : null;
        }
    }

    /** 画布一道工序的一个半成品产出端口的填报值。 */
    @Data
    public static class SemiOutput {
        /** 半成品编码 (= ProductType.code, 由 output-options 接口下发; ⛔ 不许前端自由输入) */
        private String semiCode;
        /** 本次该产出的数量 */
        private BigDecimal quantity;
        /**
         * 这一项是不是回料 (来自 output-options 的 isRework)。
         *
         * <p>⚠️ true 时该产出的数量应同时体现在质量账 {@code defectQuantity} 里——
         * 但这个汇总是 <b>App 端</b>做的 (由前端把回料项的 quantity 一并塞进请求体的
         * {@code defectQuantity} 字段), Java 侧本身不做任何 isRework→defectQuantity
         * 的自动求和; {@link YieldReportRequest#defectQuantity} 收到什么就存什么。
         */
        private Boolean isRework;
    }
}
