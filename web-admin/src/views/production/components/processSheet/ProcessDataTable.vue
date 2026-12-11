<script setup lang="ts">
import { CompatAlert, CompatButton, CompatCheckbox, CompatDatePicker, CompatDialog, CompatEmpty, CompatInput, CompatInputNumber, CompatLink, CompatOption, CompatOptionGroup, CompatSelect, CompatTag, CompatTooltip } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { ref, computed, watch } from 'vue';
import { sameUnit } from '@/utils/unitPricing';

import { Plus, Delete, Check, Warning, ArrowDown, ArrowRight, Clock, Loading, QuestionFilled } from '@element-plus/icons-vue';
import {
  saveDraftRow, submitRow, deleteRow, getAvailableRawBatches, getRowHistory, getSemiFinishedInventory,
  getFinishedGoodsInventory,
  type ProcessSheetInventoryItem,
  type LaborSegment,
  type UpstreamRef,
  type ProcessSheetRowView,
  type ProcessSheetRowRequest,
  type ProcessSheetRowHistoryView,
  type RawMaterialBatchOption,
  type SemiFinishedStockItem,
  type SemiFinishedInventoryFilter,
  type FinishedGoodsStockItem,
  type WorkflowProcessDescriptor,
  type WorkflowPortDescriptor,
  type MaterialInputTotal,
  type ProcessSheetByproduct,
  type ProductionInputAllocation,
  getInputAvailability,
  type PortAvailability,
} from '@/api/processSheet';
import { listWarehouses, type FactoryWarehouse } from '@/api/factoryWarehouse';
import { put } from '@/api/request';
import type { ProcessSheetCustomFieldDef } from '@/api/processProduction';
import { PROCESS_SHEET_CONFIG, GENERIC_FALLBACK_COLS, genClientRowId, type ColDef } from './PROCESS_SHEET_CONFIG';
import WorkHoursTable from './WorkHoursTable.vue';
import ProcessOutputTable from './ProcessOutputTable.vue';
import ProcessInputSourceTable from './ProcessInputSourceTable.vue';
import ProcessStockShortageAlert from './ProcessStockShortageAlert.vue';
import BlendRatioPanel from './BlendRatioPanel.vue';
import ProcessTimeLimitPanel from './ProcessTimeLimitPanel.vue';
import { evaluateBlend, blendReasonBlockedReason, type BlendEvaluation, type BlendLineInput } from './blendRatio';
import { presentStockShortage, type StockShortagePresentation } from './processStockShortage';
import { boundOutputRoleOf, byproductEntryMode, isReworkLine, partitionOutputPorts } from './processSheetOutputs';
import { deriveByShare } from '@/views/system/product-processes/workflow/workflowInputShare';
import type { BoundByproductLine, MultiOutputLine, OutputLineView } from './processSheetOutputs';
import type {
  InputSourceLineView,
  SelectableUpstreamRef,
  UpstreamBatchOption,
  UpstreamBatchOptionGroup,
} from './processSheetInputs';
import { allocationSourceLabel, allocationSourceTagType } from './processSheetInputs';
import { boxAvailableKg, isCountUnit, countUnitFeedWarning, countUnitLabelSuffix } from '@/utils/feedUnitConversion';
import {
  displayProcessUnit,
  formatFeedPlaceholder,
  formatProcessOutput,
  formatSourceFeedSummary,
  normalizeMassQuantityForReporting,
  resolveProcessSheetUnits,
  resolveWorkflowProcessSheetUnits,
  workflowPortDisplayUnit,
  withProcessSheetUnits,
} from '@/utils/processSheetUnits';
import { buildEqualPotWeightsKg } from './potAllocation';
import { isProcessSecretHidden } from '@/utils/processSecretField';
import { loadHeldBatchNumbers } from '@/api/qcRelease';
import type { CcpReading } from '@/api/ccp';
import CcpEntryDialog from './CcpEntryDialog.vue';
import ReworkRatioReasonDialog from './ReworkRatioReasonDialog.vue';
import { REWORK_RATIO_REASON_REQUIRED, errorCodeOf, type ReworkRatioInput } from './reworkRatio';
import { checkParam, collectParamDeviations, formatParamStandard } from '@/utils/processParamCheck';

type PortSelectionMode = NonNullable<WorkflowPortDescriptor['selectionGroupMode']>;

// -------------------------------------------------------------------------
// Props & emits
// -------------------------------------------------------------------------
const props = withDefaults(defineProps<{
  factoryId: string;
  planId: string;
  processCode: string;
  processOrder: number;
  /** Native F006 demo only: stable id reused across refresh/retry. */
  nativeClientRowId?: string;
  productTypeId: string;
  /** 本工序真实显示名 (来自 G0 动态工序链 ProductWorkProcess.processName, 如"去舌胎膜"); 与
   * archetype processCode 不同 —— processCode 只是列定义 key, 可能多个真实工序共享同一 archetype。 */
  processLabel?: string;
  /** Localized fallback for display. processLabel supplies the original submission name. */
  processDisplayLabel?: string;
  /** 张权 R4: 本工序是否被配置为「半成品注入工序」(ProductWorkProcess.allowSemiFinishedInjection)。
   * true → 逐道录入显示半成品(SFI)/成品(FG) 投料选择器 (config-driven gating, 见 showSfi)。 */
  allowSemiFinishedInjection?: boolean;
  /** 是否允许本道工序从多个上游批次混批投料。false 时仍可单选一个上游批次。 */
  allowMultipleUpstreamSources?: boolean;
  /**
   * G1 混批去硬编码: 本工序是否为链内第一道 (无上游, 如原料领料入口)。
   * false/undefined → 走 `!isFirstProcess` 主判据 (config-driven, 由父组件按 processOrder ===
   * 链内最小 processOrder 算出); undefined (父组件未传) 时只靠下方 archetype 兜底判断
   * (与既有 5-archetype 硬编码等价, 保证零回归)。true → 明确首道, 不显上游来源选择器
   * (除非命中 archetype 兜底, 如 xiuyou 从不在 archetype 集合内所以不受影响)。
   */
  isFirstProcess?: boolean;
  /**
   * G2 自定义字段: 本工序 WorkProcess.customFieldSchema (只含 enabled=true 项由父组件预筛选,
   * 也可整份原样传入 — 本组件自行按 enabled 过滤)。渲染为额外的通用录入列 (追加到 cols 之后),
   * 值收集进保存请求的 customFields map。
   */
  customFieldSchema?: ProcessSheetCustomFieldDef[] | null;
  /** 本工序配置的投入单位（优先产品-工序单位覆盖）。 */
  inputUnit?: string;
  /** 本工序配置的产出单位；未配置时沿用投入单位。 */
  outputUnit?: string | null;
  /** 是否允许本道工序选择成品库存批次作为投料来源。 */
  allowFinishedGoodsSource?: boolean;
  /** Bug 1 修复: 上游(前置)工序真实显示名 (G0 动态链前一道的真实名称, 由父组件按链序传入)。
   * 链起步道(无上游, 如从半成品起步)时为 undefined。禁止在本组件内部按 processCode 猜测上游名。 */
  upstreamProcessLabel?: string;
  /** WIP inventory items from the upstream process (for dropdown + remaining calc) */
  upstreamItems?: ProcessSheetInventoryItem[];
  /** WIP inventory items for THIS process (for grid 剩余 column on saved rows) */
  ownInventoryItems?: ProcessSheetInventoryItem[];
  /** Existing saved rows loaded from backend on mount */
  initialRows?: ProcessSheetRowView[];
  /** Layout mode toggled in the drawer header. Default: 'grid'. */
  viewMode?: 'grid' | 'card';
  /**
   * 2B Task F2 (additive, fool-proof): 本工序对应的 workflow 端口上下文 (计划产出 SKU/单位 +
   * 所需原料类型), 仅 workflow-activated 计划的 ProcessSheet.vue 会透传非 null 值; legacy
   * 计划恒为 null/undefined。只读展示用 —— 不改变 saveRow 请求形状, 不影响任何现有 picker。
   */
  workflowContext?: WorkflowProcessDescriptor | null;
  /** 真实工序类别，仅作其他工序语义展示；锅数由 seasoningPotEnabled 唯一驱动。 */
  processCategory?: string | null;
  /** BOM 调料配方是否对本工序显式开启锅序计算。 */
  seasoningPotEnabled?: boolean;
  /** BOM 调料配方是否对本工序配置了调料明细。 */
  seasoningConfigured?: boolean;
  /** 后端已存行证明前一道工序至少有一条正式报工；只限制正式提交，草稿仍可保存。 */
  upstreamSubmissionReady?: boolean;
  /** 前一道真实工序名，用于给出可执行的阻断提示。 */
  upstreamSubmissionMessage?: string;
}>(), {
  allowSemiFinishedInjection: false,
  allowMultipleUpstreamSources: false,
  customFieldSchema: () => [],
  allowFinishedGoodsSource: false,
  upstreamItems: () => [],
  ownInventoryItems: () => [],
  initialRows: () => [],
  viewMode: 'grid',
  workflowContext: null,
  upstreamSubmissionReady: true,
});
const emit = defineEmits<{
  (e: 'row-saved', submissionStatus: 'DRAFT' | 'SUBMITTED' | 'LEGACY' | null): void;
}>();

// 2B.2 多产出 (fan-out) 的行类型已移到 ./processSheetOutputs —— 卡片模式和表格模式共用
// ProcessOutputTable 子组件, 而 `<script setup>` 里的 interface 不可导出。

interface MaterialInputTotalLine extends Omit<MaterialInputTotal, 'quantity'> {
  materialName: string;
  quantity: number | null;
  selected: boolean;
  /** 这一格是按份额推出来的(不是手填) —— 下次推算允许覆盖; 手填后清掉。⛔ 不进请求体。 */
  autoFilled?: boolean;
}

// SelectableUpstreamRef 已随 ./processSheetInputs 迁走 —— 卡片模式和表格模式共用
// ProcessInputSourceTable 子组件, 而 `<script setup>` 里的 interface 不可导出。

// -------------------------------------------------------------------------
// Internal row type
// -------------------------------------------------------------------------
interface SheetRow {
  clientRowId: string;
  batchNumber: string | null;
  rowStatus: 'SAVED' | 'DRAFT' | 'UNSAVED';
  submissionStatus: 'DRAFT' | 'SUBMITTED' | 'LEGACY' | null;
  materialized: boolean;
  /** 历史行保存时的真实产出单位；仅用于只读显示换算，不改写 payload。 */
  persistedOutputUnit: string;
  blockingMessage: string | null;
  /**
   * 上一次成功保存时这一行的内容快照 (buildRequest 的 JSON)。null = 从未存过。
   *
   * 关窗口该不该拦, 判据是**内容有没有变**, 不是 rowStatus —— 见 rowIsDirty。
   */
  savedSnapshot: string | null;
  stockShortage: StockShortagePresentation | null;
  /** 正式报工后由后端返回的实际批次扣料结果，供操作员即时核对包材/调料数量与成本。 */
  inputAllocations: ProductionInputAllocation[];
  /** 已小结时间 (ISO-8601); null = 未小结，可编辑 */
  interimSettledAt: string | null;
  saving: boolean;
  deleting: boolean;
  /** Generic per-process scalar fields: date / number / daterange ([start,end]) values keyed by ColDef.key */
  fields: Record<string, string | number | [string, string] | null>;
  /** 一次报工记录组的生产日期；Workflow 端口模式始终显示并发送为 processDate。 */
  productionDate: string;
  /** 修油: selected raw material batch id → rawMaterialInputs[0].materialBatchId */
  rawBatchId: string;
  /** 修油: out-weight (kg) → rawMaterialInputs[0].quantity */
  rawBatchQty: number | null;
  /** 新报工路径：只录各原料总投料量，由后端正式提交时自动分摊生产库批次。 */
  materialInputTotals: MaterialInputTotalLine[];
  /** 缺口 06 配比核对: 多主料偏离配方份额 >±2pp 时必选的原因 (正式报工才要求)。 */
  blendReason: string;
  /** 原因 = 「其他」时的说明。 */
  blendNote: string;
  /** 已存在显式原料批次的旧行保持原选择器，不能在回显时改写为新契约。 */
  legacyExplicitRawInput: boolean;
  /** 焯水: single upstream WIP batch number (WIP batchNumber 或 SFI intermediateBatchNo) */
  upstreamBatch: string;
  /**
   * 成品工序操作员手填的实际投入量 (kg)。null = 未填, 沿用所选上游批次可用量。
   *
   * <p>2026-07-30 Steve 拍板: 实际投入不一定等于上一道产出 (损耗/只用一部分/补料),
   * 必须留给操作员填; 以实填为准, 填错由盘点纠正 —— 所以只提示不硬拦。
   */
  finishedInputKg: number | null;
  /**
   * 焯水/滚揉/去舌苔 单上游: 所选来源是否为常驻半成品库存 (SFI)。
   * true → upstreamBatch 指向 SemiFinishedInventory.intermediateBatchNo, buildPayload 写
   * upstreamSources[0].semiFinished=true → 后端走 ③=F 纯 SFI 路径 (SAVED_SFI, 小结 SFI in/out)。
   * false → in-plan 在制 WIP。链起步道可仅选 SFI (upstreamItems 空)。
   */
  upstreamSemiFinished: boolean;
  /**
   * ①c 焯水/滚揉/去舌苔 单上游: 所选来源是否为常驻成品库存 (FG)。
   * true → upstreamBatch 指向 FinishedGoodsBatch.batchNumber, buildRequest 写 upstreamSources[0].finishedGoods=true
   * → 后端小结经 consumeForFeedStrict 严格扣减成品。与 upstreamSemiFinished 互斥。
   */
  upstreamFinishedGoods: boolean;
  /** 熟制: multi-source upstream WIP refs */
  upstreamSources: SelectableUpstreamRef[];
  /** Multi-segment labor entries */
  laborSegments: LaborSegment[];
  /** 熟制: number of pots */
  potCount: number;
  /** 熟制: per-pot raw kg when potCount > 1 */
  potRawKgs: (number | null)[];
  /** Whether the labor expander is open for this row */
  laborExpanded: boolean;
  /** Whether the 混锅/pot detail expander is open (shuzhi) */
  mixExpanded: boolean;
  /**
   * 2B.2 多产出 (fan-out): 本工序 workflow 产出端口 > 1 时填充 (N 项, 一项一个产出端口)。
   * 单产出/legacy 恒为空数组, 不影响任何现有单产出字段/逻辑。
   */
  multiOutputs: MultiOutputLine[];
}

// -------------------------------------------------------------------------
// Column config
// -------------------------------------------------------------------------
/** G2 自定义字段: 只取 enabled=true 项 (防呆: 曾配置后又关闭的字段不再显示, 但历史值仍随
 *  row_payload/customFields 保留, 不因隐藏而丢失 —— 重新开启后仍能看到)。 */
const enabledCustomFields = computed(() =>
  (props.customFieldSchema || []).filter((f) => f.enabled),
);
/** G2 自定义字段列描述符 (追加到 archetype/generic 列之后), key 与 label/type 直接来自 schema。 */
const customFieldCols = computed<ColDef[]>(() =>
  enabledCustomFields.value.map((f) => ({ key: f.key, label: f.label, type: f.type })),
);
/** 工艺标准参数: 按 key 找回完整字段定义 (单位/标准值/上下限), 供录入格下方提示与超范围标红。 */
const customFieldDefByKey = computed(() => new Map(enabledCustomFields.value.map((f) => [f.key, f])));
function paramStandardText(key: string): string {
  const def = customFieldDefByKey.value.get(key);
  return def ? formatParamStandard(def) : '';
}
function paramOutOfRange(row: SheetRow, key: string): 'LOW' | 'HIGH' | null {
  const def = customFieldDefByKey.value.get(key);
  const status = def ? checkParam(def, row.fields[key]) : null;
  return status === 'LOW' || status === 'HIGH' ? status : null;
}
/** A: 自定义字段列 key 集合 (O(1) 判定, 供列头 `?` info 提示区分自定义列 vs archetype/generic 列)。 */
const customFieldKeySet = computed(() => new Set(customFieldCols.value.map((c) => c.key)));
function isCustomFieldCol(key: string): boolean {
  return customFieldKeySet.value.has(key);
}
/** G2: 已知 archetype 无列定义时的通用兜底 (真正自定义命名、未映射的新工序); 追加已启用的自定义字段列。 */
const processUnits = computed(() => props.workflowContext
  ? resolveWorkflowProcessSheetUnits(props.workflowContext)
  : resolveProcessSheetUnits({
    defaultUnit: props.inputUnit,
    defaultOutputUnit: props.outputUnit,
    // 老气调配置未填 outputUnit 时，保持既有 kg → 盒口径；显式配置优先。
    fallbackOutputUnit: props.processCode === 'qidiao' ? '盒' : undefined,
  }));
const cols = computed(() => [
  ...withProcessSheetUnits(PROCESS_SHEET_CONFIG[props.processCode] || GENERIC_FALLBACK_COLS, processUnits.value),
  ...customFieldCols.value,
]);
const firstProcessInputLabel = computed(() =>
  cols.value.find((col) => col.key === 'outWeight')?.label || t('production.process_data_table.text_8fea5a0d3480', { value1: String(processUnits.value.inputUnit) }),
);
const isShuZhi = computed(() => props.processCode === 'shuzhi');
/** 锅数录入只由 BOM 调料配方的显式工序参数驱动，不再猜测工序名或类别。 */
const needsPotCount = computed(() => props.seasoningPotEnabled === true);
const needsSeasoningInputKg = computed(() => props.seasoningConfigured === true);
const isXiuYou = computed(() => props.processCode === 'xiuyou');
/** 单上游 WIP 工序: 焯水 + 滚揉. 两者结构完全相同 (before/after 字段, 单 upstream). */
const isSingleUpstream = computed(() =>
  props.processCode === 'chaoshui' || props.processCode === 'gunrou',
);
const isQuSheTou = computed(() => props.processCode === 'qushetou');
const isQidiao = computed(() => props.processCode === 'qidiao');
/** 已登记列定义的 archetype processCode 集合 (与 PROCESS_SHEET_CONFIG 的 key 一致)。 */
const KNOWN_ARCHETYPES = new Set(['xiuyou', 'chaoshui', 'gunrou', 'qushetou', 'shuzhi', 'qidiao']);
/**
 * G1 混批去硬编码: 本工序是否显示上游来源选择器 (单选/混选)。
 *
 * 主判据 (config-driven): `!props.isFirstProcess` —— 父组件按产品工序链动态算出"是否为链内
 * 第一道", 任何非首道工序(不论真实工序名/processCode)均可用。
 * 兜底 (archetype, 向后兼容零回归): 现有 5 个已登记 archetype 即使 isFirstProcess 未传
 * (父组件旧版本 / 单测直接挂载不传该 prop) 也保持可用, 与本次改动前完全一致。
 */
const supportsUpstreamSources = computed(() =>
  props.isFirstProcess === false
  || isSingleUpstream.value || isQuSheTou.value || isShuZhi.value || isQidiao.value,
);
/** 非首道 Workflow 真正来自上游库存的端口；RAW 原料继续走首道领料/投料总量契约。 */
const workflowUpstreamInputs = computed(() => {
  if (!props.workflowContext || props.isFirstProcess === true) return [];
  return props.workflowContext.inputs.filter((port) => port.materialKind !== 'RAW_MATERIAL');
});
const hasMixedWorkflowInputs = computed(() => workflowUpstreamInputs.value.length > 0
  && props.workflowContext?.inputs.some((port) => port.materialKind === 'RAW_MATERIAL') === true);
const isMultiSource = computed(() => supportsUpstreamSources.value && (
  props.allowMultipleUpstreamSources === true || workflowUpstreamInputs.value.length > 1 || hasMixedWorkflowInputs.value
));
const isSingleSource = computed(() => supportsUpstreamSources.value && !isMultiSource.value);

// -------------------------------------------------------------------------
// 2B Task F2 (additive, fool-proof Rule 2/3): workflow 端口上下文只读展示。
// 不改变任何现有 picker / buildRequest / saveRow 逻辑 —— 只在录入区顶部提示
// "这道工序该产什么(SKU/单位/半成品|成品)" + "需要哪些原料类型", 客户自己填数量/选批次。
// -------------------------------------------------------------------------
/** 本工序 workflow 计划产出端口 (null = 无 workflow 上下文, 或该 workflow 任务无产出端口)。 */
const workflowOutput = computed(() => props.workflowContext?.output ?? null);
/** 本工序在工艺版本上选了「固定比例」分摊 (食品 DAG 缺口 10)。 */
const fixedRatioAllocation = computed(() => props.workflowContext?.costAllocationMethod === 'FIXED_RATIO');
/** 本工序 workflow 声明的原料类型 (仅 RAW_MATERIAL kind, 供领料 picker 旁提示"需要哪些原料")。 */
/**
 * 主原料份额推算(owner 2026-09-02): 操作员填了任一原料的投入量, 其余**已选用**且带份额的原料
 * 按画布端口 inputShareRatio 自动跳出。只推「还没手填」的行 —— 手填过的不覆盖(autoFilled 标记)。
 */
function autoFillInputsByShare(row: SheetRow, changed: MaterialInputTotalLine): void {
  const lines = row.materialInputTotals
    .filter((l) => l.selected)
    .map((l) => ({ id: l.workflowPortId || l.materialTypeId, share: portById(l.workflowPortId)?.inputShareRatio ?? null }));
  const changedId = changed.workflowPortId || changed.materialTypeId;
  const derived = deriveByShare(lines, changedId, changed.quantity);
  if (derived.size === 0) return;
  for (const line of row.materialInputTotals) {
    const id = line.workflowPortId || line.materialTypeId;
    if (id === changedId || !derived.has(id)) continue;
    if (line.quantity != null && !line.autoFilled) continue;   // 手填过的不动
    line.quantity = derived.get(id) ?? null;
    line.autoFilled = true;
  }
  changed.autoFilled = false;
}
/** 工艺保密: 后端隐藏了端口配比 (无授权的本厂账号只看物料和本单总量) */
const workflowShareHidden = computed(() =>
  (props.workflowContext?.inputs ?? []).some((p) => isProcessSecretHidden(p, 'inputShareRatio')),
);
const workflowRawInputs = computed(() =>
  (props.workflowContext?.inputs ?? []).filter((p) => p.materialKind === 'RAW_MATERIAL'),
);
/** 已被删除/重建、无法再解析的 Workflow 原料。报工页不能临时换料，必须阻断并回配置修复。 */
const unresolvedWorkflowRawInputs = computed(() =>
  workflowRawInputs.value.filter((p) => !p.skuId || p.skuResolved === false),
);
const workflowConfigHref = computed(() =>
  props.productTypeId
    ? `/system/product-processes?productTypeId=${encodeURIComponent(props.productTypeId)}`
    : '/system/product-processes',
);
/** 产出摘要文字: "{品名}（{单位}）" — 品名/单位缺失 (SKU 已失效) 时用 skuId 兜底, 不崩溃。 */
const workflowOutputLabel = computed(() => {
  const out = workflowOutput.value;
  if (!out) return '';
  const name = out.materialName || t('production.process_data_table.unnamed_sku_e8dee6b0653d', { sku: out.skuId });
  const unit = workflowPortDisplayUnit(out);
  return unit ? `${name}（${unit}）` : name;
});
/** 需要原料类型摘要文字 (供领料 picker 旁提示)。 */
const workflowRawInputsLabel = computed(() =>
  workflowRawInputs.value.map((p) => p.materialName || p.skuId).join('、'),
);
/** 2B.2 多产出横幅摘要文字: "{品名1}（{单位1}） + {品名2}（{单位2}）..."。 */
const workflowOutputsLabel = computed(() =>
  outputPorts.value
    .map((p) => {
      const name = p.materialName || t('production.process_data_table.unnamed_sku_e8dee6b0653d', { sku: p.skuId });
      const unit = workflowPortDisplayUnit(p);
      return unit ? `${name}（${unit}）` : name;
    })
    .join(' + '),
);

// -------------------------------------------------------------------------
// 2B.2 多产出 (fan-out): 一道工序一次报工同时产出多个产品 (如装箱复称同产 350g/400g 成品,
// 筛选同产 合格半成品+不合格损耗)。是否多产出**由 workflow 图自动决定** (端口数量),
// 不是开关 —— outputs.length > 1 时渲染 N 个产出端口的录入行, 产品/单位/成品|半成品全部
// 只读取自端口 (fool-proof Rule 2/3: 不给操作员自由选产品), 只填数量。
// -------------------------------------------------------------------------
/** 本工序全部产出端口。优先取 outputs[]; 回落单产出 output (legacy/未升级投影兜底)。 */
const outputPorts = computed<WorkflowPortDescriptor[]>(() => {
  const ports = props.workflowContext?.outputs;
  if (Array.isArray(ports) && ports.length > 0) return ports;
  const single = props.workflowContext?.output;
  return single ? [single] : [];
});
/**
 * 副产端口归位: 画布上标了副产的端口**不独立成行**, 填进主产出行的副产区。
 *
 * 🔴 缺陷背景 (产品负责人 2026-08-17): 在这之前 outputPorts 里的副产端口和主产出一视同仁,
 * 于是「肥油」在报工单上独立成一行、还被标成「半成品」—— 画布上的副产角色一路丢到了这里。
 */
const outputPartition = computed(() => partitionOutputPorts(outputPorts.value));
/** 独立成行的产出端口 (副产已归到副产区)。 */
const rowOutputPorts = computed(() => outputPartition.value.rowPorts);
/** 多产出判据: **独立成行**的产出端口数 > 1 —— 副产不算一路产出。 */
const isMultiOutput = computed(() => rowOutputPorts.value.length > 1);
/** Workflow 单/多产出统一使用端口行录入；legacy 计划继续走原列配置。 */
const isPortOutputMode = computed(() => props.workflowContext != null && outputPorts.value.length > 0);
const byproductReportingUnit = computed(() => {
  const unit = processUnits.value.inputUnit.trim().toLowerCase();
  return unit === 'g' || unit === '克' ? 'g' : 'kg';
});
/**
 * G1 混批去硬编码: processCode 不属于任何已登记 archetype 且本工序确实显示上游来源选择器
 * (supportsUpstreamSources) —— 真正自定义命名、未映射的新非首道工序。这类工序沿用 熟制
 * (shuzhi) 的单 input/output 字段形状 (见 GENERIC_FALLBACK_COLS + 下方
 * calcYield/buildRequest/hydrateRow/saveDisabledReason 里 `isGenericUpstream` 分支),
 * 但不含 熟制 专属的锅数(potCount)录入。绑定 supportsUpstreamSources 而非直接判 isFirstProcess,
 * 避免"支持来源选择器"和"用哪种字段形状"两个判据在边界 case 下不一致。
 */
const isGenericUpstream = computed(() =>
  !KNOWN_ARCHETYPES.has(props.processCode) && supportsUpstreamSources.value,
);

/**
 * 2B.2 多产出: 每个 archetype 里"代表产出"的列 key —— 多产出时这些列被专门的「多产出」
 * 录入块取代 (见模板), 必须从通用 cols 渲染中排除 (否则同时出现两套产出录入, 数据来源打架)。
 * 输入侧字段 (before/input/usedWeight/scrap 等) 不受影响, 照常渲染 (多产出的输入分配不变)。
 */
const MULTI_OUTPUT_HIDDEN_KEYS_BY_ARCHETYPE: Record<string, string[]> = {
  xiuyou: ['output', 'feedWeight', 'yieldRate'],
  gunrou: ['after', 'yieldRate'],
  chaoshui: ['after', 'yieldRate'],
  qushetou: ['scrap', 'output', 'input', 'yieldRate'],
  shuzhi: ['output', 'yieldRate'],
  qidiao: [
    'actualProd', 'sample', 'storage', 'remainBox', 'productWeight', 'inboundWeight',
  ],
};
/** 通用兜底 (isGenericUpstream, 结构同熟制) 的产出列。 */
const MULTI_OUTPUT_HIDDEN_KEYS_GENERIC = ['output', 'yieldRate'];
/** 列排除集合 (基础特殊字段 + 多产出时的产出列)。card/grid 两套模板 (th+td) 共用同一份, 保证列对齐。 */
const excludedColKeys = computed<string[]>(() => {
  const base = ['rawBatch', 'outWeight', 'upstreamBatch', 'batch'];
  if (!isPortOutputMode.value) return base;
  const archetypeKeys = MULTI_OUTPUT_HIDDEN_KEYS_BY_ARCHETYPE[props.processCode]
    ?? (isGenericUpstream.value ? MULTI_OUTPUT_HIDDEN_KEYS_GENERIC : []);
  const outputOwned = [
    ...archetypeKeys,
    'byproductQty', 'byproductPrice', 'totalHours', 'yieldRate',
    // Workflow 报工组统一显示一个生产日期，避免与旧 archetype 日期列重复。
    ...cols.value.filter((col) => col.type === 'date' || col.type === 'daterange').map((col) => col.key),
  ];
  return [...new Set([...base, ...outputOwned])];
});

// Bug 1 修复: 来源批次选择器的 label 必须反映真实工序链, 不能按 archetype processCode 硬编码
// (硬编码在 role-mode / 关键词回退下必错 —— 同一 archetype 可能对应不同真实工序名)。
/** 本工序真实显示名 (缺省兜底用 processCode, 理论上父组件总会传, 兜底只防御性)。 */
const ownProcessName = computed(() => props.processDisplayLabel || props.processLabel || props.processCode);
/** 上游(前置)工序真实显示名; 链起步道(无上游)兜底通用「上游」。 */
const upstreamProcessName = computed(() => props.upstreamProcessLabel || t('production.process_data_table.text_a9ab292ea9fe'));
const sourceTitle = computed(() => `${upstreamProcessName.value}${isMultiSource.value ? t('production.process_data_table.text_7a31e1a73863') : t('production.process_data_table.text_620226469b1a')}`);
const supportsExternalStockFeed = computed(() => processUnits.value.inputUnit.toLowerCase() === 'kg');
const sourcePickerPlaceholder = computed(() => supportsExternalStockFeed.value
  ? t('production.process_data_table.text_73687c1d4e6d', { value1: String(upstreamProcessName.value) })
  : t('production.process_data_table.text_90992f316ac7', { value1: String(upstreamProcessName.value) }));

// -------------------------------------------------------------------------
// Raw material batch options (for 修油 首道)
// -------------------------------------------------------------------------
const rawBatchOptions = ref<RawMaterialBatchOption[]>([]);
const rawBatchLoading = ref(false);
const consumableWarehouseIds = ref<string[]>([]);
// 未落仓(warehouseId 为空)因而被隐藏的批次数 — 后端 ensureRawMaterialWarehouse 强制要求
// RAW/LOGISTICS/WORKSHOP 仓库, 空 warehouseId 的批次保存必 409。展示这个数字而不是静默隐藏,
// 让用户知道"为什么少了几条", 而不是以为数据丢了 (Rule 1: 预先显示边界)。
const rawBatchExcludedNoWarehouseCount = ref(0);
let rawBatchLoadSeq = 0;

function extractRawBatches(
  data: RawMaterialBatchOption[] | { content: RawMaterialBatchOption[] } | null | undefined,
): RawMaterialBatchOption[] {
  if (!data) return [];
  const all: RawMaterialBatchOption[] = Array.isArray(data)
    ? data
    : (typeof data === 'object' && 'content' in data && Array.isArray(data.content))
      ? data.content
      : [];
  // 修油 首道只能领用真实原料批次，不能领 WIP/半成品批次。
  // 过滤策略（双重防御）:
  //   1. 优先用 sourceDocType === 'PRODUCTION_BATCH'（后端已返回时最可靠）。
  //   2. 兜底用 batchNumber 前缀 — SP-F 文员逐道录入产生的 WIP 批均以
  //      "WIP-" 或 "CLK-" 开头 (CLK-W- / CLK-B- 是后端 ProcessSheetService 的命名方案).
  return all.filter((b) => {
    if (b.sourceDocType != null) return b.sourceDocType !== 'PRODUCTION_BATCH';
    const bn = b.batchNumber ?? '';
    return !bn.startsWith('WIP-') && !bn.startsWith('CLK-');
  });
}

function rawBatchAvailable(batch: RawMaterialBatchOption): number {
  return Number(batch.currentQuantity ?? batch.quantity ?? 0) || 0;
}

type InputPortRef = {
  workflowPortId?: string | null;
  materialTypeId?: string | null;
  unit?: string | null;
};

/** 去掉浮点换算带来的尾随 0 (500g→0.5kg 不要显示 0.500000)。 */
function fmtStockQty(value: number): string {
  return String(Number(value.toFixed(6)));
}

/**
 * 后端算好的「生产仓可用量」，按 workflowPortId 索引 (2026-07-31)。
 *
 * 前端**不再自己算**。上一版自算出「可用 10kg」而提交时后端说「可用 0kg」，根因不是参数调错，
 * 是 `ProductionStockAllocationServiceImpl.plan()` 的口径含三样前端结构上拿不到的东西：
 *
 *   1. `warehouseResolver.resolveWorkshopId()` —— 只认**那一个**生产仓；
 *      前端 `pickConsumableWarehouseIds` 汇总的是原料仓 + 物流仓 + 生产仓。
 *   2. `allocationRepository.sumPendingQuantityByMaterialBatchId()` —— 扣掉**其它草稿行已占用**
 *      的量；前端完全没有这个概念。
 *   3. `ProductionInventoryOwnershipGuard` —— 客供料 / 归属别的订单的批次在仓里，但本计划不能用。
 *
 * 少任何一样，算出来的都是个**偏大且看着权威**的数 —— 比不显示更糟，仓管员会照着它排活。
 * 服务端对应的只读口径是 `ProductionStockAllocationService.availability()`，与 plan() 同一段核心。
 */
const portAvailability = ref<Map<string, PortAvailability>>(new Map());
const availabilityLoading = ref(false);

async function loadInputAvailability() {
  const ports = workflowRawInputs.value
    .map((p) => ({
      workflowPortId: p.workflowPortId ?? null,
      materialTypeId: p.skuId ?? '',
      unit: workflowPortDisplayUnit(p) || processUnits.value.inputUnit,
    }))
    .filter((p) => !!p.materialTypeId);
  // 2026-08-02: 多输入工序(如熟制=上游半成品+3种调料)同样需要可用量, 不能只给 xiuyou。
  if ((!isXiuYou.value && workflowRawInputs.value.length === 0)
      || !props.factoryId || !props.planId || ports.length === 0) {
    portAvailability.value = new Map();
    return;
  }
  availabilityLoading.value = true;
  try {
    const resp = await getInputAvailability(props.factoryId, props.planId, ports);
    // 禁降级: 拿不到就清空 (界面回到"不显示"), 绝不拿上一次的数字顶上去 —— 那会显示过期库存
    const next = new Map<string, PortAvailability>();
    if (resp.success && Array.isArray(resp.data)) {
      for (const item of resp.data) {
        if (item.workflowPortId) next.set(item.workflowPortId, item);
      }
    }
    portAvailability.value = next;
  } catch {
    // 这是渲染辅助信息, 失败不该打断报工 —— 静默回到"不显示", 提交仍由后端 fail-closed 兜底
    portAvailability.value = new Map();
  } finally {
    availabilityLoading.value = false;
  }
}

/** 生产仓可用量文案; 拿不到就返回空串 (什么都不显示, 不猜)。 */
function workshopStockText(item: InputPortRef): string {
  const a = item.workflowPortId ? portAvailability.value.get(item.workflowPortId) : null;
  if (!a) return '';
  return `${fmtStockQty(a.available)}${displayProcessUnit(a.unit)}`;
}

function supplyScopeText(item: InputPortRef): string {
  return (item.workflowPortId ? portAvailability.value.get(item.workflowPortId)?.supplyScopeHint : null) || '';
}

/**
 * 同物料在别的仓的存量 —— 把「真没货」和「有货但没调过来」分开。
 *
 * 刘山门实测: 生产仓里一条原料都没有 (全是 WIP 半成品), 原料都在主仓。只报「可用 0」
 * 用户会以为系统坏了; 说清"料在哪"他才知道该找谁。
 *
 * 🔴 刻意**不给「去调拨」按钮**: 调拨是仓管的活 (Steve 2026-07-31), 报工的人点了大概率 403,
 * 给一个点不动的按钮比不给更糟。
 */
function elsewhereStockText(item: InputPortRef): string {
  const a = item.workflowPortId ? portAvailability.value.get(item.workflowPortId) : null;
  if (!a || !a.elsewhere?.length) return '';
  const detail = a.elsewhere
    .map((e) => t('production.process_data_table.stock_elsewhere_amount_f55a8f6aeb7f', { warehouse: e.warehouseName, quantity: fmtStockQty(e.quantity), unit: displayProcessUnit(e.unit) }))
    .join('、');
  return t('production.process_data_table.stock_elsewhere_transfer_bcacd911856a', { detail });
}

/**
 * 生产仓里**过期**的量 —— 「真没货」和「货过期了」必须分得开。
 *
 * 后端可投量按 status='AVAILABLE' 取数，过期批次被静默滤掉，界面只剩一句「可用 0」。
 * 实测 F006 羊排原料仓有 100kg 但全部过期(有效期 07-15~07-18)，仓管既看不出原因，
 * 也没人提醒去处理 —— 货就一直烂在仓里。
 *
 * 🔴 与 elsewhereStockText 同一风格：**只说事实和该找谁，不给按钮**。报损/处置是仓管的活，
 * 报工的人点了大概率 403，给一个点不动的按钮比不给更糟。
 */
function expiredStockText(item: InputPortRef): string {
  const a = item.workflowPortId ? portAvailability.value.get(item.workflowPortId) : null;
  const expired = a?.expired ?? 0;
  if (!(expired > 0)) return '';
  return t('production.process_data_table.text_0671dc6445aa', { value1: String(fmtStockQty(expired)), value2: String(displayProcessUnit(a!.unit)) });
}

/**
 * 生产仓以外各仓的过期存量。
 *
 * 🔴 与 expiredStockText 分开而不是加进去：仓管要知道**过期的货在哪个仓**才处理得了，
 * 合成一个总数等于把「去哪儿找」这条信息丢掉。同样**只说事实和该找谁，不给按钮**。
 */
function expiredElsewhereText(item: InputPortRef): string {
  const a = item.workflowPortId ? portAvailability.value.get(item.workflowPortId) : null;
  if (!a || !a.expiredElsewhere?.length) return '';
  const detail = a.expiredElsewhere
    .map((e) => t('production.process_data_table.expired_stock_amount_8ea91a5d104f', { warehouse: e.warehouseName, quantity: fmtStockQty(e.quantity), unit: displayProcessUnit(e.unit) }))
    .join('、');
  return t('production.process_data_table.expired_stock_action_d7e128cba901', { detail });
}

function workshopStockIsZero(item: InputPortRef): boolean {
  const a = item.workflowPortId ? portAvailability.value.get(item.workflowPortId) : null;
  return !!a && !(a.available > 0);
}

function rawBatchLabel(batch: RawMaterialBatchOption): string {
  const name = batch.materialName || batch.materialTypeName || t('production.plans_list.text_e63280c7ebcc');
  const qty = rawBatchAvailable(batch);
  const unit = batch.quantityUnit || batch.unit || 'kg';
  const price = batch.unitPrice != null ? ` ¥${Number(batch.unitPrice).toFixed(2)}/${unit}` : '';
  return t('production.process_data_table.raw_batch_option_d4cdc7a8d05f', { name, batch: batch.batchNumber || batch.id, quantity: qty, unit, price });
}

// 报工消耗可领用的仓库: 原料仓/物流仓 (WH-LOG/RAW/LOGISTICS) + 生产仓 (WH-WKS/WORKSHOP)。
// 领料调拨后, 原料已实际搬到生产仓 (batch.warehouseId=WH-WKS, sourceDocType=MATERIAL_REQUISITION),
// 报工必须能选到生产仓里的这些料 (后端 ensureRawMaterialWarehouse 已接受 WORKSHOP 批次)。WIP/半成品
// 批 (sourceDocType=PRODUCTION_BATCH) 由 extractRawBatches 过滤掉, 不会被误当原料领用。
function pickConsumableWarehouseIds(warehouses: FactoryWarehouse[]): string[] {
  return warehouses
    .filter((w) => w.isActive !== false)
    .filter(
      (w) =>
        w.type === 'RAW' ||
        w.type === 'LOGISTICS' ||
        w.type === 'WORKSHOP' ||
        w.code === 'WH-LOG' ||
        w.code === 'WH-RAW' ||
        w.code === 'WH-WKS',
    )
    .map((w) => w.id);
}

async function ensureConsumableWarehouseIds(): Promise<string[] | null> {
  if (consumableWarehouseIds.value.length > 0) return consumableWarehouseIds.value;
  const resp = await listWarehouses(props.factoryId);
  const warehouses = Array.isArray(resp.data) ? resp.data : [];
  const ids = pickConsumableWarehouseIds(warehouses);
  if (ids.length === 0) {
    ElMessage.error(t('production.process_data_table.text_ba7b6001587f'));
    return null;
  }
  consumableWarehouseIds.value = ids;
  return ids;
}

async function loadRawBatches() {
  // 同上: 判据是「这道工序有没有 workflow 原料端口」, 不是 archetype。
  if ((!isXiuYou.value && workflowRawInputs.value.length === 0) || !props.factoryId) return;
  const seq = ++rawBatchLoadSeq;
  rawBatchLoading.value = true;
  try {
    const warehouseIds = await ensureConsumableWarehouseIds();
    if (!warehouseIds) {
      rawBatchOptions.value = [];
      return;
    }
    // raw-centric 多SKU (2026-07-13): workflow 计划的 productTypeId 是"影子"锚点产品 (如 raw-centric
    // 的原料猪蹄run), 无 BOM → 按 productTypeId 查 AVAILABLE 返 0 → 下拉空 "暂无可用原料批次"。
    // workflow 模式改按本道 workflow 声明的原料类型 (workflowContext.inputs RAW_MATERIAL 的 skuId=
    // raw_material_types.id) 过滤: 不传 productTypeId 拉全仓可用原料, 再客户端筛到本道所需原料类型。
    // legacy 计划 (无 workflowContext) 保持原按 productTypeId 查 BOM 原料的行为 (不回归)。
    const wfRawTypeIds = new Set(
      workflowRawInputs.value.flatMap((port) => (
        port.allowedSkuIds?.length ? port.allowedSkuIds : [port.skuId]
      )).filter((id): id is string => !!id),
    );
    const useWorkflowRaw = wfRawTypeIds.size > 0;
    const resp = await getAvailableRawBatches(
      props.factoryId,
      useWorkflowRaw ? {} : { productTypeId: props.productTypeId },
    );
    if (seq !== rawBatchLoadSeq) return;
    const allowed = new Set(warehouseIds);
    const candidates = extractRawBatches(resp.data)
      .filter((b) => rawBatchAvailable(b) > 0)
      // workflow 模式: 只保留本道声明的原料类型 (防呆 Rule 3: 收敛选择, 不让操作员选错原料)。
      .filter((b) => !useWorkflowRaw || (b.materialTypeId != null && wfRawTypeIds.has(b.materialTypeId)));
    // 后端 ensureRawMaterialWarehouse 强制要求非空 warehouseId 且属于 RAW/LOGISTICS/WORKSHOP,
    // 否则保存必 409 "只能从原料仓/物流仓/生产仓领用"。不落仓(null warehouseId)的批次一律
    // 不提供选择 —— 提供了也是选完就被后端拒绝的死路 (fool-proof-design Rule 5: 不做 dead-end)。
    rawBatchExcludedNoWarehouseCount.value = candidates.filter((b) => !b.warehouseId).length;
    rawBatchOptions.value = candidates.filter((b) => !!b.warehouseId && allowed.has(b.warehouseId));
  } catch (err) {
    if (seq !== rawBatchLoadSeq) return;
    rawBatchOptions.value = [];
    ElMessage.error(err instanceof Error ? err.message : t('production.process_data_table.text_ef0f35dcbab0'));
  } finally {
    if (seq === rawBatchLoadSeq) rawBatchLoading.value = false;
  }
}

// -------------------------------------------------------------------------
// Helpers
// -------------------------------------------------------------------------

/** Returns today as YYYY-MM-DD (local time). */
function todayStr(): string {
  const d = new Date();
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

function portSelectionMode(port?: WorkflowPortDescriptor): PortSelectionMode {
  return port?.selectionGroupMode ?? 'ALL_REQUIRED';
}

/**
 * 本端口是否根本没有选择余地。
 *
 * 选择组里只有它一个时, “选用”是个假选择 —— 不选就交不了, 选了也没别的可选。
 * 却要求用户先点一下才能填数量, 白多一步。单投入/单产出是绝大多数工序的常态。
 */
function portHasNoAlternative(port?: WorkflowPortDescriptor): boolean {
  if (!port?.selectionGroupId) return true;
  const siblings = [...(props.workflowContext?.inputs ?? []), ...outputPorts.value]
    .filter((candidate) => candidate.selectionGroupId === port.selectionGroupId);
  return siblings.length <= 1;
}

function portSelectedByDefault(port?: WorkflowPortDescriptor): boolean {
  return portHasNoAlternative(port) || portSelectionMode(port) === 'ALL_REQUIRED';
}

function portSelectionDisabled(port?: WorkflowPortDescriptor): boolean {
  return portHasNoAlternative(port) || portSelectionMode(port) === 'ALL_REQUIRED';
}

/** 没有选择余地时直接不渲染复选框 —— 一个永远勾上、永远置灰的控件只是噪声。 */
function showPortSelector(port?: WorkflowPortDescriptor): boolean {
  return !portSelectionDisabled(port);
}

function portSelectionSummary(port?: WorkflowPortDescriptor): string {
  if (!port?.selectionGroupId) return t('production.process_data_table.text_1cfe6c0a6062');
  const modeLabel: Record<PortSelectionMode, string> = {
    ALL_REQUIRED: t('production.process_data_table.text_1cfe6c0a6062'),
    EXACTLY_ONE: t('production.process_data_table.text_631ee7f88d6c'),
    AT_LEAST_ONE: t('production.process_data_table.text_887fea5f19df'),
    OPTIONAL: t('production.process_data_table.text_537352400c49'),
  };
  return `${port.selectionGroupLabel || t('production.process_data_table.text_bf0f7973e38f')} · ${modeLabel[portSelectionMode(port)]}`;
}

function portById(portId?: string): WorkflowPortDescriptor | undefined {
  if (!portId) return undefined;
  return [...(props.workflowContext?.inputs ?? []), ...outputPorts.value]
    .find((port) => port.workflowPortId === portId);
}

function materialOptionsForPort(portId?: string): Array<{ value: string; label: string }> {
  const port = portById(portId);
  if (!port) return [];
  const allowed = new Set(port.allowedSkuIds?.length ? port.allowedSkuIds : [port.skuId]);
  const seen = new Set<string>();
  return rawBatchOptions.value.flatMap((batch) => {
    const materialTypeId = batch.materialTypeId;
    if (!materialTypeId || !allowed.has(materialTypeId) || seen.has(materialTypeId)) return [];
    seen.add(materialTypeId);
    return [{
      value: materialTypeId,
      label: batch.materialName || batch.materialTypeName || materialTypeId,
    }];
  });
}


function selectMaterialForInput(item: MaterialInputTotalLine, materialTypeId: string): void {
  const option = materialOptionsForPort(item.workflowPortId)
    .find((candidate) => candidate.value === materialTypeId);
  item.materialTypeId = materialTypeId;
  item.materialName = option?.label || materialTypeId;
}

function setPortSelected(
  row: SheetRow,
  port: WorkflowPortDescriptor | undefined,
  selected: boolean,
): void {
  if (!port || portSelectionDisabled(port)) return;
  const groupId = port.selectionGroupId;
  const update = (line: { workflowPortId?: string; selected: boolean }): void => {
    const candidate = portById(line.workflowPortId);
    if (!candidate) return;
    if (portSelectionMode(port) === 'EXACTLY_ONE'
      && candidate.selectionGroupId === groupId) {
      line.selected = false;
    }
    if (candidate.workflowPortId === port.workflowPortId) line.selected = selected;
  };
  row.materialInputTotals.forEach(update);
  row.upstreamSources.forEach(update);
  row.multiOutputs.forEach(update);
}

function selectedWorkflowPortIds(row: SheetRow): Set<string> {
  return new Set([
    ...row.materialInputTotals.filter((line) => line.selected).map((line) => line.workflowPortId || ''),
    ...row.upstreamSources.filter((line) => line.selected).map((line) => line.workflowPortId || ''),
    ...row.multiOutputs.filter((line) => line.selected).map((line) => line.workflowPortId || ''),
  ].filter(Boolean));
}

function selectionGroupReason(row: SheetRow, direction: 'INPUT' | 'OUTPUT'): string | null {
  const ports = direction === 'INPUT' ? (props.workflowContext?.inputs ?? []) : outputPorts.value;
  const explicitGroups = new Map<string, WorkflowPortDescriptor[]>();
  ports.forEach((port) => {
    if (!port.selectionGroupId) return;
    explicitGroups.set(port.selectionGroupId, [...(explicitGroups.get(port.selectionGroupId) ?? []), port]);
  });
  const selectedIds = selectedWorkflowPortIds(row);
  for (const groupPorts of explicitGroups.values()) {
    const first = groupPorts[0];
    const mode = portSelectionMode(first);
    const selectedCount = groupPorts.filter((port) => selectedIds.has(port.workflowPortId)).length;
    const defaultMin = mode === 'OPTIONAL' ? 0 : mode === 'ALL_REQUIRED' ? groupPorts.length : 1;
    const defaultMax = mode === 'EXACTLY_ONE' ? 1 : groupPorts.length;
    const min = first.selectionGroupMinSelections ?? defaultMin;
    const max = first.selectionGroupMaxSelections ?? defaultMax;
    if (selectedCount >= min && selectedCount <= max) continue;
    const label = first.selectionGroupLabel || (direction === 'INPUT' ? '投入关系' : '产出关系');
    if (mode === 'ALL_REQUIRED') return t('production.process_data_table.selection_all_0cd8d283fc68', { label, direction: direction === 'INPUT' ? t('production.processiocomparison.label_21477bfd41fb') : t('production.plans_list.text_4c97f9db086d') });
    if (mode === 'EXACTLY_ONE') return t('production.process_data_table.selection_exactly_one_df42024f717f', { label, selected: selectedCount });
    if (mode === 'AT_LEAST_ONE') return t('production.process_data_table.selection_at_least_one_dfc0f0f02392', { label });
    return t('production.process_data_table.selection_at_most_8eb7d5a17f4c', { label, max, selected: selectedCount });
  }
  return null;
}

function blankRow(): SheetRow {
  // Default daterange fields to [today, today] for each daterange col in this process.
  const today = todayStr();
  const daterangeDefaults: Record<string, [string, string]> = {};
  for (const col of cols.value) {
    if (col.type === 'daterange') {
      daterangeDefaults[col.key] = [today, today];
    }
  }
  return {
    // Native demo prepares exactly one target row; subsequent operator-created rows
    // must retain the normal generated id and never collide with `${runKey}:pN`.
    clientRowId: props.nativeClientRowId && rows.value.length === 0
      ? props.nativeClientRowId
      : genClientRowId(props.processCode),
    batchNumber: null,
    rowStatus: 'UNSAVED',
    savedSnapshot: null,
    submissionStatus: null,
    materialized: false,
    persistedOutputUnit: processUnits.value.outputUnit,
    blockingMessage: null,
    stockShortage: null,
    inputAllocations: [],
    interimSettledAt: null,
    saving: false,
    deleting: false,
    fields: { ...daterangeDefaults },
    productionDate: todayStr(),
    rawBatchId: '',
    rawBatchQty: null,
    materialInputTotals: workflowRawInputs.value.map((port): MaterialInputTotalLine => ({
      materialTypeId: port.skuId,
      materialName: port.materialName || port.skuId,
      quantity: null,
      unit: workflowPortDisplayUnit(port) || processUnits.value.inputUnit,
      workflowPortId: port.workflowPortId || undefined,
      materialNodeId: port.materialNodeId || undefined,
      selected: portSelectedByDefault(port),
    })),
    legacyExplicitRawInput: false,
    blendReason: '',
    blendNote: '',
    upstreamBatch: '',
    finishedInputKg: null,
    upstreamSemiFinished: false,
    upstreamFinishedGoods: false,
    upstreamSources: initWorkflowUpstreamSources(),
    laborSegments: [],
    potCount: 1,
    potRawKgs: [],
    laborExpanded: false,
    mixExpanded: workflowUpstreamInputs.value.length > 1 || hasMixedWorkflowInputs.value,
    multiOutputs: initMultiOutputs(),
  };
}

/**
 * Workflow 单/多产出统一按当前工序产出端口初始化 N 条产出条目。产品、单位和成品类型
 * 只读取端口；操作员只录实际数量、时间和副产事实。legacy 工序仍返回空数组。
 */
function initMultiOutputs(): MultiOutputLine[] {
  if (!isPortOutputMode.value) return [];
  const { rowPorts, inlineByproductPorts, hostPortId } = outputPartition.value;
  return rowPorts.map((p): MultiOutputLine => ({
    workflowPortId: p.workflowPortId,
    materialNodeId: p.materialNodeId ?? '',
    productTypeId: p.skuId,
    materialName: p.materialName || `(未命名 SKU: ${p.skuId})`,
    unit: workflowPortDisplayUnit(p),
    gramsPerUnit: p.gramsPerUnit ?? null,
    finished: p.finished === true,
    isByproduct: p.byproduct === true,
    isDefective: p.defective === true,
    isRework: p.rework === true,
    required: p.required === true,
    selected: portSelectedByDefault(p),
    quantity: null,
    startTime: '',
    endTime: '',
    workerCount: 1,
    boundByproducts: p.workflowPortId === hostPortId
      ? inlineByproductPorts.map((bp) => boundByproductFromPort(bp))
      : [],
    byproductQuantity: null,
    byproductUnit: byproductReportingUnit.value,
    byproductUnitPrice: null,
    // 工艺版本选了固定比例 → 报工时自动带出 (仍可改, 后端改了留记录)
    costAllocationRatio: fixedRatioAllocation.value ? (p.fixedCostShare ?? null) : null,
    workflowFixedCostShare: fixedRatioAllocation.value ? (p.fixedCostShare ?? null) : null,
    batchNumber: null,
  }));
}

/**
 * 由画布的不良品/副产端口造一条待填条目 —— SKU/单位只读, 数量与回收单价留空等人填。
 *
 * 角色随端口带过来, 界面逐条打 tag（owner 2026-09-01：两类一起填, 底层分类）。
 */
function boundByproductFromPort(port: WorkflowPortDescriptor): BoundByproductLine {
  return {
    workflowPortId: port.workflowPortId,
    materialNodeId: port.materialNodeId ?? '',
    productTypeId: port.skuId,
    materialName: port.materialName || `(未命名 SKU: ${port.skuId})`,
    unit: workflowPortDisplayUnit(port),
    quantity: null,
    unitPrice: null,
    role: boundOutputRoleOf(port),
  };
}

function sourceIdentity(port?: WorkflowPortDescriptor): Pick<UpstreamRef, 'workflowPortId' | 'materialNodeId' | 'skuId'> {
  return port ? {
    workflowPortId: port.workflowPortId || undefined,
    materialNodeId: port.materialNodeId || undefined,
    skuId: port.skuId || undefined,
  } : {};
}

function blankUpstreamSource(port?: WorkflowPortDescriptor, selected = portSelectedByDefault(port)): SelectableUpstreamRef {
  return { sourceBatchNumber: '', feedQuantityKg: 0, selected, ...sourceIdentity(port) };
}

function initWorkflowUpstreamSources(): SelectableUpstreamRef[] {
  return workflowUpstreamInputs.value.map((port) => blankUpstreamSource(port));
}

function sourcePort(src: UpstreamRef, fallbackIndex?: number): WorkflowPortDescriptor | undefined {
  return workflowUpstreamInputs.value.find((port) => port.workflowPortId === src.workflowPortId)
    || workflowUpstreamInputs.value.find((port) => port.skuId === src.skuId)
    || (fallbackIndex != null ? workflowUpstreamInputs.value[fallbackIndex] : undefined);
}

function hydrateUpstreamSources(sources: UpstreamRef[] | undefined): SelectableUpstreamRef[] {
  if (!sources?.length) return initWorkflowUpstreamSources();
  const hydrated = sources.map((source, index) => {
    const port = sourcePort(source, index);
    return { ...sourceIdentity(port), ...source, selected: true };
  });
  for (const port of workflowUpstreamInputs.value) {
    if (!hydrated.some((source) => source.workflowPortId === port.workflowPortId)) {
      hydrated.push(blankUpstreamSource(port));
    }
  }
  return hydrated;
}

function submittedUpstreamSources(row: SheetRow): UpstreamRef[] {
  return row.upstreamSources.filter((source) => source.selected).map((source, index) => {
    const port = sourcePort(source, index);
    const { selected: _selected, ...requestSource } = source;
    return { ...sourceIdentity(port), ...requestSource };
  });
}

function singleWorkflowSourceIdentity(): Pick<UpstreamRef, 'workflowPortId' | 'materialNodeId' | 'skuId'> {
  return sourceIdentity(workflowUpstreamInputs.value[0]);
}

function hydrateRow(view: ProcessSheetRowView): SheetRow {
  const p = view.payload;
  const row = blankRow();
  row.clientRowId = view.clientRowId;
  row.batchNumber = view.batchNumber;
  row.rowStatus = view.rowStatus;
  row.submissionStatus = view.submissionStatus ?? null;
  row.materialized = view.materialized === true;
  row.persistedOutputUnit = p.outputUnit || p.unit || processUnits.value.outputUnit;
  row.interimSettledAt = view.interimSettledAt ?? null;
  row.productionDate = p.processDate || todayStr();
  row.blendReason = p.blendRatio?.reason ?? '';
  row.blendNote = p.blendRatio?.note ?? '';

  if (isXiuYou.value) {
    const explicitRaw = p.rawMaterialInputs?.[0];
    row.legacyExplicitRawInput = explicitRaw != null && !(p.materialInputTotals?.length);
    row.rawBatchId = explicitRaw?.materialBatchId ?? '';
    row.rawBatchQty = explicitRaw?.quantity ?? null;
    if (p.materialInputTotals?.length) {
      const savedLines = p.materialInputTotals.map((item): MaterialInputTotalLine => {
        const port = workflowRawInputs.value.find((candidate) =>
          candidate.workflowPortId === item.workflowPortId || candidate.skuId === item.materialTypeId,
        );
        return {
          ...item,
          materialName: port?.materialName || item.materialTypeId,
          unit: port ? (workflowPortDisplayUnit(port) || item.unit) : item.unit,
          selected: true,
        };
      });
      const savedByPort = new Map(savedLines.map((line) => [line.workflowPortId, line]));
      row.materialInputTotals = workflowRawInputs.value.map((port) => savedByPort.get(port.workflowPortId) ?? ({
          materialTypeId: port.skuId,
          materialName: port.materialName || port.skuId,
          quantity: null,
          unit: workflowPortDisplayUnit(port) || processUnits.value.inputUnit,
          workflowPortId: port.workflowPortId || undefined,
          materialNodeId: port.materialNodeId || undefined,
          selected: portSelectedByDefault(port),
        }));
      savedLines.forEach((line) => {
        if (!row.materialInputTotals.some((candidate) => candidate.workflowPortId === line.workflowPortId)) {
          row.materialInputTotals.push(line);
        }
      });
    }
    row.fields['output'] = p.outputQuantity ?? null;
    // SP-G G3c: 副产 hydrate (修油)
    const bp0 = p.byproducts?.[0];
    if (bp0) {
      row.fields['byproductQty']   = bp0.quantity ?? null;
      row.fields['byproductPrice'] = bp0.unitPrice ?? null;
    }
  }
  if (isSingleUpstream.value) {
    // 焯水 + 滚揉: 结构相同 (before → inputQuantity, after → outputQuantity)
    row.upstreamBatch = p.upstreamSources?.[0]?.sourceBatchNumber ?? '';
    row.upstreamSemiFinished = p.upstreamSources?.[0]?.semiFinished ?? false;
    row.upstreamFinishedGoods = p.upstreamSources?.[0]?.finishedGoods ?? false;
    row.fields['before'] = p.inputQuantity ?? null;
    row.fields['after'] = p.outputQuantity ?? null;
    // SP-G G3c: 副产 hydrate (焯水 + 滚揉)
    const bp0 = p.byproducts?.[0];
    if (bp0) {
      row.fields['byproductQty']   = bp0.quantity ?? null;
      row.fields['byproductPrice'] = bp0.unitPrice ?? null;
    }
  }
  if (isQuSheTou.value) {
    // 去舌苔: output + scrap → input 反推. inputQuantity = scrap + output.
    row.upstreamBatch = p.upstreamSources?.[0]?.sourceBatchNumber ?? '';
    row.upstreamSemiFinished = p.upstreamSources?.[0]?.semiFinished ?? false;
    row.upstreamFinishedGoods = p.upstreamSources?.[0]?.finishedGoods ?? false;
    row.fields['output'] = p.outputQuantity ?? null;
    // scrap = inputQuantity - outputQuantity (反推恢复, 若无法恢复则留 null)
    const inp = p.inputQuantity ?? null;
    const out = p.outputQuantity ?? null;
    row.fields['scrap'] = inp != null && out != null ? inp - out : null;
  }
  if (isShuZhi.value || isGenericUpstream.value) {
    if (isMultiSource.value) {
      row.upstreamSources = hydrateUpstreamSources(p.upstreamSources);
    } else {
      row.upstreamBatch = p.upstreamSources?.[0]?.sourceBatchNumber ?? '';
      row.upstreamSemiFinished = p.upstreamSources?.[0]?.semiFinished ?? false;
      row.upstreamFinishedGoods = p.upstreamSources?.[0]?.finishedGoods ?? false;
    }
    row.fields['input'] = p.inputQuantity ?? null;
    row.fields['output'] = p.outputQuantity ?? null;
    // 锅数(potCount)是 熟制 专属 UI (isShuZhi 才渲染 v-if), generic 也镜像 hydrate 无害
    // (值存在但不渲染, isMultiSource 混锅面板对 generic 同样可用不含锅数录入)。
    row.potCount = p.potCount ?? 1;
    row.potRawKgs = (p.potRawKgs ?? []).map((v) => v);
  }
  if (isQidiao.value) {
    if (isMultiSource.value) {
      row.upstreamSources = hydrateUpstreamSources(p.upstreamSources);
    } else {
      row.upstreamBatch = p.upstreamSources?.[0]?.sourceBatchNumber ?? '';
      row.upstreamSemiFinished = p.upstreamSources?.[0]?.semiFinished ?? false;
      row.upstreamFinishedGoods = p.upstreamSources?.[0]?.finishedGoods ?? false;
      // 手填投入量必须回填, 否则重开草稿会退回"按批次可用量"而悄悄改掉已录的投入。
      row.finishedInputKg = p.upstreamSources?.[0]?.feedQuantityKg ?? null;
    }
    // 成品报工只恢复两项事实；入库、剩余和重量始终重新派生，禁止把历史手填字段当真值。
    row.fields['actualProd'] = p.outputQuantity ?? null;
    row.fields['sample'] = p.sampleRetainQuantity ?? 0;
  }
  row.laborSegments = (p.laborSegments ?? []).map((s) => ({ ...s }));

  // Workflow 单产出也使用与多产出相同的端口行；旧顶层字段回填到唯一产出行。
  if (isPortOutputMode.value && !isMultiOutput.value && row.multiOutputs[0]) {
    const line = row.multiOutputs[0];
    const segment = p.laborSegments?.[0];
    const byproduct = p.byproducts?.[0];
    line.quantity = p.outputQuantity ?? null;
    line.startTime = segment?.startTime ?? '';
    line.endTime = segment?.endTime ?? '';
    line.workerCount = segment?.workerCount ?? 1;
    line.byproductQuantity = byproduct?.quantity ?? null;
    line.byproductUnit = byproduct?.unit || byproductReportingUnit.value;
    line.byproductUnitPrice = byproduct?.unitPrice ?? null;
    line.costAllocationRatio = p.costAllocationRatio ?? null;
    line.batchNumber = view.batchNumber;
  }

  // Generic date / daterange fields
  const today = todayStr();
  for (const col of cols.value) {
    if (col.type === 'date' && !(col.key in row.fields)) {
      row.fields[col.key] = null;
    }
    if (col.type === 'daterange') {
      // Payload stores daterange as [start, end] array under col.key.
      // Try to recover it; fall back to [today, today] for older rows that
      // predate the daterange feature (they had a scalar string or null).
      const stored = p[col.key as keyof typeof p];
      if (Array.isArray(stored) && stored.length === 2) {
        row.fields[col.key] = [String(stored[0]), String(stored[1])];
      } else if (typeof stored === 'string' && stored) {
        // Legacy single-date value: treat as both start and end.
        row.fields[col.key] = [stored, stored];
      } else {
        row.fields[col.key] = [today, today];
      }
    }
  }

  // G2 自定义字段: 从 payload.customFields 回填 (mirror isQidiao 的 payloadFields 回填模式)。
  // 只回填当前 enabled 的字段 key —— 若某字段后来被工序设置里关闭 (enabled=false), 值仍在
  // 后端 row_payload.customFields 里但本组件不再渲染对应列, 也就不回填 (重新启用后再次可见)。
  const savedCustomFields = p.customFields as Record<string, unknown> | undefined;
  if (savedCustomFields) {
    for (const def of enabledCustomFields.value) {
      if (def.key in savedCustomFields) {
        row.fields[def.key] = savedCustomFields[def.key] as string | number | null;
      }
    }
  }
  // 从服务端载入的行按定义就是"已存"的 —— 快照必须在这里落, 否则 rowIsDirty 会拿它去和
  // 一张空行比, 于是**一打开就被判成有未保存内容**, 正是本次要消灭的那种假拦截。
  row.savedSnapshot = rowContentKey(row);
  return row;
}

/**
 * 2B.2 多产出: base clientRowId 内的产出序号 (`${base}#${i}` → i)。非多产出行/无 `#` → -1
 * (兜底排最前, 理论不出现 —— 多产出组员必带 `#`)。
 */
function multiOutputMemberIndex(clientRowId: string): number {
  const idx = clientRowId.lastIndexOf('#');
  if (idx < 0) return -1;
  const n = Number(clientRowId.slice(idx + 1));
  return Number.isFinite(n) ? n : -1;
}

/**
 * 2B.2: 由一个已持久化的多产出成员行 view 还原一条 MultiOutputLine。品名/单位/成品|半成品
 * 优先取「当前」workflow 端口 (workflowPortId 匹配) —— 若该端口后来被重新配置/删除
 * (skuResolved=false 或端口消失), 退回 payload 里保存的原值, 不崩溃 (fool-proof Rule 5)。
 */
function multiOutputLineFromView(view: ProcessSheetRowView): MultiOutputLine {
  const p = view.payload;
  const portId = p.workflowPortId || '';
  const port = portId ? outputPorts.value.find((op) => op.workflowPortId === portId) : undefined;
  const segment = p.laborSegments?.[0];
  const { inlineByproductPorts, hostPortId } = outputPartition.value;
  // 画布绑了副产就按绑定的那几条回填 (按名字认回已保存的数量/单价), 手填那对字段留空;
  // 没绑才走原来的「payload 里第一条副产 = 手填值」。二选一, 与录入侧同一个判据。
  const boundByproducts = portId === hostPortId
    ? inlineByproductPorts.map((bp) => {
        const base = boundByproductFromPort(bp);
        const saved = p.byproducts?.find((b) => b.name === base.materialName);
        return { ...base, quantity: saved?.quantity ?? null, unitPrice: saved?.unitPrice ?? null };
      })
    : [];
  const manualByproduct = boundByproducts.length > 0 ? undefined : p.byproducts?.[0];
  return {
    workflowPortId: portId,
    materialNodeId: port?.materialNodeId ?? p.materialNodeId ?? '',
    productTypeId: p.productTypeId,
    materialName: port?.materialName || p.productTypeId,
    unit: port ? workflowPortDisplayUnit(port) : (p.unit || p.outputUnit || ''),
    gramsPerUnit: port?.gramsPerUnit ?? null,
    finished: port ? port.finished === true : p.finished === true,
    isByproduct: port ? port.byproduct === true : false,
    isDefective: port ? port.defective === true : false,
    isRework: port ? port.rework === true : false,
    required: port?.required ?? true,
    selected: true,
    quantity: p.outputQuantity ?? null,
    startTime: segment?.startTime ?? '',
    endTime: segment?.endTime ?? '',
    workerCount: segment?.workerCount ?? 1,
    boundByproducts,
    byproductQuantity: manualByproduct?.quantity ?? null,
    byproductUnit: manualByproduct?.unit || byproductReportingUnit.value,
    byproductUnitPrice: manualByproduct?.unitPrice ?? null,
    costAllocationRatio: p.costAllocationRatio ?? null,
    batchNumber: view.batchNumber,
  };
}

/**
 * 2B.2: 把后端 GET rows 返回的扁平行列表按多产出组归组显示。一次多产出报工在后端拆成
 * N 个持久化行 (clientRowId = `${base}#0..N-1`, 首行 #0 承载全部实际投入), 前端把它们
 * 合并还原成**一条** SheetRow (row.multiOutputs = N 项), 而不是 N 条独立的表格行 ——
 * 否则操作员会看到"同一次报工"被拆成好几行, 且再保存会因 clientRowId 不是 base 而对不上。
 * 非多产出行 (payload.multiOutputMember 不为 true) 原样走既有 hydrateRow, 不受影响。
 */
function buildDisplayRows(views: ProcessSheetRowView[]): SheetRow[] {
  if (!isMultiOutput.value) return views.map(hydrateRow);

  const groups = new Map<string, ProcessSheetRowView[]>();
  const singles: ProcessSheetRowView[] = [];
  for (const v of views) {
    const isMember = v.payload?.multiOutputMember === true;
    const base = isMember ? (v.payload.multiOutputBaseRowId || v.clientRowId.split('#')[0]) : null;
    if (!base) {
      singles.push(v);
      continue;
    }
    const arr = groups.get(base) ?? [];
    arr.push(v);
    groups.set(base, arr);
  }

  const result: SheetRow[] = singles.map(hydrateRow);
  for (const [base, members] of groups) {
    const sorted = [...members].sort(
      (a, b) => multiOutputMemberIndex(a.clientRowId) - multiOutputMemberIndex(b.clientRowId),
    );
    const first = sorted[0]; // #0 承载全部实际投入 (carryInputs=true, 见后端 synthesizeOutputRequest)
    // 用 base 覆盖 clientRowId 复用既有 hydrateRow 还原输入侧字段 (上游/原料/工时/自定义字段等,
    // 与单产出完全一致的逻辑) —— 再保存时 buildRequest 发的 clientRowId 就是这个 base。
    const row = hydrateRow({ ...first, clientRowId: base });
    const savedOutputs = sorted.map(multiOutputLineFromView);
    const savedByPort = new Map(savedOutputs.map((line) => [line.workflowPortId, line]));
    row.multiOutputs = initMultiOutputs().map((line) => {
      const saved = savedByPort.get(line.workflowPortId);
      return saved ? { ...saved, workflowFixedCostShare: line.workflowFixedCostShare ?? null } : line;
    });
    savedOutputs.forEach((line) => {
      if (!row.multiOutputs.some((candidate) => candidate.workflowPortId === line.workflowPortId)) {
        row.multiOutputs.push(line);
      }
    });
    result.push(row);
  }
  return result;
}

// -------------------------------------------------------------------------
// Rows state
// -------------------------------------------------------------------------
// Initialise empty; the watch below populates rows once the async fetch in
// the parent (ProcessSheet.vue → loadAll → getRows) resolves and the
// initialRows prop arrives.  Without a watch, rows was set ONCE at setup()
// time when initialRows was still [] (the fetch hadn't returned yet).
const rows = ref<SheetRow[]>([]);
const rowScopeKey = computed(() =>
  `${props.factoryId}|${props.planId}|${props.productTypeId}|${props.processCode}|${props.processOrder}`,
);
let lastRowScopeKey = '';

function normalizeInitialRows(value: ProcessSheetRowView[] | null | undefined): ProcessSheetRowView[] {
  return Array.isArray(value) ? value : [];
}

// Re-hydrate saved rows whenever the parent delivers them.
// Guard: only apply when rows is still in its initial-load state (all
// UNSAVED rows means no user edits yet), so we don't clobber a row the
// user has already started filling in after the sheet was opened.
watch(
  () => [rowScopeKey.value, props.initialRows] as const,
  ([scopeKey, incoming]) => {
    const normalizedIncoming = normalizeInitialRows(incoming);
    if (scopeKey !== lastRowScopeKey) {
      lastRowScopeKey = scopeKey;
      rows.value = buildDisplayRows(normalizedIncoming);
      return;
    }

    // Same plan/process: if the user has already added unsaved rows, don't overwrite them.
    // This keeps in-progress edits safe while still clearing rows when the drawer is reused
    // for another plan/process.
    const hasUserEdits = rows.value.some((r) => r.rowStatus === 'UNSAVED');
    if (hasUserEdits && rows.value.length > 0) return;
    rows.value = buildDisplayRows(normalizedIncoming);
  },
  { immediate: true, deep: false },
);

function addRow() {
  if (addRowBlockedReason.value) {
    ElMessage({ message: addRowBlockedReason.value, type: 'warning', duration: 0, showClose: true });
    return;
  }
  rows.value.push(blankRow());
}

// -------------------------------------------------------------------------
// 已小结行折叠 (BY_STOCK 小结后转结到批次，计划保持开放)
// -------------------------------------------------------------------------

/** 已小结 (interimSettledAt != null): 只读，默认折叠。 */
const settledRows = computed(() => rows.value.filter((r) => r.interimSettledAt != null));
function isReadOnlyRow(row: SheetRow): boolean {
  return row.submissionStatus === 'LEGACY' || row.materialized;
}
const historicalRows = computed(() => rows.value.filter((r) =>
  r.interimSettledAt == null && isReadOnlyRow(r),
));
/** 未小结 (interimSettledAt == null): 正常可编辑。 */
const activeRows  = computed(() => rows.value.filter((r) =>
  r.interimSettledAt == null && !isReadOnlyRow(r),
));

/** 已小结区块展开状态 (默认折叠 → 操作员看到干净的录入界面)。 */
const settledExpanded = ref(false);

/** 格式化小结时间 (ISO-8601 → "YYYY-MM-DD HH:mm")。 */
function formatSettledAt(iso: string | null): string {
  if (!iso) return '';
  return iso.replace('T', ' ').slice(0, 16);
}

/**
 * 已小结行的产出摘要 (单行文字)。
 * 按工序类型提取最关键的一个数字给操作员一眼看清楚。
 */
function settledRowSummary(row: SheetRow): string {
  // 2B.2 多产出: 单产出的 row.fields['output']/['after'] 从未被填 (多产出录入在 row.multiOutputs
  // 里), 用逐产出摘要取代, 而不是落进下面任何 archetype 分支返回误导性的 "—"。
  if (isMultiOutput.value) {
    return row.multiOutputs
      .map((o) => `${o.materialName} ${o.quantity ?? '—'}${o.unit}`)
      .join(' + ');
  }
  if (isXiuYou.value) {
    const out = row.fields['output'];
    return formatHistoricalProcessOutput(out as number | null, row);
  }
  if (isSingleUpstream.value) {
    const after = row.fields['after'];
    return formatHistoricalProcessOutput(after as number | null, row);
  }
  if (isQuSheTou.value) {
    const out = row.fields['output'];
    return formatHistoricalProcessOutput(out as number | null, row);
  }
  if (isShuZhi.value) {
    const out = row.fields['output'];
    return formatHistoricalProcessOutput(out as number | null, row);
  }
  if (isQidiao.value) {
    const n = finishedActualQuantity(row);
    return t('production.process_data_table.settled_actual_output_488417395e6a', { quantity: n ?? '—', unit: displayProcessUnit(processUnits.value.outputUnit) || t('production.process_data_table.missing_unit_3d818c80449b') });
  }
  return '—';
}

function formatHistoricalProcessOutput(quantity: number | null, row: SheetRow): string {
  if (quantity == null) return '—';
  const target = processUnits.value.outputUnit.trim().toLowerCase();
  if (target === 'kg' || target === '千克' || target === '公斤') {
    const normalized = normalizeMassQuantityForReporting(Number(quantity), row.persistedOutputUnit);
    return formatProcessOutput(normalized.quantity, normalized.unit || processUnits.value.outputUnit);
  }
  return formatProcessOutput(quantity, processUnits.value.outputUnit);
}

// -------------------------------------------------------------------------
// Auto-calc helpers
// -------------------------------------------------------------------------
/** 反推投入量: scrap + output. 去舌苔专用. */
function calcReverseInput(row: SheetRow): number | null {
  const scrap = (row.fields['scrap'] as number) ?? null;
  const output = (row.fields['output'] as number) ?? null;
  if (scrap == null || output == null) return null;
  return scrap + output;
}

function singleSourceUsage(row: SheetRow): number {
  if (isSingleUpstream.value) return (row.fields['before'] as number) ?? 0;
  if (isQuSheTou.value) return calcReverseInput(row) ?? 0;
  if (isShuZhi.value || isGenericUpstream.value) return (row.fields['input'] as number) ?? 0;
  if (isQidiao.value) return effectiveFinishedInputKg(row) ?? 0;
  return 0;
}

/**
 * 成品工序不再要求操作员重复填写「使用重量」。选中的上游来源本身就是本次要结转的
 * WIP/SFI/FG 库存，因此以该来源当前可用量作为实际投入；计数单位只有在 SKU 已配置
 * 标准克重时才允许折算。任何无法可靠解析的来源均返回 null，由正式报工入口 fail-closed。
 */
function sourceAvailableKg(
  quantity: number,
  unit: string | null | undefined,
  gramsPerUnit?: number | null,
): number | null {
  if (!Number.isFinite(quantity) || quantity <= 0) return null;
  const normalized = (unit || processUnits.value.inputUnit).trim().toLowerCase();
  if (normalized === 'kg' || normalized === '千克') return quantity;
  if (normalized === 'g' || normalized === '克') return quantity / 1000;
  if (isCountUnit(unit)) return boxAvailableKg(quantity, gramsPerUnit);
  return null;
}

function resolvedFinishedInputKg(row: SheetRow): number | null {
  if (!row.upstreamBatch) return null;
  if (row.upstreamFinishedGoods) {
    const source = fgOptions.value.find((item) => item.batchNumber === row.upstreamBatch);
    return source ? sourceAvailableKg(fgAvailable(source), source.unit, source.gramsPerUnit) : null;
  }
  if (row.upstreamSemiFinished) {
    const source = sfiOptions.value.find((item) => item.intermediateBatchNo === row.upstreamBatch);
    return source ? sourceAvailableKg(sfiAvailable(source), source.unit, source.gramsPerUnit) : null;
  }
  const source = props.upstreamItems.find((item) => item.batchNumber === row.upstreamBatch);
  return source ? sourceAvailableKg(source.remaining, source.unit) : null;
}

/**
 * 成品工序本次实际投入量: 操作员填了就以填的为准, 没填则沿用所选上游批次的可用量。
 * (2026-07-30 Steve 拍板: 投入不一定等于上一道产出, 以实填为准, 填错走盘点纠正。)
 */
function effectiveFinishedInputKg(row: SheetRow): number | null {
  if (row.finishedInputKg != null && row.finishedInputKg > 0) return row.finishedInputKg;
  return resolvedFinishedInputKg(row);
}

/** 实填超过所选批次可用量时的提示文案; null = 无需提示。只提示不阻断。 */
function finishedInputOverAvailableHint(row: SheetRow): string | null {
  if (!isQidiao.value || isMultiSource.value) return null;
  const entered = row.finishedInputKg;
  if (entered == null || entered <= 0) return null;
  const available = resolvedFinishedInputKg(row);
  if (available == null || entered <= available) return null;
  return t('production.process_data_table.text_7ff3b948304a', { value1: String(entered), value2: String(available) });
}

/**
 * 缺口 06: 本行带份额主料的实际投料 —— 原料总量行 + 已选上游来源, 端口份额取自工艺端口。
 * 与后端 BlendRatioCheck.enforceProcessSheet 收集的是同一批投入。
 */
function blendInputs(row: SheetRow): BlendLineInput[] {
  const lines: BlendLineInput[] = row.materialInputTotals
    .filter((item) => item.selected)
    .map((item) => {
      const port = portById(item.workflowPortId);
      return {
        id: item.workflowPortId || item.materialTypeId,
        name: item.materialName || item.materialTypeId,
        share: port?.inputShareRatio ?? null,
        shareHidden: isProcessSecretHidden(port, 'inputShareRatio'),
        quantity: item.quantity,
        unit: item.unit,
        gramsPerUnit: port?.gramsPerUnit ?? null,
      };
    });
  for (const source of row.upstreamSources) {
    if (!source.selected || !source.workflowPortId || source.automaticRework) continue;
    const port = portById(source.workflowPortId);
    lines.push({
      id: source.workflowPortId,
      name: port?.materialName || source.skuId || source.workflowPortId,
      share: port?.inputShareRatio ?? null,
      shareHidden: isProcessSecretHidden(port, 'inputShareRatio'),
      quantity: source.feedQuantityKg,
      unit: (port && workflowPortDisplayUnit(port)) || processUnits.value.inputUnit,
      gramsPerUnit: port?.gramsPerUnit ?? null,
    });
  }
  return lines;
}

function blendEvaluation(row: SheetRow): BlendEvaluation {
  return evaluateBlend(blendInputs(row));
}

function formalSubmitBlockedReason(row: SheetRow): string | null {
  if (props.upstreamSubmissionReady === false) {
    return props.upstreamSubmissionMessage
      || t('production.process_data_table.text_9fbec187d6d1', { value1: String(upstreamProcessName.value) });
  }
  const blendBlocked = blendReasonBlockedReason(blendEvaluation(row), row.blendReason, row.blendNote);
  if (blendBlocked) return blendBlocked;
  if (requiresManualCostAllocation(row) && !usesUnchangedFixedRatio(row)) {
    const activeOutputs = row.multiOutputs.filter((output) => output.selected && output.quantity != null && output.quantity > 0);
    if (activeOutputs.some((output) => output.costAllocationRatio == null || output.costAllocationRatio <= 0)) {
      return t('production.process_data_table.text_22c92710dcd3');
    }
    const totalRatio = activeOutputs.reduce((sum, output) => sum + (output.costAllocationRatio || 0), 0);
    if (Math.abs(totalRatio - 100) > 0.01) return t('production.process_data_table.text_b6881d1d2904', { value1: String(Number(totalRatio.toFixed(4))) });
  }
  if (!isQidiao.value || isMultiSource.value) return null;
  const inputKg = effectiveFinishedInputKg(row);
  if (inputKg != null && inputKg > 0) return null;
  return t('production.process_data_table.text_1cede4c0740f');
}

/** Mirrors the inputQuantity selected by buildRequest, for pre-save pot validation/preview. */
function potInputQuantity(row: SheetRow): number {
  if (isXiuYou.value) return usesAutoMaterialTotals(row) ? materialInputTotalKg(row) : (row.rawBatchQty ?? 0);
  if (isMultiSource.value) {
    const totalFeed = row.upstreamSources
      .filter((source) => source.selected)
      .reduce((sum, source) => sum + (source.feedQuantityKg || 0), 0);
    if (isSingleUpstream.value) return (row.fields['before'] as number) ?? totalFeed;
    if (isQuSheTou.value) return calcReverseInput(row) ?? totalFeed;
    if (isShuZhi.value || isGenericUpstream.value) return (row.fields['input'] as number) ?? totalFeed;
    if (isQidiao.value) return totalFeed;
  }
  return singleSourceUsage(row);
}

function calcYield(row: SheetRow): number | null {
  let input: number | null = null;
  let output: number | null = null;

  if (isXiuYou.value) {
    input = usesAutoMaterialTotals(row) ? materialInputTotalKg(row) : row.rawBatchQty;
    output = (row.fields['output'] as number) ?? null;
  } else if (isMultiSource.value) {
    input = row.upstreamSources
      .filter((source) => source.selected)
      .reduce((sum, src) => sum + (src.feedQuantityKg || 0), 0);
    output = (row.fields['output'] as number) ?? null;
  } else if (isSingleUpstream.value) {
    // 焯水 + 滚揉: before/after 字段
    input = (row.fields['before'] as number) ?? null;
    output = (row.fields['after'] as number) ?? null;
  } else if (isQuSheTou.value) {
    // 去舌苔: 分母是反推投入量 (scrap + output), 分子是 output
    input = calcReverseInput(row);
    output = (row.fields['output'] as number) ?? null;
  } else if (isShuZhi.value || isGenericUpstream.value) {
    input = (row.fields['input'] as number) ?? null;
    output = (row.fields['output'] as number) ?? null;
  }
  if (input == null || input === 0 || output == null) return null;
  return Math.round((output / input) * 10000) / 100;
}

function calcTotalHours(row: SheetRow): number {
  return row.laborSegments.reduce((sum, seg) => {
    if (!seg.startTime || !seg.endTime) return sum;
    const [sh, sm] = seg.startTime.split(':').map(Number);
    const [eh, em] = seg.endTime.split(':').map(Number);
    const rawMinutes = (eh * 60 + em) - (sh * 60 + sm);
    const minutes = rawMinutes < 0 ? rawMinutes + 24 * 60 : rawMinutes;
    return sum + (minutes / 60) * (seg.workerCount || 0);
  }, 0);
}

function outputLineTotalHours(line: MultiOutputLine): number {
  if (!line.startTime || !line.endTime) return 0;
  const [sh, sm] = line.startTime.split(':').map(Number);
  const [eh, em] = line.endTime.split(':').map(Number);
  if (![sh, sm, eh, em].every(Number.isFinite)) return 0;
  const rawMinutes = (eh * 60 + em) - (sh * 60 + sm);
  const minutes = rawMinutes < 0 ? rawMinutes + 24 * 60 : rawMinutes;
  return (minutes / 60) * Math.max(1, line.workerCount || 1);
}

function outputLineYield(row: SheetRow, line: MultiOutputLine): number | null {
  const outputWeightKg = outputLineWeightKg(line);
  const inputWeightKg = reportingInputWeightKg(row);
  if (outputWeightKg != null && inputWeightKg != null && inputWeightKg > 0) {
    return Math.round((outputWeightKg / inputWeightKg) * 10000) / 100;
  }
  const comparableInput = reportingInputQuantityForUnit(row, line.unit);
  if (comparableInput == null || comparableInput <= 0 || line.quantity == null) return null;
  return Math.round((line.quantity / comparableInput) * 10000) / 100;
}

/**
 * 出成率算不出来的原因。
 *
 * 同单位工序(只→只、kg→kg)是纯比值, 不需要任何规格。只有投入与产出
 * 单位不同时才需要桥: 两边各自知道"一个单位多少克", 才能比。
 * 缺这个桥时绝不能拿两个不同量纲的数相除 —— 那会产出一个看起来很正常、
 * 实际没有物理意义的百分比。
 */
function outputLineYieldBlocker(row: SheetRow, line: MultiOutputLine): string | null {
  if (outputLineYield(row, line) != null) return null;
  if (line.quantity == null) return null;
  // 投入还没录时算不出来只是"还没填", 与单位无关 —— 这时弹"去设置每单位重量"是误导
  const inputFilled = reportingInputFacts(row).some((fact) => fact.quantity > 0);
  if (!inputFilled) return null;
  const inputUnit = displayProcessUnit(processUnits.value.inputUnit);
  const outputUnit = displayProcessUnit(line.unit);
  if (!inputUnit || !outputUnit || sameUnit(inputUnit, outputUnit)) return null;
  return t('production.process_data_table.yield_weight_required_ba6a0504f0a3', { inputUnit, outputUnit, material: line.materialName });
}

// ---- 当场补「每单位重量」----------------------------------------------
// 跑去产品管理页找到那个 SKU、开完整表单、改一个数、再回来重新填报工 ——
// 这个往返比要补的那个数本身贵得多。报工时只缺这一个字段, 就就地改掉。
const specDialog = ref<{
  visible: boolean;
  productTypeId: string;
  materialName: string;
  unit: string;
  gramsPerUnit: number | null;
  saving: boolean;
}>({ visible: false, productTypeId: '', materialName: '', unit: '', gramsPerUnit: null, saving: false });

function openSpecDialog(line: MultiOutputLine): void {
  specDialog.value = {
    visible: true,
    productTypeId: line.productTypeId,
    materialName: line.materialName,
    unit: displayProcessUnit(line.unit),
    gramsPerUnit: line.gramsPerUnit,
    saving: false,
  };
}

async function saveSpec(): Promise<void> {
  const draft = specDialog.value;
  if (!draft.productTypeId) return;
  if (draft.gramsPerUnit == null || draft.gramsPerUnit <= 0) {
    ElMessage.warning(t('production.process_data_table.text_d6da624b6f19'));
    return;
  }
  draft.saving = true;
  try {
    await put(`/${props.factoryId}/product-types/${draft.productTypeId}`, {
      gramsPerUnit: draft.gramsPerUnit,
    });
    // 就地回写所有引用该 SKU 的产出行, 出成率立刻重算, 不用刷页
    rows.value.forEach((row) => {
      row.multiOutputs?.forEach((line: MultiOutputLine) => {
        if (line.productTypeId === draft.productTypeId) line.gramsPerUnit = draft.gramsPerUnit;
      });
    });
    ElMessage.success(t('production.process_data_table.text_6d52c9b24756', { value1: String(draft.materialName), value2: String(draft.unit) }));
    draft.visible = false;
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : t('production.process_data_table.text_6309a3bb5ba4'));
  } finally {
    draft.saving = false;
  }
}

function outputLineLaborSegments(line: MultiOutputLine): LaborSegment[] | undefined {
  if (!line.startTime || !line.endTime) return undefined;
  return [{ startTime: line.startTime, endTime: line.endTime, workerCount: Math.max(1, line.workerCount || 1) }];
}

/**
 * 本条产出行要提交的副产明细。
 *
 * 二选一 (`byproductEntryMode`):
 * - `BOUND`  画布绑定 —— 逐条发, **名字用画布上那个 SKU 的真名**。后端
 *   `ByproductBatchMaterializer.matchDeclaration` 按名字认 BOM 里的副产声明,
 *   喂真名比喂占位串 '副产' 能匹配到更多情况, 也让多副产彼此分得开。
 * - `MANUAL` 没绑 —— 沿用原来那对手填字段, 名字仍是占位串 '副产' (行为逐字不变)。
 *
 * ⛔ 两套不并存: 并存就是同一个事实有两份, 一定会漂。
 */
function outputLineByproducts(line: MultiOutputLine): ProcessSheetByproduct[] | undefined {
  if (byproductEntryMode(line) === 'BOUND') {
    const filled = line.boundByproducts.filter((bp) => bp.quantity != null && bp.quantity > 0);
    if (filled.length === 0) return undefined;
    return filled.map((bp) => ({
      name: bp.materialName,
      quantity: bp.quantity as number,
      unit: bp.unit,
      ...(bp.unitPrice != null ? { unitPrice: bp.unitPrice } : {}),
    }));
  }
  if (line.byproductQuantity == null || line.byproductQuantity <= 0) return undefined;
  return [{
    name: '副产',
    quantity: line.byproductQuantity,
    unit: line.byproductUnit,
    ...(line.byproductUnitPrice != null ? { unitPrice: line.byproductUnitPrice } : {}),
  }];
}

function calcRemaining(row: SheetRow): number | null {
  // For SAVED rows with a batchNumber: look up in own-process inventory.
  // This is the authoritative value and matches what the 半成品库存 table shows.
  if (row.rowStatus === 'SAVED' && row.batchNumber && props.ownInventoryItems?.length) {
    const inv = props.ownInventoryItems.find((b) => b.batchNumber === row.batchNumber);
    if (inv != null) return inv.remaining;
  }
  // Fallback for single-source upstream unsaved rows: derive from selected source.
  if (isSingleSource.value) {
    if (row.upstreamFinishedGoods) {
      const fg = fgOptions.value.find((f) => f.batchNumber === row.upstreamBatch);
      return fg ? fgAvailable(fg) : null;
    }
    if (row.upstreamSemiFinished) {
      const sfi = sfiOptions.value.find((s) => s.intermediateBatchNo === row.upstreamBatch);
      return sfi ? sfiAvailable(sfi) : null;
    }
    const inv = props.upstreamItems.find((b) => b.batchNumber === row.upstreamBatch);
    return inv ? inv.remaining : null;
  }
  return null;
}

// -------------------------------------------------------------------------
// 成品报工派生值：SKU/Workflow 单位与净重是唯一真值。
// -------------------------------------------------------------------------

const finishedOutputPort = computed(() => {
  const port = props.workflowContext?.output ?? null;
  return port?.finished ? port : null;
});

function finishedActualQuantity(row: SheetRow): number | null {
  const value = row.fields['actualProd'];
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function finishedSampleQuantity(row: SheetRow): number {
  const value = row.fields['sample'];
  return typeof value === 'number' && Number.isFinite(value) ? value : 0;
}

function finishedInboundQuantity(row: SheetRow): number | null {
  const actual = finishedActualQuantity(row);
  if (actual == null) return null;
  return Math.max(0, actual - finishedSampleQuantity(row));
}

function quantityWeightKg(quantity: number | null, unit: string, gramsPerUnit: number | null): number | null {
  if (quantity == null) return null;
  const normalized = normalizedReportingUnit(unit);
  if (normalized === 'kg') return quantity;
  if (normalized === 'g') return quantity / 1000;
  if (gramsPerUnit == null || gramsPerUnit <= 0) return null;
  return quantity * gramsPerUnit / 1000;
}

function normalizedReportingUnit(unit: string): string {
  const normalized = unit.trim().toLowerCase();
  if (normalized === '千克' || normalized === '公斤') return 'kg';
  if (normalized === '克') return 'g';
  return normalized;
}

function canConvertOutputToKg(line: MultiOutputLine): boolean {
  const unit = normalizedReportingUnit(line.unit);
  return unit === 'kg' || unit === 'g' || (line.gramsPerUnit != null && line.gramsPerUnit > 0);
}

/** 每个已报产出的比例仍是工艺上的固定份额 (只报了部分产出时后端在已报产出间归一, 不要求合计 100)。 */
function usesUnchangedFixedRatio(row: SheetRow): boolean {
  const active = row.multiOutputs.filter((o) => o.selected && o.quantity != null && o.quantity > 0);
  return fixedRatioAllocation.value && active.length > 0 && active.every((o) =>
    o.workflowFixedCostShare != null && o.costAllocationRatio != null
      && Math.abs(o.costAllocationRatio - o.workflowFixedCostShare) <= 0.01);
}

function requiresManualCostAllocation(row: SheetRow): boolean {
  const selectedOutputs = row.multiOutputs.filter((line) => line.selected);
  if (selectedOutputs.length <= 1) return false;
  // 固定比例: 比例框常显 (带出工艺份额, 可改)
  if (fixedRatioAllocation.value) return true;
  if (selectedOutputs.every(canConvertOutputToKg)) return false;
  const dimensions = new Set(selectedOutputs.map((line) => {
    const unit = normalizedReportingUnit(line.unit);
    return unit === 'kg' || unit === 'g' ? 'mass' : unit;
  }));
  return dimensions.size > 1;
}

function reportingInputFacts(row: SheetRow): Array<{ quantity: number; unit: string; gramsPerUnit: number | null }> {
  if (usesAutoMaterialTotals(row)) {
    return row.materialInputTotals
      .filter((item) => item.selected && item.quantity != null && item.quantity > 0)
      .map((item) => {
        const port = workflowRawInputs.value.find((candidate) =>
          candidate.workflowPortId === item.workflowPortId || candidate.skuId === item.materialTypeId,
        );
        return { quantity: item.quantity!, unit: item.unit, gramsPerUnit: port?.gramsPerUnit ?? null };
      });
  }
  if (isMultiSource.value) {
    return row.upstreamSources
      .filter((source) => source.selected && source.feedQuantityKg > 0)
      .map((source) => {
        const port = sourcePort(source);
        return {
          quantity: source.feedQuantityKg,
          unit: sourcePortUnit(source),
          gramsPerUnit: port?.gramsPerUnit ?? null,
        };
      });
  }
  const quantity = potInputQuantity(row);
  const port = workflowUpstreamInputs.value[0];
  return quantity > 0 ? [{
    quantity,
    unit: port ? workflowPortDisplayUnit(port) : processUnits.value.inputUnit,
    gramsPerUnit: port?.gramsPerUnit ?? null,
  }] : [];
}

function reportingInputWeightKg(row: SheetRow): number | null {
  const facts = reportingInputFacts(row);
  if (!facts.length) return null;
  let total = 0;
  for (const fact of facts) {
    const weight = quantityWeightKg(fact.quantity, fact.unit, fact.gramsPerUnit);
    if (weight == null) return null;
    total += weight;
  }
  return total;
}

function reportingInputQuantityForUnit(row: SheetRow, unit: string): number | null {
  const target = normalizedReportingUnit(unit);
  const facts = reportingInputFacts(row);
  if (!facts.length || facts.some((fact) => normalizedReportingUnit(fact.unit) !== target)) return null;
  return facts.reduce((sum, fact) => sum + fact.quantity, 0);
}

function finishedWeightKg(row: SheetRow, inbound = false): number | null {
  const quantity = inbound ? finishedInboundQuantity(row) : finishedActualQuantity(row);
  return quantityWeightKg(
    quantity,
    processUnits.value.outputUnit,
    finishedOutputPort.value?.gramsPerUnit ?? null,
  );
}

function formattedWeight(value: number | null): string {
  if (value == null) return t('production.process_data_table.text_bc540703165e');
  return `${Number(value.toFixed(6))} kg`;
}

function unitNetWeightText(): string {
  const unit = processUnits.value.outputUnit;
  if (unit.trim().toLowerCase() === 'kg' || unit.trim() === '千克') return t('production.process_data_table.text_e03b5d92525d');
  const grams = finishedOutputPort.value?.gramsPerUnit;
  return grams != null && grams > 0 ? t('production.process_data_table.text_b46fe31d74f1', { value1: String(Number(grams.toFixed(3))), value2: String(unit) }) : t('production.process_data_table.text_2861c7b89565');
}

function outputLineWeightKg(line: MultiOutputLine): number | null {
  return quantityWeightKg(line.quantity, line.unit, line.gramsPerUnit);
}

function outputLinePrecision(line: MultiOutputLine): number {
  return line.finished && line.unit.trim().toLowerCase() !== 'kg' && line.unit.trim() !== '千克' ? 0 : 6;
}

/**
 * 把一行的产出端口整理成 ProcessOutputTable 要的视图模型。
 *
 * 所有派生值都在这里算完 —— 卡片模式和表格模式传同一份进去, 就不可能再像以前那样
 * 一边有必填标识和出成率说明、另一边没有。
 */
/**
 * 表格要渲染的产出行。
 *
 * 🔴 owner 2026-09-01：「不良品产出和副产是一起填写的……底层逻辑会分类」。
 * 于是**三类填在同一块区**：副产/不良品本来就在（它们是宿主行的副产明细），
 * 回料这一轮搬进来 —— 但它**仍然是一条独立的产出条目**：
 *
 *   ⛔ 不把它转成 BoundByproductLine（那会让它走 `material_batches`，成本直接丢）
 *   ✅ 只把它从「独立成行」改成「渲染在宿主行的那块区里」，值仍写回自己的
 *      MultiOutputLine，`row.multiOutputs` 一个字节没动
 *
 * ⚠️ 判据：提交负载必须与搬动前逐字相同（见 defectiveSharesByproductEntry.spec.ts）。
 */
function outputViews(row: SheetRow): OutputLineView[] {
  const all = outputViewsAll(row);
  const reworkViews = all.filter((view) => isReworkLine(view.line));
  const rowViews = all.filter((view) => !isReworkLine(view.line));
  if (reworkViews.length === 0) return rowViews;
  // 没有主产出行时不静默丢掉回料 —— 与副产 orphanNotice 同一条纪律: 它得看得见。
  if (rowViews.length === 0) return reworkViews;
  return rowViews.map((view, index) => (index === 0
    ? { ...view, inlineReworkViews: reworkViews }
    : view));
}

/**
 * 每条产出条目的派生值。⚠️ 只决定**怎么显示**，
 * ⛔ 不动 `row.multiOutputs` —— 提交负载、校验、批次号回填全读那个数组。
 */
function outputViewsAll(row: SheetRow): OutputLineView[] {
  return row.multiOutputs.map((line): OutputLineView => {
    const port = portById(line.workflowPortId);
    const yieldRate = outputLineYield(row, line);
    return {
      line,
      selectorVisible: showPortSelector(port),
      selectorDisabled: portSelectionDisabled(port),
      unitLabel: displayProcessUnit(line.unit),
      byproductUnitLabel: displayProcessUnit(line.byproductUnit),
      quantityPrecision: outputLinePrecision(line),
      yieldText: yieldRate == null ? '—' : `${yieldRate.toFixed(2)}%`,
      blocker: outputLineYieldBlocker(row, line),
      byproductMode: byproductEntryMode(line),
      totalHoursText: outputLineTotalHours(line).toFixed(2),
      specLabel: line.finished && line.gramsPerUnit != null && line.gramsPerUnit > 0
        ? `${Number(line.gramsPerUnit.toFixed(3))}g/${displayProcessUnit(line.unit)}`
        : null,
      weightHint: line.finished
        ? (outputLineWeightKg(line) == null
            ? t('production.process_data_table.text_bc540703165e')
            : t('production.process_data_table.text_dc5a4563d38f', { value1: String(formattedWeight(outputLineWeightKg(line))) }))
        : null,
      inlineReworkViews: [],
    };
  });
}

/** 本行的投入里有没有真能选的端口 —— 全都没得选时「选用」整列不占位。 */
function anyInputSelector(row: SheetRow): boolean {
  return row.materialInputTotals.some((item) => showPortSelector(portById(item.workflowPortId)));
}

/** 子组件只知道端口 id; 选用状态的联动规则仍然留在这里 (EXACTLY_ONE 互斥等)。 */
function onOutputPortToggle(row: SheetRow, portId: string, selected: boolean): void {
  setPortSelected(row, portById(portId), selected);
}

/**
 * 14c (2026-11-14 F006 QA-3MIX): 回料与主产出同在「至少选一个」组 → 回料默认不选用。
 * 操作员在回料那格填了数量, 意图就是要它入账 —— 自动选用。
 *
 * ⛔ 互相替代 (EXACTLY_ONE) 组不自动选: 那会顺手取消主产出, 由操作员自己勾;
 *    这时「填了数量却没选用」由 rowCompletenessReason 明确拦下, 不静默丢。
 */
function onOutputQuantityChange(row: SheetRow, portId: string, quantity: number | null): void {
  if (quantity == null || quantity <= 0) return;
  const line = row.multiOutputs.find((candidate) => candidate.workflowPortId === portId);
  const port = portById(portId);
  if (!line || line.selected || !port || portSelectionMode(port) === 'EXACTLY_ONE') return;
  setPortSelected(row, port, true);
}

function fieldPrecision(key: string): number {
  if (!isQidiao.value || (key !== 'actualProd' && key !== 'sample')) return 2;
  const unit = processUnits.value.outputUnit.trim().toLowerCase();
  return unit === 'kg' || unit === '千克' ? 6 : 0;
}

/**
 * 这一行要不要用「Workflow 原料端口自动生成投入行」这套。
 *
 * <h3>🔴 2026-08-02: 去掉 isXiuYou 前置 —— 它让多输入工序永远提交不了</h3>
 *
 * <p>原来是 {@code isXiuYou.value && workflowRawInputs.length > 0 && ...}，
 * 即<b>原料投入区块只在 xiuyou 这个 archetype 下渲染</b>。而
 * {@link selectionGroupReason} 的校验<b>不分 archetype</b>，照样去数 workflow 上
 * 未选中的 RAW_MATERIAL 端口 —— 于是：
 *
 * <p>六膳门酱鸭腿第 2 道「熟制」有 4 个输入端口在同一选择组
 * （1 个 SEMI_FINISHED 缓化鸭腿 + 3 个 RAW_MATERIAL 生抽/老抽/五香粉），archetype 是
 * {@code shuzhi} → 3 条原料行<b>一条都不渲染</b>，界面上没有任何可勾可填的东西；
 * 而按钮被「"实际投入"至少选择 1 项，当前尚未选择」<b>永久禁用</b>。
 * 横幅还明写着「需要原料：生抽、老抽、五香粉」—— 告诉你要填，却不给你地方填。
 *
 * <p>第 1 道（单 RAW_MATERIAL）与第 3 道（单 SEMI_FINISHED）没事，是因为它们各只有
 * 一个端口 → {@code portHasNoAlternative} 为真 → {@code portSelectedByDefault}
 * 直接置 selected，绕过了这道门。<b>只有混合多输入的工序卡死。</b>
 *
 * <p>判据回到 Workflow 本身：<b>只要这道工序在 workflow 上挂了原料端口，就该能录原料</b>，
 * 与它被归到哪个 archetype 无关。archetype 是「录入表格显示哪几列」的排版概念，
 * 早于 workflow 端口模型，本就不该拿来决定「能不能录一类必填输入」。
 *
 * <p>⛔ 刻意<b>不</b>动 {@code potInputQuantity} / 出成率那两处的 isXiuYou 分支：
 * 第 2 道的出成率分母是<b>上游投入</b>（140kg），调料是额外投入不进分母。
 * 那两处按 archetype 分叉是对的。
 */
function usesAutoMaterialTotals(row: SheetRow): boolean {
  return workflowRawInputs.value.length > 0 && !row.legacyExplicitRawInput;
}

function submittedMaterialInputTotals(row: SheetRow): MaterialInputTotal[] {
  return row.materialInputTotals
    .filter((item) => item.selected && item.quantity != null && item.quantity > 0)
    .map(({ materialName: _materialName, selected: _selected, quantity, ...item }) => ({ ...item, quantity: quantity! }));
}

function materialInputTotalKg(row: SheetRow): number {
  // Workflow 原料端口可能同时使用 g / kg；页面汇总必须与后端库存分摊使用同一质量口径。
  // 非质量维度保留旧兼容值，正式提交仍由后端按端口快照做最终校验与换算。
  return reportingInputWeightKg(row)
    ?? submittedMaterialInputTotals(row).reduce((sum, item) => sum + item.quantity, 0);
}

function upstreamWarning(row: SheetRow): string | null {
  if (isSingleSource.value) {
    const usage = singleSourceUsage(row);
    if (row.upstreamFinishedGoods) {
      // ①c FG 投料 max 守卫: 计数单位(盒装)成品经每盒克重折算 kg 可投量; kg 源按原 kg 比较。
      const fg = fgOptions.value.find((f) => f.batchNumber === row.upstreamBatch);
      if (!fg) return null;
      if (isCountUnit(fg.unit)) return countUnitFeedWarning(fg.unit, fg.gramsPerUnit, fgAvailable(fg), usage, t('production.process_data_table.text_b0c088af9fb4'));
      if (usage > fgAvailable(fg)) return t('production.process_data_table.usage_exceeds_finished_dd3706cf763f', { usage, inputUnit: processUnits.value.inputUnit, available: fgAvailable(fg), unit: fg.unit || 'kg' });
      return null;
    }
    if (row.upstreamSemiFinished) {
      // SFI 投料 max 守卫: 计数单位(盒装)半成品经每盒克重折算; kg 源按原 kg 比较。
      const sfi = sfiOptions.value.find((s) => s.intermediateBatchNo === row.upstreamBatch);
      if (!sfi) return null;
      if (isCountUnit(sfi.unit)) return countUnitFeedWarning(sfi.unit, sfi.gramsPerUnit, sfiAvailable(sfi), usage, t('production.process_data_table.text_8b635dcefe58'));
      if (usage > sfiAvailable(sfi)) return t('production.process_data_table.usage_exceeds_semi_finished_fed22824ab86', { usage, inputUnit: processUnits.value.inputUnit, available: sfiAvailable(sfi), unit: sfi.unit || 'kg' });
      return null;
    }
    const inv = props.upstreamItems.find((b) => b.batchNumber === row.upstreamBatch);
    if (!inv) return null;
    if (usage > inv.remaining) return t('production.process_data_table.usage_exceeds_inventory_966360b70596', { usage, inputUnit: processUnits.value.inputUnit, available: inv.remaining, unit: inv.unit || processUnits.value.inputUnit });
  }
  if (isMultiSource.value) {
    const warnings: string[] = [];
    for (const src of row.upstreamSources) {
      if (!src.selected) continue;
      const usage = src.feedQuantityKg;
      if (src.finishedGoods) {
        // ①c FG 投料 max 守卫: 计数单位(盒装)成品经每盒克重折算 kg 可投量; kg 源按原 kg 比较。
        const fg = fgOptions.value.find((f) => f.batchNumber === src.sourceBatchNumber);
        if (!fg) continue;
        if (isCountUnit(fg.unit)) {
          const w = countUnitFeedWarning(fg.unit, fg.gramsPerUnit, fgAvailable(fg), usage, src.sourceBatchNumber);
          if (w) warnings.push(w);
          continue;
        }
        if (usage > fgAvailable(fg)) {
          warnings.push(t('production.process_data_table.batch_exceeds_finished_b1551ae4887a', { batch: src.sourceBatchNumber, available: fgAvailable(fg), unit: fg.unit || 'kg' }));
        }
        continue;
      }
      if (src.semiFinished) {
        // SFI 投料 max 守卫: 计数单位(盒装)半成品经每盒克重折算; kg 源按原 kg 比较。
        const sfi = sfiOptions.value.find((s) => s.intermediateBatchNo === src.sourceBatchNumber);
        if (!sfi) continue;
        if (isCountUnit(sfi.unit)) {
          const w = countUnitFeedWarning(sfi.unit, sfi.gramsPerUnit, sfiAvailable(sfi), usage, src.sourceBatchNumber);
          if (w) warnings.push(w);
          continue;
        }
        if (usage > sfiAvailable(sfi)) {
          warnings.push(t('production.process_data_table.batch_exceeds_semi_finished_9b3f34d3a602', { batch: src.sourceBatchNumber, available: sfiAvailable(sfi), unit: sfi.unit || 'kg' }));
        }
        continue;
      }
      const inv = props.upstreamItems.find((b) => b.batchNumber === src.sourceBatchNumber);
      if (inv && usage > inv.remaining) {
        warnings.push(t('production.process_data_table.batch_exceeds_inventory_3f9d6d0e5d59', { batch: src.sourceBatchNumber, available: inv.remaining, unit: inv.unit || processUnits.value.inputUnit }));
      }
    }
    if (warnings.length) return warnings.join('; ');
  }
  // 2026-08-02: workflow 原料端口的校验放在 archetype 分支**之外**。
  // ⚠️ 第一版放进了 isMultiSource 分支, 而熟制只有 1 个上游端口 → 走的是 isSingleSource,
  //    那段代码根本没执行(prod 实测: 按钮解禁、报工成功, 但 row_payload 里没有
  //    materialInputTotals)。archetype 分支覆盖不全, 判据必须挂在「这行用不用自动原料行」上。
  if (usesAutoMaterialTotals(row)) {
    const missing = row.materialInputTotals.find(
      (item) => item.selected && (item.quantity == null || item.quantity <= 0));
    if (missing) return t('production.process_data_table.text_1596cb154624', { value1: String(missing.materialName) });
  }
  return null;
}

// -------------------------------------------------------------------------
// Save-disabled reason (fool-proof gate)
// -------------------------------------------------------------------------
function draftSaveDisabledReason(row: SheetRow): string | null {
  if (isReadOnlyRow(row)) return t('production.process_data_table.text_129e7f553984');
  if (row.submissionStatus === 'SUBMITTED') return t('production.process_data_table.text_a178b53e1815');
  if (unresolvedWorkflowRawInputs.value.length > 0) {
    return t('production.process_data_table.text_ec6205a94e1a');
  }
  return null;
}

function rowCompletenessReason(row: SheetRow): string | null {
  const draftReason = draftSaveDisabledReason(row);
  if (draftReason) return draftReason;
  if (isPortOutputMode.value && !row.productionDate) return t('production.process_data_table.text_988b27f1d00f');
  const inputGroupReason = selectionGroupReason(row, 'INPUT');
  if (inputGroupReason) return inputGroupReason;
  const outputGroupReason = selectionGroupReason(row, 'OUTPUT');
  if (outputGroupReason) return outputGroupReason;
  // 2B.2 多产出: 单产出字段(下方 'output'/'after'/'usedWeight'+sumBoxes 等)已被「多产出」录入块
  // 取代、不再渲染 —— 下方 `&& !isMultiOutput.value` 跳过那些"填了单产出输出吗"检查(它们永远
  // 是 null, 会永久卡住保存), 改用本函数末尾的多产出专属检查。输入侧完整性检查(上游批次/原料
  // 批次/投入重量等)照常执行, 不受影响 —— 多产出的投入分配方式与单产出完全一致。
  if (isXiuYou.value) {
    if (usesAutoMaterialTotals(row)) {
      const missing = row.materialInputTotals.find((item) => item.selected && (item.quantity == null || item.quantity <= 0));
      if (missing) return t('production.process_data_table.text_1596cb154624', { value1: String(missing.materialName) });
      // ⚠️ 超领**刻意只提示不阻断** —— 提示在录入行 (inputStockText, 超出时标红), 不进本函数。
      //
      // 防呆 Rule 1 的核心是「预先显示边界」, 这一点由录入行的「可用 X 单位」满足: 客户不会再
      // 像 2026-07-30 那样填完点「正式报工」才被后端告知「需要 1只, 可用 0只」。
      //
      // 但不能升级成 disable 保存, 因为 rawBatchOptions 为空**不等于**真的没货:
      //   · ensureConsumableWarehouseIds() 取不到仓库列表时 loadRawBatches 直接置 [] 并 return;
      //   · workflow 模式还按 wfRawTypeIds 客户端过滤 (raw-centric「影子锚点」那套), skuId
      //     对不上就整批过滤空。
      // 任一情况下硬闸会让报工**彻底提交不了**, 对仓管员来说比「后端告诉你缺料」更糟 —— 而且
      // 本文件已因缓存过期造成过一次假阳性拦截 (见 refreshSharedInventories 上方注释)。
      // 与 finishedInputOverAvailableHint (成品工序投入量) 同口径: Steve 拍板「以实填为准,
      // 账实差异由盘点纠正」。最终仍由后端 fail-closed (ProductionStockShortageException) 兜底。
    } else {
      if (!row.rawBatchId) return t('production.process_data_table.text_dc7ec7ed4bc0');
      if (row.rawBatchQty == null) return t('production.process_data_table.text_4ee95028306d');
    }
    if (!isPortOutputMode.value && (row.fields['output'] as number) == null) return t('production.process_data_table.text_ffb5bcbc0848');
  } else if (isMultiSource.value) {
    const selectedSources = row.upstreamSources.filter((source) => source.selected);
    if (selectedSources.length === 0 && workflowUpstreamInputs.value.length === 0) return t('production.process_data_table.text_99b968884c29');
    if (selectedSources.some((s) => !s.sourceBatchNumber || !s.feedQuantityKg)) return t('production.process_data_table.text_e20f174ad215');
    if (workflowUpstreamInputs.value.length > 0 && selectedSources.some((s) => !s.workflowPortId || !s.skuId)) {
      return t('production.process_data_table.text_e8216d8a8501');
    }
    if (isSingleUpstream.value) {
      const processLabel = ownProcessName.value;
      if ((row.fields['before'] as number) == null) return t('production.process_data_table.text_b3e1ea7a327b', { value1: String(processLabel) });
      if (!isPortOutputMode.value && (row.fields['after'] as number) == null) return t('production.process_data_table.text_15a6a6c6303a', { value1: String(processLabel) });
    } else if (isQuSheTou.value) {
      if (!isPortOutputMode.value) {
        if ((row.fields['scrap'] as number) == null) return t('production.process_data_table.text_7ffd6cebb82a');
        if ((row.fields['output'] as number) == null) return t('production.process_data_table.text_1fe89dbd2389');
      }
    } else if (isShuZhi.value || isGenericUpstream.value) {
      if (!isPortOutputMode.value && (row.fields['output'] as number) == null) return t('production.process_data_table.text_ffb5bcbc0848');
    } else if (isQidiao.value) {
      if (!isPortOutputMode.value && (finishedActualQuantity(row) ?? 0) <= 0) return t('production.process_data_table.text_d095412e80c3');
      if (!isPortOutputMode.value && finishedSampleQuantity(row) > (finishedActualQuantity(row) ?? 0)) {
        return t('production.process_data_table.text_25819891366f');
      }
    }
  } else if (isSingleSource.value) {
    if (!row.upstreamBatch) return t('production.process_data_table.text_5ef350043688', { value1: String(upstreamProcessName.value) });
    if (isSingleUpstream.value) {
      const processLabel = ownProcessName.value;
      if ((row.fields['before'] as number) == null) return t('production.process_data_table.text_b3e1ea7a327b', { value1: String(processLabel) });
      if (!isPortOutputMode.value && (row.fields['after'] as number) == null) return t('production.process_data_table.text_15a6a6c6303a', { value1: String(processLabel) });
    } else if (isQuSheTou.value) {
      if (!isPortOutputMode.value) {
        if ((row.fields['scrap'] as number) == null) return t('production.process_data_table.text_7ffd6cebb82a');
        if ((row.fields['output'] as number) == null) return t('production.process_data_table.text_1fe89dbd2389');
      }
    } else if (isShuZhi.value || isGenericUpstream.value) {
      if ((row.fields['input'] as number) == null) return t('production.process_data_table.text_5679d023de81');
      if (!isPortOutputMode.value && (row.fields['output'] as number) == null) return t('production.process_data_table.text_ffb5bcbc0848');
    } else if (isQidiao.value) {
      if (!isPortOutputMode.value && (finishedActualQuantity(row) ?? 0) <= 0) return t('production.process_data_table.text_d095412e80c3');
      if (!isPortOutputMode.value && finishedSampleQuantity(row) > (finishedActualQuantity(row) ?? 0)) {
        return t('production.process_data_table.text_25819891366f');
      }
    }
  }
  // 2B.2 多产出: required 端口必须填数量；可选端口允许留空且不会发送。
  if (isPortOutputMode.value) {
    if (row.multiOutputs.length === 0) return t('production.process_data_table.text_38b9b67746f5');
    const missing = row.multiOutputs.find((o) => o.selected && (o.quantity == null || o.quantity <= 0));
    if (missing) return t('production.process_data_table.text_ea1d4aefb71e', { value1: String(missing.materialName) });
    // 14c: 提交只发「已选用」的产出 —— 填了数量却没选用的会被过滤掉, 报工照样成功、库存不入账。
    // ⛔ 不许静默丢: 要么勾上, 要么清空数量。
    const unselectedFilled = row.multiOutputs.find((o) => !o.selected && o.quantity != null && o.quantity > 0);
    if (unselectedFilled) {
      return t('production.process_data_table.text_f70a9d96819d', { value1: String(unselectedFilled.materialName) });
    }
    const incompleteTime = row.multiOutputs.find((o) => o.selected && Boolean(o.startTime) !== Boolean(o.endTime));
    if (incompleteTime) return t('production.process_data_table.text_73b9dba890e3', { value1: String(incompleteTime.materialName) });
  }
  if (needsSeasoningInputKg.value) {
    try {
      buildEqualPotWeightsKg(
        potInputQuantity(row),
        processUnits.value.inputUnit,
        needsPotCount.value ? row.potCount : 1,
      );
    } catch (error) {
      return error instanceof Error ? error.message : t('production.process_data_table.text_e451262fa388');
    }
  }
  // 🔒 防呆 Rule 1 — 超投/单位不匹配 must-fix 不是 advisory: upstreamWarning() 命中时同样 disable 保存,
  // 不能只在提示区显示警告文字却仍放行保存(2026-07-02 GATE-HANDBACK 阻断项②)。
  const w = upstreamWarning(row);
  if (w) return w;
  return null;
}

function submitDisabledReason(row: SheetRow): string | null {
  return rowCompletenessReason(row) || formalSubmitBlockedReason(row);
}

// -------------------------------------------------------------------------
// Build request
// -------------------------------------------------------------------------
function buildRequest(row: SheetRow): ProcessSheetRowRequest & Record<string, unknown> {
  // 2B (BLOCKING fix): when this process carries a workflow output port, `finished`/`unit`
  // MUST come from the port — not the name-keyword archetype heuristic (processCode === 'qidiao'
  // / hardcoded 'kg'/'盒' below). Backend ProcessSheetServiceImpl#validateWorkflowRowIfApplicable
  // 409s (WORKFLOW_ROW_OUTPUT_KIND_MISMATCH / _UNIT_MISMATCH) when the saved row disagrees with
  // the port, which previously dead-ended the clerk on every save for any workflow whose
  // finishing process name isn't literally "气调" (or whose output unit isn't 'kg'/'盒').
  // Legacy rows (workflowContext null/undefined) are completely unaffected — same as before.
  const wfOutput = props.workflowContext?.output ?? null;
  const base: ProcessSheetRowRequest & Record<string, unknown> = {
    clientRowId: row.clientRowId,
    processCode: props.processCode,
    processOrder: props.processOrder,
    // 2026-08-02: 把真实工序名一起报上去。
    // 此前不带 → row_payload 里 processName 是 null → 「双出成率总览」的「工序」列
    // 回落到 ProcessSheet.vue 的 `工序${processOrder}`, prod 实测显示「工序1/工序2/工序3」,
    // 而同一个抽屉的 tab 上明明写着真名(出料/缓化、熟制、装箱)。
    // ⛔ 不能用 processCode 顶替 —— 那是内部 archetype 码(xiuyou/chaoshui/...), 多对一,
    //    正是 #2174 修掉的那种「拿标识符当名字」。processLabel 才是真名(见 props 注释)。
    processName: props.processLabel || undefined,
    productTypeId: wfOutput?.skuId || props.productTypeId,
    batchNumber: row.batchNumber ?? undefined,
    // ⭐ 气调成品批 (legacy archetype heuristic) — overridden below by the workflow port when present.
    finished: wfOutput ? wfOutput.finished === true : props.processCode === 'qidiao',
    outputQuantity: 0,
    inputUnit: processUnits.value.inputUnit,
    outputUnit: processUnits.value.outputUnit,
    unit: processUnits.value.outputUnit,
    seasoningStep: needsSeasoningInputKg.value,
    laborSegments: !isPortOutputMode.value && row.laborSegments.length ? row.laborSegments : undefined,
  };

  // Append daterange fields so the backend stores them in row_payload JSON.
  for (const col of cols.value) {
    if (col.type === 'daterange') {
      base[col.key] = row.fields[col.key] ?? null;
    }
  }

  // 跨天: 取本工序日期列(daterange)的开始日作 processDate →
  // 后端把成本报工(SEASONING/LABOR)归到该工序真实操作日 (非录入当天)。
  if (isPortOutputMode.value) {
    base.processDate = row.productionDate;
  } else {
    const dateCol = cols.value.find((c) => c.type === 'daterange' || c.type === 'date');
    if (dateCol) {
      const v = row.fields[dateCol.key];
      const start = Array.isArray(v) ? v[0] : (typeof v === 'string' ? v : null);
      if (start) base.processDate = start;
    }
  }

  if (isXiuYou.value) {
    if (usesAutoMaterialTotals(row)) {
      const totals = submittedMaterialInputTotals(row);
      base.materialInputTotals = totals.length ? totals : undefined;
      base.inputQuantity = totals.length ? materialInputTotalKg(row) : undefined;
    } else {
      base.rawMaterialInputs = [{ materialBatchId: row.rawBatchId, quantity: row.rawBatchQty! }];
      base.inputQuantity = row.rawBatchQty ?? undefined;
    }
    base.outputQuantity = (row.fields['output'] as number) ?? 0;
    // SP-G G3c: 副产 (修油 — 肥油等)
    const bpQty = (row.fields['byproductQty'] as number) ?? 0;
    if (bpQty > 0) {
      const bpPrice = (row.fields['byproductPrice'] as number) ?? undefined;
      base.byproducts = [{ name: '副产', quantity: bpQty, unit: 'kg', ...(bpPrice != null ? { unitPrice: bpPrice } : {}) }];
    }
  } else if (isMultiSource.value) {
    const totalFeed = row.upstreamSources
      .filter((source) => source.selected)
      .reduce((s, r) => s + (r.feedQuantityKg || 0), 0);
    base.upstreamSources = submittedUpstreamSources(row);

    if (isSingleUpstream.value) {
      const before = (row.fields['before'] as number) ?? totalFeed;
      base.inputQuantity = before;
      base.outputQuantity = (row.fields['after'] as number) ?? 0;
      const bpQty = (row.fields['byproductQty'] as number) ?? 0;
      if (bpQty > 0) {
        const bpPrice = (row.fields['byproductPrice'] as number) ?? undefined;
        base.byproducts = [{ name: '副产', quantity: bpQty, unit: 'kg', ...(bpPrice != null ? { unitPrice: bpPrice } : {}) }];
      }
    } else if (isQuSheTou.value) {
      const output = (row.fields['output'] as number) ?? 0;
      const scrap = (row.fields['scrap'] as number) ?? 0;
      const inputQty = scrap + output;
      base.inputQuantity = inputQty || totalFeed;
      base.outputQuantity = output;
    } else if (isShuZhi.value || isGenericUpstream.value) {
      base.inputQuantity = (row.fields['input'] as number) ?? totalFeed;
      base.outputQuantity = (row.fields['output'] as number) ?? 0;
    } else if (isQidiao.value) {
      const actualProd = finishedActualQuantity(row) ?? 0;
      base.inputQuantity = totalFeed || undefined;
      base.outputQuantity = actualProd;
      const sample = finishedSampleQuantity(row);
      if (sample > 0) {
        base.sampleRetainQuantity = Math.round(sample);
      }
      base.actualProd = actualProd;
      base.sample = sample;
      base.storage = finishedInboundQuantity(row);
      base.remainBox = finishedInboundQuantity(row);
      base.productWeight = finishedWeightKg(row);
      base.inboundWeight = finishedWeightKg(row, true);
    }
  } else if (isSingleUpstream.value) {
    // 焯水 + 滚揉: 结构相同. feedQuantityKg = before (领用量 = 投入量).
    // semiFinished: 单上游选了半成品库存 (SFI) → 后端 ③=F 纯 SFI 路径 (SAVED_SFI, 小结 SFI in/out)。
    // finishedGoods (①c): 单上游选了成品库存 (FG) → 后端小结 consumeForFeedStrict 严格扣减成品。
    base.upstreamSources = [{ sourceBatchNumber: row.upstreamBatch, feedQuantityKg: (row.fields['before'] as number) ?? 0, semiFinished: row.upstreamSemiFinished, finishedGoods: row.upstreamFinishedGoods, ...singleWorkflowSourceIdentity() }];
    base.inputQuantity = (row.fields['before'] as number) ?? undefined;
    base.outputQuantity = (row.fields['after'] as number) ?? 0;
    // SP-G G3c: 副产 (焯水/滚揉 — 肥油等)
    const bpQty = (row.fields['byproductQty'] as number) ?? 0;
    if (bpQty > 0) {
      const bpPrice = (row.fields['byproductPrice'] as number) ?? undefined;
      base.byproducts = [{ name: '副产', quantity: bpQty, unit: 'kg', ...(bpPrice != null ? { unitPrice: bpPrice } : {}) }];
    }
  } else if (isQuSheTou.value) {
    // 去舌苔: inputQuantity = scrap + output (反推); feedQuantityKg = 同 inputQuantity.
    const output = (row.fields['output'] as number) ?? 0;
    const scrap = (row.fields['scrap'] as number) ?? 0;
    const inputQty = scrap + output;
    // semiFinished: 去舌苔单上游选了半成品库存 (SFI) → 后端 ③=F 纯 SFI 路径。
    // finishedGoods (①c): 单上游选了成品库存 (FG) → 小结严格扣减成品。
    base.upstreamSources = [{ sourceBatchNumber: row.upstreamBatch, feedQuantityKg: inputQty, semiFinished: row.upstreamSemiFinished, finishedGoods: row.upstreamFinishedGoods, ...singleWorkflowSourceIdentity() }];
    base.inputQuantity = inputQty;
    base.outputQuantity = output;
  } else if (isShuZhi.value || isGenericUpstream.value) {
    const inputQty = (row.fields['input'] as number) ?? 0;
    base.upstreamSources = [{
      sourceBatchNumber: row.upstreamBatch,
      feedQuantityKg: inputQty,
      semiFinished: row.upstreamSemiFinished,
      finishedGoods: row.upstreamFinishedGoods,
      ...singleWorkflowSourceIdentity(),
    }];
    base.inputQuantity = inputQty;
    base.outputQuantity = (row.fields['output'] as number) ?? 0;
  } else if (isQidiao.value) {
    const actualProd = finishedActualQuantity(row) ?? 0;
    const inputKg = effectiveFinishedInputKg(row);
    base.upstreamSources = [{
      sourceBatchNumber: row.upstreamBatch,
      // 操作员可直接填本次实际投入量; 未填时沿用所选上游库存的实时可用量。
      // 正式报工前 formalSubmitBlockedReason 会保证这里绝不以 0/null 提交。
      feedQuantityKg: inputKg ?? 0,
      semiFinished: row.upstreamSemiFinished,
      finishedGoods: row.upstreamFinishedGoods,
      ...singleWorkflowSourceIdentity(),
    }];
    base.inputQuantity = inputKg ?? undefined;
    base.outputQuantity = actualProd;
    const sample = finishedSampleQuantity(row);
    if (sample > 0) {
      base.sampleRetainQuantity = Math.round(sample);
    }
    base.actualProd = actualProd;
    base.sample = sample;
    base.storage = finishedInboundQuantity(row);
    base.remainBox = finishedInboundQuantity(row);
    base.productWeight = finishedWeightKg(row);
    base.inboundWeight = finishedWeightKg(row, true);
  }

  // G2 自定义字段: 收集**启用**字段进 customFields map。后端按 WorkProcess.customFieldSchema
  // 白名单校验 key (在 schema 即放行, 不校验 value); 前端只对 enabledCustomFields 发 key,
  // 天然不会给未开启自定义字段的工序发多余 key。
  //
  // B (2026-07-09 让"清空"真生效): 启用字段**即使单元格为空也带上该 key (值发 null)**, 不再省略。
  //   与后端 mergeCustomFieldsFromPrior 的语义配合:
  //   - 启用字段清空 → 发 {key: null} → putAll 覆盖旧值成 null → 真清掉 ✅
  //   - 启用但未改的字段 → hydrateRow 已载入旧值, 原样回发 → 保留 ✅
  //   - 禁用字段 → 不在 enabledCustomFields, 仍缺席 → 后端保留旧值 (F2 不变) ✅
  //   若之前省略空值, 后端会把"缺席 key"当"保留旧值", 导致启用字段清不掉 (F2(b) 的 wart)。
  if (enabledCustomFields.value.length > 0) {
    const customFields: Record<string, unknown> = {};
    for (const def of enabledCustomFields.value) {
      const v = row.fields[def.key];
      // 空单元格显式发 null (可清空); 非空发原值。绝不省略启用字段的 key。
      customFields[def.key] = (v === undefined || v === '') ? null : v;
    }
    base.customFields = customFields;
  }

  // Workflow 端口在所有 archetype 分支之后再次覆盖，确保请求的 SKU 与三处单位只有一个来源。
  if (wfOutput?.unit) {
    base.productTypeId = wfOutput.skuId;
    base.inputUnit = processUnits.value.inputUnit;
    base.outputUnit = processUnits.value.outputUnit;
    base.unit = processUnits.value.outputUnit;
  }

  // 2B.2 多产出 (fan-out): 产品/端口由 workflow 产出端口固定 (只读), 操作员只填数量 — 覆盖
  // 掉上面任何 archetype 分支写的单产出 outputQuantity/unit/finished/productTypeId (backend
  // ProcessSheetServiceImpl 一看到 outputs.length>1 就直接走 saveMultiOutputRow 分支, 不再理会
  // 顶层这些字段; 顶层 outputQuantity 仅需满足 @NotNull, 这里发 Σquantity 作诚实展示值)。
  // 输入侧分配 (rawMaterialInputs/upstreamSources/inputQuantity/laborSegments 等, 上面各 archetype
  // 分支已按原逻辑填好) 原样发送不变 —— 后端首产出行(#0)承载全部实际投入, 一次全量扣减。
  if (isMultiOutput.value) {
    const submittedOutputs = row.multiOutputs.filter((o) => o.selected && o.quantity != null && o.quantity > 0);
    base.outputs = submittedOutputs.map((o) => {
      const productWeight = o.finished ? outputLineWeightKg(o) : null;
      return {
        productTypeId: o.productTypeId,
        workflowPortId: o.workflowPortId || undefined,
        materialNodeId: o.materialNodeId || undefined,
        quantity: o.quantity ?? 0,
        unit: o.unit || undefined,
        finished: o.finished,
        laborSegments: outputLineLaborSegments(o),
        byproducts: outputLineByproducts(o),
        ...(requiresManualCostAllocation(row) && o.costAllocationRatio != null
          ? { costAllocationRatio: o.costAllocationRatio }
          : {}),
        ...(productWeight != null ? { productWeight } : {}),
      };
    });
    // 顶层实际产量只代表 Workflow 主产出，不能把不同单位的产出相加。
    base.outputQuantity = submittedOutputs.find(
      (o) => o.workflowPortId === props.workflowContext?.output?.workflowPortId,
    )?.quantity ?? 0;
  } else if (isPortOutputMode.value && row.multiOutputs[0]) {
    // 单产出与多产出共用同一行编辑器，但继续发送旧顶层契约，保证历史后端兼容。
    const output = row.multiOutputs[0];
    const productWeight = output.finished ? outputLineWeightKg(output) : null;
    base.productTypeId = output.productTypeId;
    base.workflowPortId = output.workflowPortId || undefined;
    base.materialNodeId = output.materialNodeId || undefined;
    base.outputQuantity = output.quantity ?? 0;
    base.outputUnit = output.unit;
    base.unit = output.unit;
    base.finished = output.finished;
    base.laborSegments = outputLineLaborSegments(output);
    base.byproducts = outputLineByproducts(output);
    if (productWeight != null) base.productWeight = productWeight;
  }

  if (needsSeasoningInputKg.value) {
    const inputQuantity = Number(base.inputQuantity);
    base.potCount = needsPotCount.value ? row.potCount : 1;
    base.potRawKgs = buildEqualPotWeightsKg(
      inputQuantity,
      processUnits.value.inputUnit,
      needsPotCount.value ? row.potCount : 1,
    );
  }

  // 2026-08-02: workflow 原料端口的实际投入 —— 挂在 archetype 分支**之外**。
  //
  // ⚠️ 第一版加在 isMultiSource 分支里, 而熟制只有 1 个上游端口(缓化鸭腿) →
  //    它走的是 isSingleSource, 那段永远不执行。prod 实测的表现极具迷惑性:
  //    按钮解禁、报工成功、批次和出成率都对, **只有 materialInputTotals 静悄悄没进
  //    row_payload** —— 界面上完全看不出来。判据因此挂在「这行用不用自动原料行」,
  //    不挂在 archetype 分支上。
  //
  // xiuyou 分支自己已经写过 materialInputTotals + inputQuantity, 这里不覆盖它。
  // ⛔ 其他工序只补 materialInputTotals, **不动 inputQuantity** ——
  //    出成率分母是上游投入(如熟制的 140kg), 调料是额外投入, 计入分母会把出成率算错。
  if (!isXiuYou.value && usesAutoMaterialTotals(row)) {
    const totals = submittedMaterialInputTotals(row);
    if (totals.length) base.materialInputTotals = totals;
  }

  // 缺口 06: 超差时带上原因 (其余快照字段由后端计算覆盖)。容差内不发, 免得留下没必要的原因。
  // 工艺保密 (SECRET): 本页核对不了, 选了原因就带上, 由后端按真实份额裁决
  const blendStatus = blendEvaluation(row).status;
  if ((blendStatus === 'OVER' || blendStatus === 'SECRET') && row.blendReason) {
    base.blendRatio = { reason: row.blendReason, note: row.blendNote.trim() || undefined };
  }

  return base;
}

// -------------------------------------------------------------------------
// Save / delete handlers
// -------------------------------------------------------------------------
function formalSubmitSummary(row: SheetRow): string {
  const request = buildRequest(row);
  const requestUpstreamSources = request.upstreamSources ?? [];
  const inputs = usesAutoMaterialTotals(row)
    ? row.materialInputTotals
      .filter((item) => item.selected && item.quantity != null && item.quantity > 0)
      .map((item) => `${item.materialName} ${item.quantity}${item.unit}`)
    : requestUpstreamSources.length > 0
      ? requestUpstreamSources.map((item) => `${item.sourceBatchNumber} ${item.feedQuantityKg}${request.inputUnit || processUnits.value.inputUnit}`)
      : row.upstreamBatch
        ? [`${row.upstreamBatch} ${singleSourceUsage(row)}${processUnits.value.inputUnit}`]
        : row.rawBatchQty != null
          ? [t('production.process_data_table.summary_raw_c13c8bb08351', { quantity: row.rawBatchQty, unit: processUnits.value.inputUnit })]
          : [];
  const outputs = row.multiOutputs
    .filter((item) => item.selected && item.quantity != null && item.quantity > 0)
    .map((item) => `${item.materialName} ${item.quantity}${item.unit}`);
  return [
    t('production.process_data_table.summary_date_d9411b47227a', { date: row.productionDate || t('production.process_data_table.date_missing_7f05190592e5') }),
    t('production.process_data_table.summary_inventory_2ccd244128b6', { items: inputs.join('；') || t('production.process_data_table.summary_none_484d55613910') }),
    t('production.process_data_table.summary_output_78cb5b8f200a', { items: outputs.join('；') || t('production.process_data_table.summary_none_484d55613910') }),
    t('production.process_data_table.summary_deduction_once_1f6339c5894a'),
  ].join('\n');
}

// -------------------------------------------------------------------------
// 缺口 13 CCP: 本工序挂了关键控制点时, 正式报工前先录实测值, 随报工请求一起提交 (后端同一事务落库,
// 缺值整笔拒绝, 审查中 7); 超限偏离由后端写进返回的 warnings, 走下面统一的「正式报工成功(含提示)」。
// CCP 定义随 Workflow 录入配置下发 (workflowContext.ccpCheckpoints) —— 配置加载失败时整张表不可用,
// 不存在「CCP 没查到却照常报工」的半态。legacy 计划没有工序身份 → 不出现 CCP 录入。
// -------------------------------------------------------------------------
const ccpDialogRef = ref<InstanceType<typeof CcpEntryDialog> | null>(null);
// 缺口 03 回料超限: 后端算占比, 超限没原因 409 → 弹窗收集原因 → 带 reworkRatio 重提 (见 submitWithReworkReason)
const reworkDialogRef = ref<InstanceType<typeof ReworkRatioReasonDialog> | null>(null);

/**
 * 正式提交; 被 REWORK_RATIO_REASON_REQUIRED 拦下就弹窗问原因再重提 (原因不够会再被拦、再问)。
 * 用户取消返回 null —— 调用方不报错、表单原样保留。
 */
async function submitWithReworkReason(row: SheetRow, req: ProcessSheetRowRequest) {
  let reworkRatio: ReworkRatioInput | undefined;
  for (;;) {
    try {
      return await submitRow(props.factoryId, props.planId, reworkRatio ? { ...req, reworkRatio } : req);
    } catch (e: unknown) {
      if (errorCodeOf(e) !== REWORK_RATIO_REASON_REQUIRED) throw e;
      const label = `${ownProcessName.value}${row.batchNumber ? ' · ' + row.batchNumber : ''}`;
      const picked = await reworkDialogRef.value?.collect(e instanceof Error ? e.message : '回料占比超过上限', label, reworkRatio);
      if (!picked) return null;
      reworkRatio = picked;
    }
  }
}
const stepCheckpoints = computed(() => props.workflowContext?.ccpCheckpoints ?? []);

async function handleSave(row: SheetRow, action: 'draft' | 'submit') {
  if (row.saving) return;
  if (action === 'submit') {
    row.blockingMessage = null;
    row.stockShortage = null;
  }
  const reason = action === 'draft' ? draftSaveDisabledReason(row) : submitDisabledReason(row);
  if (reason) {
    if (action === 'submit') row.blockingMessage = reason;
    // 防呆 4位一体: type:error (非 warning) + sticky (duration:0) + showClose + next-action 明示
    ElMessage({ message: reason, type: 'error', duration: 0, showClose: true });
    return;
  }
  let ccpReadings: CcpReading[] | null = null;
  if (action === 'submit') {
    const checkpoints = stepCheckpoints.value;
    if (checkpoints.length > 0) {
      const label = `${ownProcessName.value}${row.batchNumber ? ' · ' + row.batchNumber : ''}`;
      ccpReadings = (await ccpDialogRef.value?.collect(checkpoints, label)) ?? null;
      if (!ccpReadings) return;   // 取消 = 不报工
    }
    // 工艺标准参数: 超出上下限照样能报 (记录的是实际发生的事), 但必须先看到并确认;
    // 后端按同一判据把当时的标准和判定快照进报工 (ProcessParamCheck)。
    const deviations = collectParamDeviations(enabledCustomFields.value, row.fields);
    if (deviations.length > 0) {
      try {
        await ElMessageBox.confirm(
          [t('production.process_data_table.params_out_of_range_1179f6ae4b0f'), ...deviations.map((d) => `· ${d.text}`), '',
            t('production.process_data_table.params_confirm_actual_ed3621fd92b2')].join('\n'),
          t('production.process_data_table.text_7eb29346da04'),
          {
            confirmButtonText: t('production.process_data_table.text_b89b965ab12f'),
            cancelButtonText: t('production.process_data_table.text_3160fc9159f0'),
            type: 'warning',
            distinguishCancelAndClose: true,
            customStyle: { whiteSpace: 'pre-line' },
          },
        );
      } catch {
        return;
      }
    }
    if (isPortOutputMode.value) {
      try {
        await ElMessageBox.confirm(formalSubmitSummary(row), t('production.process_data_table.text_d551b97183c8'), {
          confirmButtonText: t('production.process_data_table.text_1bc6ccd8e67c'),
          cancelButtonText: t('production.process_data_table.text_d2bd032084bf'),
          type: 'warning',
          distinguishCancelAndClose: true,
        });
      } catch {
        return;
      }
    }
  }
  row.saving = true;
  try {
    const req = buildRequest(row);
    if (action === 'submit' && ccpReadings) req.ccpReadings = ccpReadings;
    const resp = action === 'draft'
      ? await saveDraftRow(props.factoryId, props.planId, req)
      : await submitWithReworkReason(row, req);
    if (!resp) return; // 回料超限弹窗里选了「返回修改」: 不报工, 行内数据原样保留
    const result = resp.data;
    if (result?.batchNumber) row.batchNumber = result.batchNumber;
    // 2B.2 多产出: 逐产出批次号回填 (按 workflowPortId 对齐; 缺失时按序号兜底, 理论不出现)。
    if (isMultiOutput.value && result?.outputs?.length) {
      const byPort = new Map(result.outputs.map((o) => [o.workflowPortId, o]));
      row.multiOutputs = row.multiOutputs.map((o, i) => {
        const matched = byPort.get(o.workflowPortId) ?? result.outputs![i];
        return matched ? { ...o, batchNumber: matched.batchNumber } : o;
      });
    }
    row.submissionStatus = result?.submissionStatus ?? (action === 'submit' ? 'SUBMITTED' : 'DRAFT');
    row.rowStatus = action === 'submit' && result?.materialized ? 'SAVED' : 'DRAFT';
    // 存进去了 —— 记下这一刻的内容, 之后「关窗口该不该拦」按它比对 (见 rowIsDirty)。
    // 必须在上面那些回填 (batchNumber / multiOutputs / submissionStatus) **之后**取,
    // 否则快照少了后端刚给回来的字段, 下一帧就会被判成"又改过了"。
    row.savedSnapshot = rowContentKey(row);
    row.inputAllocations = action === 'submit' ? (result?.inputAllocations ?? []) : [];
    const autoRework = (result?.reworkAutoDeductions ?? []).filter((d) => (d.drawnKg ?? 0) > 0);
    if (autoRework.length) {
      const total = autoRework.reduce((sum, d) => sum + Number(d.drawnKg || 0), 0);
      ElMessage({
        message: t('production.process_data_table.auto_rework_deduction_c809a69f1fd8', { total, details: autoRework.map((d) => d.inputRatioPercent + '%：' + d.batches.map((b) => b.batchNumber + ' ' + b.quantityKg + 'kg').join('、')).join('；') }),
        type: 'info', duration: 8000, showClose: true,
      });
    }
    if (result?.warnings?.length) {
      ElMessage({ message: t('production.process_data_table.save_with_warnings_06155b907750', { status: t(action === 'draft' ? 'production.process_data_table.text_ed6341cbd511' : 'production.process_data_table.text_8b43ca28bf78'), warnings: result.warnings.join('; ') }), type: 'warning', duration: 0, showClose: true });
    } else {
      ElMessage.success(`${action === 'draft' ? t('production.process_data_table.text_ed6341cbd511') : t('production.process_data_table.text_8b43ca28bf78')}${row.batchNumber ? ' — ' + row.batchNumber : ''}`);
    }
    emit('row-saved', row.submissionStatus);
  } catch (e: unknown) {
    const msg = e instanceof Error ? e.message : (action === 'draft' ? t('production.process_data_table.text_c8c1b1792ad0') : t('production.process_data_table.text_514796d40b88'));
    const code = typeof e === 'object' && e != null && 'code' in e ? String((e as { code?: unknown }).code ?? '') : '';
    if (action === 'submit' && code === 'PRODUCTION_STOCK_SHORTAGE') {
      row.blockingMessage = null;
      row.stockShortage = presentStockShortage(
        msg || t('production.process_data_table.text_efb332653fc1'),
        typeof e === 'object' && e != null && 'data' in e
          ? (e as { data?: unknown }).data
          : undefined,
      );
      return;
    }
    // 并发双提交/慢响应重试: 行已被首个请求保存成功(后端 409 + 回滚 loser), 幂等当成功处理,
    // 不给用户看错误 (fool-proof Rule 4 幂等防重复)。刷新本行状态即可。
    if (/该行已存在|并发提交/.test(msg)) {
      row.rowStatus = 'SAVED';
      row.submissionStatus = action === 'submit' ? 'SUBMITTED' : 'DRAFT';
      ElMessage.success(action === 'submit' ? t('production.process_data_table.text_8b43ca28bf78') : t('production.process_data_table.text_ed6341cbd511'));
      emit('row-saved', row.submissionStatus);
    } else {
      ElMessage({ message: msg, type: 'error', duration: 0, showClose: true });
    }
  } finally {
    row.saving = false;
  }
}

async function handleDelete(row: SheetRow) {
  if (isReadOnlyRow(row)) {
    ElMessage({ message: t('production.process_data_table.text_d387ddae8753'), type: 'error', duration: 0, showClose: true });
    return;
  }
  if (row.rowStatus === 'UNSAVED') {
    rows.value = rows.value.filter((r) => r !== row);
    return;
  }
  try {
    await ElMessageBox.confirm(
      t('production.process_data_table.delete_row_confirm_0a7ec0d05926', { batch: row.batchNumber ? t('production.process_data_table.delete_row_batch_550752cc27a0', { batch: row.batchNumber }) : '' }),
      t('production.process_data_table.text_fe43bc43c294'), { type: 'warning' }
    );
  } catch {
    return;
  }
  row.deleting = true;
  try {
    // 2B.2 多产出: 后端从不持久化裸 base clientRowId (只有 base#0..N-1 各产出行) —— 删除端点
    // 按精确 clientRowId 查找, 传裸 base 会 404 "工序行不存在"。传首个成员 base#0 的真实
    // clientRowId, 后端据其 payload.multiOutputBaseRowId 反查同组、级联删除整组 (含反物化/
    // SFI冲销), 不会留下幻库存。
    const targetClientRowId = isMultiOutput.value && row.multiOutputs.length > 0
      ? `${row.clientRowId}#0`
      : row.clientRowId;
    await deleteRow(props.factoryId, props.planId, targetClientRowId);
    rows.value = rows.value.filter((r) => r !== row);
    emit('row-saved', null);
  } catch (e: unknown) {
    const msg = e instanceof Error ? e.message : t('production.process_data_table.text_c228558cf257');
    ElMessage({ message: msg, type: 'error', duration: 0, showClose: true });
  } finally {
    row.deleting = false;
  }
}

// -------------------------------------------------------------------------
// SP-G P3: 操作记录 (行级 diff 时间线)
// -------------------------------------------------------------------------
const historyVisible = ref(false);
const historyLoading = ref(false);
const historyRows = ref<ProcessSheetRowHistoryView[]>([]);
const historyBatchLabel = ref('');

const OP_LABEL: Record<string, string> = { CREATE: t('production.process_data_table.text_50ef2f4cf6a4'), UPDATE: t('production.process_data_table.text_37090f456516'), DELETE: t('production.process_data_table.text_2f9daa828907') };
const OP_TYPE: Record<string, 'success' | 'warning' | 'danger'> = {
  CREATE: 'success', UPDATE: 'warning', DELETE: 'danger',
};

/** 仅已保存过的行 (SAVED/DRAFT) 才有服务端操作记录; UNSAVED 行无历史。 */
function hasHistory(row: SheetRow): boolean {
  return row.rowStatus === 'SAVED' || row.rowStatus === 'DRAFT';
}

async function openHistory(row: SheetRow) {
  historyVisible.value = true;
  historyLoading.value = true;
  historyRows.value = [];
  historyBatchLabel.value = row.batchNumber || t('production.process_data_table.text_87c3a692706d');
  try {
    // 2B.2 多产出: 操作记录按持久化行的真实 clientRowId 记 (base#0..N-1), 裸 base 查不到任何
    // 记录。首个成员 (#0) 承载全部实际投入, 是本次报工的代表行, 取它的历史。
    const targetClientRowId = isMultiOutput.value && row.multiOutputs.length > 0
      ? `${row.clientRowId}#0`
      : row.clientRowId;
    const resp = await getRowHistory(props.factoryId, props.planId, props.processCode, targetClientRowId);
    historyRows.value = resp.data || [];
  } catch (e: unknown) {
    const msg = e instanceof Error ? e.message : t('production.process_data_table.text_c0f0f7eebb77');
    ElMessage({ message: msg, type: 'error', duration: 0, showClose: true });
  } finally {
    historyLoading.value = false;
  }
}

function formatHistoryTime(iso: string): string {
  if (!iso) return '';
  // Trim to "YYYY-MM-DD HH:mm:ss" from ISO datetime (handles trailing micros).
  return iso.replace('T', ' ').slice(0, 19);
}

// -------------------------------------------------------------------------
// 熟制: multi-source helpers
// -------------------------------------------------------------------------
function addUpstreamSource(row: SheetRow, template?: SelectableUpstreamRef) {
  const port = template ? sourcePort(template) : workflowUpstreamInputs.value[0];
  row.upstreamSources = [...row.upstreamSources, blankUpstreamSource(port, template?.selected)];
}
function removeUpstreamSource(row: SheetRow, idx: number) {
  const current = row.upstreamSources[idx];
  if (current?.workflowPortId) {
    const samePortCount = row.upstreamSources.filter((source) => source.workflowPortId === current.workflowPortId).length;
    if (samePortCount <= 1) {
      row.upstreamSources[idx] = blankUpstreamSource(sourcePort(current), current.selected);
      return;
    }
  }
  const next = [...row.upstreamSources];
  next.splice(idx, 1);
  row.upstreamSources = next;
}

function sourcePortName(src: UpstreamRef): string {
  const port = sourcePort(src);
  return port?.materialName || port?.skuId || t('production.process_data_table.upstream_material_dfb73abec6a4');
}

function sourcePortUnit(src: UpstreamRef): string {
  const port = sourcePort(src);
  return port?.unit?.trim() || processUnits.value.inputUnit;
}

// -------------------------------------------------------------------------
// 半成品库存 (SFI) 投料来源 — 混锅可选常驻半成品 (半成品直接产成品)
// 仅 熟制 / 气调 (多来源混锅) 工序提供 SFI 选项; 其余工序不加载。
// -------------------------------------------------------------------------
const sfiOptions = ref<SemiFinishedStockItem[]>([]);
const sfiLoading = ref(false);
let sfiLoadSeq = 0;

// ①c 成品库存 (FG) 投料来源 — 与 SFI 平行 (07-01 客户: 选批次看到库里所有成品和半成品)。
const fgOptions = ref<FinishedGoodsStockItem[]>([]);
const fgLoading = ref(false);
let fgLoadSeq = 0;

const addRowBlockedReason = computed(() => {
  if (!props.workflowContext || props.isFirstProcess || !supportsUpstreamSources.value) return null;
  if (sfiLoading.value || fgLoading.value) return t('production.process_data_table.text_e72e7aae0d95');
  const hasSource = props.upstreamItems.some((item) => item.remaining > 0)
    || sfiOptions.value.length > 0
    || fgOptions.value.length > 0;
  return hasSource ? null : t('production.process_data_table.text_3cd2c5c1f2ff');
});

/**
 * 是否提供「半成品库存(SFI)」投料选项。
 *
 * config-driven (张权 R4): 该工序被配置为「半成品注入工序」(allowSemiFinishedInjection=true) → 显 picker,
 * 让客户自己决定注入点 (如把「滚揉」标为注入工序, 从中段起步选库里已有半成品/成品接续生产)。
 *
 * archetype 兜底 (back-compat): 现有混锅道 (熟制/气调) + 单上游道 (焯水/滚揉/去舌苔) 保持显 picker,
 * 保证历史产品工序零回归 —— 即使未配置 flag 也不丢失现有能力。
 */
const showSfi = computed(() => supportsExternalStockFeed.value
  && (props.allowSemiFinishedInjection || supportsUpstreamSources.value));
/** ①c 是否提供「成品库存(FG)」投料选项；必须按产品工序显式开启。 */
const showFg = computed(() => showSfi.value && props.allowFinishedGoodsSource === true);

// 下拉选项用「类型::批次号」复合值, 让来源类型由选中的 OPTION 显式携带, 而非按字符串值反查
// (规避 in-plan WIP 批号与 SFI/FG 批号偶然相同时的误判)。
const SRC_WIP = 'wip';
const SRC_SFI = 'sfi';
const SRC_FG = 'fg';   // ①c 成品库存
function srcKey(kind: string, batchNo: string): string {
  return `${kind}::${batchNo}`;
}

/**
 * 半成品现在能投的量 = 余额 − 待检数量 (缺口 11 审查高 2: 一行跨批次累加, 待检的只是其中一部分;
 * 与后端 SemiFinishedInventory#drawableBalance 同一口径)。用量上限 / 标签 / 可选与否都按它。
 */
function sfiAvailable(item: SemiFinishedStockItem): number {
  const balance = Number(item.availableQuantity ?? 0) || 0;
  return Math.max(0, balance - sfiPending(item));
}

/** 这一行里待检的数量: 不在待检 → 0; 待检但没给数量 (旧数据) → 整个余额都算待检。 */
function sfiPending(item: SemiFinishedStockItem): number {
  if (item.inspectionStatus !== 'PENDING') return 0;
  const balance = Math.max(0, Number(item.availableQuantity ?? 0) || 0);
  const pending = item.inspectionPendingQuantity == null ? balance : Number(item.inspectionPendingQuantity) || 0;
  return Math.min(balance, Math.max(0, pending));
}

function fgAvailable(item: FinishedGoodsStockItem): number {
  return Number(item.availableQuantity ?? 0) || 0;
}

/** ② 成本文字: 有值 → "成本{n}"; null → "成本未知" (诚实, 不显 ¥0)。 */
function costText(cost: number | null | undefined): string {
  return cost != null ? t('production.process_data_table.stock_cost_9948b0f306d2', { cost: Number(cost) }) : t('production.process_data_table.stock_cost_unknown_8d5f696d1ee3');
}

/** ② 日期文字: null → '无生产日期' 占位 (下拉对齐)。 */
function dateText(d: string | null | undefined): string {
  return d ? String(d).slice(0, 10) : t('production.process_data_table.text_0caa7c490672');
}

/**
 * ② 在制 WIP 选项标签: "{品名} | {批号} | {生产日期} | 余{remaining}kg | {成本}"。
 * 品名/生产日期由后端 getInventory 回填 (缺失时降级只显批号+余量, 不 crash)。
 */
function wipLabel(item: ProcessSheetInventoryItem): string {
  const name = item.productTypeName || t('production.production_summary_dialog.text_82c1678dfb76');
  const parts = [name, item.batchNumber, dateText(item.productionDate),
    t('production.process_data_table.stock_remaining_f3a75b1e1c20', { quantity: item.remaining, unit: item.unit || processUnits.value.inputUnit }), costText(item.unitPrice)];
  const block = wipQcBlock(item);
  return (block ? `【${block}】` : '') + parts.join(' | ');
}

// -------------------------------------------------------------------------
// 质检放行 (缺口 11): 待检 / 不合格的上游批次照样列出, 但不可选, 并在标签里写明原因 ——
// 藏起来会让操作员以为系统坏了 (同「余量 0 仍列出」的口径)。后端保存时还有同一道闸兜底。
// -------------------------------------------------------------------------
const qcHeldBatchNumbers = ref<Set<string>>(new Set());
/** 待检清单没取到 (审查低 11): 不能当成「都不待检」—— 界面写明状态未知, 后端保存时仍会按同一道闸拒绝。 */
const qcHeldStatusUnknown = ref(false);
async function loadQcHeldBatches() {
  if (!props.factoryId) return;
  const result = await loadHeldBatchNumbers(props.factoryId);
  qcHeldBatchNumbers.value = result.held;
  qcHeldStatusUnknown.value = !result.ok;
}
function wipQcBlock(item: ProcessSheetInventoryItem): string | null {
  return qcHeldBatchNumbers.value.has(item.batchNumber) ? t('production.process_data_table.text_91c5ce831954') : null;
}
function sfiQcBlock(item: SemiFinishedStockItem): string | null {
  if (item.inspectionStatus === 'REJECTED') return t('production.process_data_table.text_5a4a1ab9222b');
  if (item.inspectionStatus === 'PENDING' && sfiAvailable(item) <= 0) return t('production.process_data_table.text_91c5ce831954');
  return null;
}
function wipDisabled(item: ProcessSheetInventoryItem): boolean {
  return item.remaining <= 0 || wipQcBlock(item) != null;
}
function sfiDisabled(item: SemiFinishedStockItem): boolean {
  return sfiAvailable(item) <= 0 || sfiQcBlock(item) != null;
}

/**
 * 上游端口白名单: 后端 resolveAllowedInputSku 只接受这些 SKU, 别的批次选了必被 409 拒绝
 * (客户 2026-07-30 反馈: 下拉里混进 22 个别的产品的半成品批次, 且都显示为「半成品: 半成品」)。
 * 空集 = 端口未声明白名单 → 不过滤 (务实: 不因缺契约信息而清空可选项)。
 */
const upstreamAllowedSkuIds = computed<string[]>(() => {
  const ids = new Set<string>();
  for (const port of workflowUpstreamInputs.value) {
    for (const id of port.allowedSkuIds || []) if (id) ids.add(id);
    if (port.skuId) ids.add(port.skuId);
  }
  return [...ids];
});

function sfiMatchesUpstreamPort(item: SemiFinishedStockItem): boolean {
  // 回料 SKU 是 Workflow 金检/X 光产出的独立 SKU，天然不会等于绞肉端口的普通半成品 SKU。
  // 它的可投目标已由 /semi-finished/inventory 按产品族、阶段和纯度矩阵服务端过滤；若这里仍做
  // 普通端口精确匹配，会把后端明确放行的回料全部删掉，导致“有回料但新增行禁用”。
  if (item.isRework === true) return true;
  const allowed = upstreamAllowedSkuIds.value;
  if (allowed.length === 0) return true;
  return item.productTypeId != null && allowed.includes(item.productTypeId);
}

/** ② 半成品库存选项标签: "半成品: {品名} | {批号} | {生产日期} | 余{available}{unit} | {成本}"。 */
function sfiLabel(item: SemiFinishedStockItem): string {
  // productTypeName 缺失时退到 processName 会让一屏全是「半成品」无法分辨 —— 至少给出批号可辨识。
  const name = item.productTypeName || item.processName || t('production.process_data_table.unnamed_semi_finished_545f573ec20b', { batch: item.intermediateBatchNo });
  const unit = item.unit || 'kg';
  // 盒装半成品作 kg 道投料来源时展示折算 (余 N 盒 ≈ M kg) 或缺克重警告 (防呆 pre-display)。
  const conv = countUnitLabelSuffix(item.unit, item.gramsPerUnit, sfiAvailable(item));
  const block = sfiQcBlock(item);
  const pending = sfiPending(item);
  const pendingText = !block && pending > 0 ? t('production.process_data_table.pending_inspection_stock_bc86411ab97f', { quantity: pending, unit }) : '';
  return t('production.process_data_table.semi_finished_stock_option_beab374a180a', { block: block ? '【' + block + '】' : '', name, batch: item.intermediateBatchNo, date: dateText(item.productionDate), quantity: sfiAvailable(item), unit, conversion: conv, pending: pendingText, cost: costText(item.unitCost) });
}

/** ②/①c 成品库存选项标签: "成品: {品名} | {批号} | {生产日期} | 余{available}{unit} | {成本}"。 */
function fgLabel(item: FinishedGoodsStockItem): string {
  const name = item.productTypeName || t('production.process_data_table.text_55bf161cae0a');
  const unit = item.unit || 'kg';
  // 盒装成品作 kg 道投料来源时展示折算 (余 N 盒 ≈ M kg) 或缺克重警告 (防呆 pre-display)。
  const conv = countUnitLabelSuffix(item.unit, item.gramsPerUnit, fgAvailable(item));
  return t('production.process_data_table.finished_stock_option_76e2854244d9', { name, batch: item.batchNumber, date: dateText(item.productionDate), quantity: fgAvailable(item), unit, conversion: conv, cost: costText(item.unitCost) });
}

/** ①c 加载可投料成品库存 (产品族过滤; 成品是终态无阶段过滤)。 */
async function loadFgOptions() {
  if (!showFg.value || !props.factoryId) return;
  const seq = ++fgLoadSeq;
  fgLoading.value = true;
  try {
    // 防呆过滤 (07-01): 传当前计划 productTypeId → 后端解析成产品族仅返回同族成品 (猪蹄计划不显牛肉)。
    // 归属 (缺口 16): 传本计划 → 只列与本计划同一归属的成品 (代工客户的成品只出现在同客户的计划里)。
    const resp = await getFinishedGoodsInventory(props.factoryId, props.productTypeId, props.planId);
    if (seq !== fgLoadSeq) return;
    const all = Array.isArray(resp.data) ? resp.data : [];
    fgOptions.value = all.filter((f) => fgAvailable(f) > 0);
  } catch (err) {
    if (seq !== fgLoadSeq) return;
    fgOptions.value = [];
    // 非阻断: FG 投料是增量能力, 加载失败仅丢失该选项, 不影响 in-plan WIP / SFI 投料。
    ElMessage({ message: err instanceof Error ? err.message : t('production.process_data_table.text_5f5bd6953cef'), type: 'warning', duration: 3000 });
  } finally {
    if (seq === fgLoadSeq) fgLoading.value = false;
  }
}

async function loadSfiOptions() {
  if (!showSfi.value || !props.factoryId) return;
  const seq = ++sfiLoadSeq;
  sfiLoading.value = true;
  try {
    // 防呆过滤 (07-01 客户会议): 只列同族产品(猪蹄族不显牛肉) + 对应阶段(防回锅) 的半成品。
    //   同族: 传当前计划 productTypeId → 后端解析成"产品族"(以原料为主自动识别) 仅返回同族半成品。
    //         不是按 productTypeId 精确匹配 — 熟制前半成品在同族内通用 (兄弟猪蹄成品共用"猪蹄"半成品),
    //         故猪蹄计划能看到所有猪蹄族半成品, 但不显牛肉。
    //   阶段: 仅当本道 processOrder 为正整数时传 → 后端仅返回更早阶段 (processOrder < 本道)。
    //         processOrder 缺失/为0 (链起步/未配) → 省略, 只按同族过滤 (务实: 不因缺阶段信息而清空可选项)。
    //   归属 (缺口 16): 传本计划 → 后端只列与本计划同一归属的半成品 (代工客户的料只出现在同客户的计划里)。
    const filter: SemiFinishedInventoryFilter = { productTypeId: props.productTypeId, planId: props.planId };
    if (typeof props.processOrder === 'number' && props.processOrder > 0) {
      filter.maxProcessOrder = props.processOrder;
    }
    const resp = await getSemiFinishedInventory(props.factoryId, filter);
    if (seq !== sfiLoadSeq) return;
    const all = Array.isArray(resp.data) ? resp.data : [];
    // 按余额过滤 (不是按可投量): 整行待检的照样列出、灰显并写原因 —— 藏起来操作员会以为系统坏了
    sfiOptions.value = all.filter((s) => (Number(s.availableQuantity ?? 0) || 0) > 0).filter(sfiMatchesUpstreamPort);
  } catch (err) {
    if (seq !== sfiLoadSeq) return;
    sfiOptions.value = [];
    // 非阻断: SFI 投料是增量能力, 加载失败仅丢失该选项, 不影响 in-plan 在制 WIP 投料。
    ElMessage({ message: err instanceof Error ? err.message : t('production.process_data_table.text_e80d3b4dcb11'), type: 'warning', duration: 3000 });
  } finally {
    if (seq === sfiLoadSeq) sfiLoading.value = false;
  }
}

// -------------------------------------------------------------------------
// Bug 3 (2026-07 现场走查): 来源批次下拉默认列出同族全部批次 (即便已按产品族/阶段
// 过滤, 大厂仍可能有几百条同族在库批次), 低文化素质操作员被淹没。
// 方案: 未搜索时只显示按生产日期倒序最近 N 条 (最可能用到的排前面); 打字搜索时
// 对全量按下拉展示文案(品名/批号/日期)子串过滤。WIP(本计划在制半成品)本就计划域
// 内很小, 不裁剪数量, 但同样纳入统一查询词过滤 (自定义 filter-method 会关闭 el-select
// 原生过滤, 三组都要手动过滤, 否则 WIP 组会变成"打字也不过滤"的倒退)。
// 多个 el-select 实例(每行/每来源一个)共享同一个查询词 ref; 下拉打开时重置, 避免上一个
// 下拉的过滤态串到下一个实例。
// -------------------------------------------------------------------------
const BATCH_OPTION_DEFAULT_LIMIT = 30;
const batchSearchQuery = ref('');

function sortByRecentDesc<T extends { productionDate?: string | null }>(items: T[]): T[] {
  return [...items].sort((a, b) => (b.productionDate || '').localeCompare(a.productionDate || ''));
}

const wipOptionsDisplay = computed(() => {
  const q = batchSearchQuery.value.trim().toLowerCase();
  if (!q) return props.upstreamItems;
  return props.upstreamItems.filter((item) => wipLabel(item).toLowerCase().includes(q));
});
const sfiOptionsSorted = computed(() => sortByRecentDesc(sfiOptions.value));
const sfiOptionsDisplay = computed(() => {
  const q = batchSearchQuery.value.trim().toLowerCase();
  if (!q) return sfiOptionsSorted.value.slice(0, BATCH_OPTION_DEFAULT_LIMIT);
  return sfiOptionsSorted.value.filter((s) => sfiLabel(s).toLowerCase().includes(q));
});
const fgOptionsSorted = computed(() => sortByRecentDesc(fgOptions.value));
const fgOptionsDisplay = computed(() => {
  const q = batchSearchQuery.value.trim().toLowerCase();
  if (!q) return fgOptionsSorted.value.slice(0, BATCH_OPTION_DEFAULT_LIMIT);
  return fgOptionsSorted.value.filter((f) => fgLabel(f).toLowerCase().includes(q));
});

function sourceMatchesSku(actualProductTypeId: string | null | undefined, src: UpstreamRef): boolean {
  // 旧库存投影没有 productTypeId 时继续显示，由后端在正式保存时做最终端口校验。
  return !src.skuId || !actualProductTypeId || actualProductTypeId === src.skuId;
}

function wipOptionsForSource(src: UpstreamRef): ProcessSheetInventoryItem[] {
  return wipOptionsDisplay.value.filter((item) => sourceMatchesSku(item.productTypeId, src));
}

function sfiOptionsForSource(src: UpstreamRef): SemiFinishedStockItem[] {
  return sfiOptionsDisplay.value.filter((item) =>
    item.isRework === true || sourceMatchesSku(item.productTypeId, src));
}

function fgOptionsForSource(src: UpstreamRef): FinishedGoodsStockItem[] {
  return fgOptionsDisplay.value.filter((item) => sourceMatchesSku(item.productTypeId, src));
}
/** 组标题显示 "总数/已限N条", 让用户知道还有更多、该打字搜索 (Rule 1: 预先显示边界)。 */
const sfiGroupLabel = computed(() => sfiOptions.value.length > sfiOptionsDisplay.value.length
  ? t('production.process_data_table.semi_finished_stock_filtered_10d150d9e6ed', { shown: BATCH_OPTION_DEFAULT_LIMIT, total: sfiOptions.value.length })
  : t('production.process_data_table.semi_finished_stock_group_58386ddc0e29'));
const fgGroupLabel = computed(() => fgOptions.value.length > fgOptionsDisplay.value.length
  ? t('production.process_data_table.finished_stock_filtered_2f9a5da9f4ad', { shown: BATCH_OPTION_DEFAULT_LIMIT, total: fgOptions.value.length })
  : t('production.process_data_table.finished_stock_group_9f0518e29dcc'));

function onBatchSelectFilter(query: string) {
  batchSearchQuery.value = query;
}
function onBatchSelectVisibleChange(visible: boolean) {
  if (visible) batchSearchQuery.value = '';
}

/**
 * 当前来源行的复合下拉值 (从已存的 src 反推, 供 :model-value 显示选中项)。
 * semiFinished 标记由 src 自身携带 (保存往返保留), 不按字符串值反查 → 无 WIP↔SFI 碰撞。
 */
function srcSelectKey(src: UpstreamRef): string {
  if (!src.sourceBatchNumber) return '';
  const kind = src.finishedGoods ? SRC_FG : (src.semiFinished ? SRC_SFI : SRC_WIP);
  return srcKey(kind, src.sourceBatchNumber);
}

/**
 * 用户在混锅来源下拉改选后: 由选中 OPTION 的复合值「类型::批次号」显式拆出来源类型 (wip/sfi/fg) 与批次号,
 * 据此置 sourceBatchNumber + semiFinished + finishedGoods (三者互斥)。后端据这两个标记决定保存时是否写消耗边
 * + 小结时走严格 SFI/FG 出库 (consumeClerkSemiStrict / consumeForFeedStrict) 还是 in-plan 在制 WIP 边。
 */
function selectedSourceAvailableKg(kind: string, batchNumber: string): number | null {
  if (kind === SRC_SFI) {
    const source = sfiOptions.value.find((item) => item.intermediateBatchNo === batchNumber);
    return source ? sourceAvailableKg(sfiAvailable(source), source.unit, source.gramsPerUnit) : null;
  }
  if (kind === SRC_FG) {
    const source = fgOptions.value.find((item) => item.batchNumber === batchNumber);
    return source ? sourceAvailableKg(fgAvailable(source), source.unit, source.gramsPerUnit) : null;
  }
  const source = props.upstreamItems.find((item) => item.batchNumber === batchNumber);
  return source ? sourceAvailableKg(source.remaining, source.unit) : null;
}

function onUpstreamSelect(src: SelectableUpstreamRef, key: string | null | undefined) {
  if (!key) {
    src.sourceBatchNumber = '';
    src.semiFinished = false;
    src.finishedGoods = false;
    if (isQidiao.value) src.feedQuantityKg = 0;
    return;
  }
  const sep = key.indexOf('::');
  if (sep < 0) {
    // 兜底 (理论不出现): 无前缀 → 当 in-plan WIP
    src.sourceBatchNumber = key;
    src.semiFinished = false;
    src.finishedGoods = false;
    src.selected = true;
    if (isQidiao.value) src.feedQuantityKg = selectedSourceAvailableKg(SRC_WIP, key) ?? 0;
    return;
  }
  const kind = key.slice(0, sep);
  src.semiFinished = kind === SRC_SFI;
  src.finishedGoods = kind === SRC_FG;
  src.sourceBatchNumber = key.slice(sep + 2);
  src.selected = true;
  // 成品道的来源选择即代表把该批次当前可用量全部结转到成品；操作员不再重复抄写重量。
  // feedQuantityKg 是确认预览、submit payload 与后端批次扣减共用的唯一事实，必须在选择时同步。
  if (isQidiao.value) {
    src.feedQuantityKg = selectedSourceAvailableKg(kind, src.sourceBatchNumber) ?? 0;
  }
}

// -------------------------------------------------------------------------
// 单上游道 (焯水/滚揉/去舌苔) — WIP + SFI 复合值选择 (镜像混锅的 wip::/sfi:: 方案)
// upstreamBatch (单字符串) 无法自身区分 WIP↔SFI, 故 semiFinished 由选中 OPTION 显式携带,
// 单独存 row.upstreamSemiFinished, 规避 WIP 批号与 SFI 批号偶然相同的误判。
// -------------------------------------------------------------------------

/** 单上游当前选中的复合下拉值 (从 upstreamBatch + upstreamSemiFinished + upstreamFinishedGoods 反推)。 */
function singleUpstreamSelectKey(row: SheetRow): string {
  if (!row.upstreamBatch) return '';
  const kind = row.upstreamFinishedGoods ? SRC_FG : (row.upstreamSemiFinished ? SRC_SFI : SRC_WIP);
  return srcKey(kind, row.upstreamBatch);
}

/** 用户改选单上游: 由复合值「类型::批次号」显式拆出批次号 + semiFinished + finishedGoods 标记 (三者互斥)。 */
function onSingleUpstreamSelect(row: SheetRow, key: string | null | undefined) {
  if (!key) {
    row.upstreamBatch = '';
    row.upstreamSemiFinished = false;
    row.upstreamFinishedGoods = false;
    return;
  }
  const sep = key.indexOf('::');
  if (sep < 0) {
    // 兜底 (理论不出现): 无前缀 → 当 in-plan WIP
    row.upstreamBatch = key;
    row.upstreamSemiFinished = false;
    row.upstreamFinishedGoods = false;
    return;
  }
  const kind = key.slice(0, sep);
  row.upstreamSemiFinished = kind === SRC_SFI;
  row.upstreamFinishedGoods = kind === SRC_FG;
  row.upstreamBatch = key.slice(sep + 2);
}

// -------------------------------------------------------------------------
// 投入来源的「唯一候选批次自动选中」+ 行式视图模型 (客户 2026-07-30)
//
// 客户口径: 「多批次才给勾选框; 只有单个批次时自动选中, 不要让用户多点一次」。判据与
// showPortSelector (「端口没有替代关系就不给勾选框」) 完全一致 —— 只有一个候选时,
// 那个下拉是一次假选择: 不选交不了, 选了也没别的可选。
//
// ⚠️ 自动的只有「选哪一批」。**数量一律由操作员实填**, 不自动带出 —— 投入不一定等于上一道
// 产出 (损耗 / 只用一部分 / 补料), 以实填为准, 账实差异由盘点纠正 (Steve 2026-07-30 拍板)。
// -------------------------------------------------------------------------

function wipCandidate(item: ProcessSheetInventoryItem): UpstreamBatchOption {
  return {
    kind: 'wip', batchNumber: item.batchNumber, value: srcKey(SRC_WIP, item.batchNumber),
    label: wipLabel(item), disabled: wipDisabled(item),
  };
}

function sfiCandidate(item: SemiFinishedStockItem): UpstreamBatchOption {
  return {
    kind: 'sfi', batchNumber: item.intermediateBatchNo, value: srcKey(SRC_SFI, item.intermediateBatchNo),
    label: sfiLabel(item), disabled: sfiDisabled(item),
  };
}

function fgCandidate(item: FinishedGoodsStockItem): UpstreamBatchOption {
  return {
    kind: 'fg', batchNumber: item.batchNumber, value: srcKey(SRC_FG, item.batchNumber),
    label: fgLabel(item), disabled: fgAvailable(item) <= 0,
  };
}

/**
 * 本来源行的**全部**候选批次。
 *
 * 刻意不走 wipOptionsDisplay / sfiOptionsDisplay / fgOptionsDisplay —— 那三个带搜索词过滤
 * 且 SFI/FG 只取最近 30 条。拿它们判「是不是只有一条」, 操作员在下拉里打个字就会把候选打成
 * 一条, 于是自动选中一个他并没有挑的批次。
 */
function allUpstreamCandidates(src: UpstreamRef): UpstreamBatchOption[] {
  return [
    ...props.upstreamItems.filter((item) => sourceMatchesSku(item.productTypeId, src)).map(wipCandidate),
    ...sfiOptions.value.filter((item) =>
      item.isRework === true || sourceMatchesSku(item.productTypeId, src)).map(sfiCandidate),
    ...fgOptions.value.filter((item) => sourceMatchesSku(item.productTypeId, src)).map(fgCandidate),
  ];
}

/** 单上游道的全部候选批次 (单上游下拉不按端口 SKU 二次过滤, 与模板列出的三组一致)。 */
function allSingleUpstreamCandidates(): UpstreamBatchOption[] {
  return [
    ...props.upstreamItems.map(wipCandidate),
    ...sfiOptions.value.map(sfiCandidate),
    ...fgOptions.value.map(fgCandidate),
  ];
}

/** 真能选的候选只有一条时返回它; 否则 null。余量为 0 的批次本来就选不了, 不算候选。 */
function soleSelectableCandidate(candidates: UpstreamBatchOption[]): UpstreamBatchOption | null {
  const selectable = candidates.filter((candidate) => !candidate.disabled);
  return selectable.length === 1 ? selectable[0] : null;
}

/**
 * 这一行的「选哪一批」是不是已经没有取舍余地。
 *
 * 端口本身还在替代关系里、且操作员还没勾「选用」时不算 —— 那时该做的决定是「用哪个端口」,
 * 替他把批次定下来等于替他做了那个决定。他勾上之后, 这一行就只剩「哪一批」这一个问题了。
 */
function upstreamBatchIsForegoneChoice(src: SelectableUpstreamRef, index: number): boolean {
  return !showPortSelector(sourcePort(src, index)) || src.selected;
}

/**
 * 把「唯一候选批次」写进还没选批次的投入行。
 *
 * ⚠️ 走的是**操作员手点时的同一条路径** (onUpstreamSelect / onSingleUpstreamSelect), 不另写一遍
 * 赋值。自动选中要做的事就是「替他点那一下」, 多一分少一分都是新的语义分叉 —— 少一分尤其危险:
 * 成品混锅道的来源选择本来就带着「把该批次可用量结转为投入量」的既有契约, 绕开它会静默提交
 * inputQuantity=0。
 *
 * 三条不动手的情况:
 *  - 库存还在拉取: 加载中途 WIP 恰好只有一条会被误判成唯一候选, 而 SFI/FG 到位后其实有好几条
 *    (与 inputStockText 的 rawBatchLoading 守卫同一个道理)。
 *  - 端口有替代关系 (showPortSelector): 那是「用哪个端口」的取舍, 得操作员自己勾, 不是「哪一批」。
 *  - 行已只读/已提交/已小结。
 */
function autoSelectSoleUpstreamBatches(): void {
  if (sfiLoading.value || fgLoading.value) return;
  for (const row of rows.value) {
    if (row.interimSettledAt != null || isReadOnlyRow(row) || row.submissionStatus === 'SUBMITTED') continue;
    if (isMultiSource.value) {
      row.upstreamSources.forEach((src, index) => {
        if (src.sourceBatchNumber || !upstreamBatchIsForegoneChoice(src, index)) return;
        const sole = soleSelectableCandidate(allUpstreamCandidates(src));
        if (sole) onUpstreamSelect(src, sole.value);
      });
      continue;
    }
    if (!isSingleSource.value || row.upstreamBatch) continue;
    const sole = soleSelectableCandidate(allSingleUpstreamCandidates());
    if (sole) onSingleUpstreamSelect(row, sole.value);
  }
}

/** 单上游道: 唯一候选批次 (有第二个候选时 null → 照常给下拉)。 */
function soleSingleUpstreamCandidate(): UpstreamBatchOption | null {
  if (sfiLoading.value || fgLoading.value) return null;
  return soleSelectableCandidate(allSingleUpstreamCandidates());
}

function upstreamOptionGroups(src: UpstreamRef): UpstreamBatchOptionGroup[] {
  const groups: UpstreamBatchOptionGroup[] = [];
  const wip = wipOptionsForSource(src).map(wipCandidate);
  if (wip.length) groups.push({ label: t('production.process_data_table.text_e38e6c379a4d'), options: wip });
  const sfi = sfiOptionsForSource(src).map(sfiCandidate);
  if (sfi.length) groups.push({ label: sfiGroupLabel.value, options: sfi });
  const fg = fgOptionsForSource(src).map(fgCandidate);
  if (fg.length) groups.push({ label: fgGroupLabel.value, options: fg });
  return groups;
}

/**
 * 把一行的投入来源整理成 ProcessInputSourceTable 要的视图模型。
 *
 * 所有派生值都在这里算完 —— 卡片模式和表格模式传同一份进去, 就不可能再像以前那样
 * 三份实现各长各的。
 */
function inputSourceViews(row: SheetRow): InputSourceLineView[] {
  return row.upstreamSources.map((source, index) => {
    const port = sourcePort(source, index);
    const unit = sourcePortUnit(source);
    // 只有在 autoSelectSoleUpstreamBatches 真的会替他选中时才隐藏下拉 —— 否则会出现
    // 「界面上没有下拉, 模型里也没有批次」这种交不了又不知道为什么的死局。
    const sole = upstreamBatchIsForegoneChoice(source, index)
      ? soleSelectableCandidate(allUpstreamCandidates(source))
      : null;
    return {
      source,
      index,
      materialName: sourcePortName(source),
      selectorVisible: showPortSelector(port),
      selectorDisabled: portSelectionDisabled(port),
      unitLabel: displayProcessUnit(unit),
      quantityPlaceholder: formatFeedPlaceholder(unit),
      selectKey: srcSelectKey(source),
      soleBatchLabel: sole?.label ?? null,
      // 唯一候选时不必再算下拉分组 —— 那个下拉根本不渲染。
      optionGroups: sole ? [] : upstreamOptionGroups(source),
      remainingText: srcRemainingLabel(source),
      canAddSameMaterial: Boolean(source.workflowPortId) && !sole,
      canClear: !sole || !source.workflowPortId,
    };
  });
}

function onInputSourceToggle(row: SheetRow, index: number, selected: boolean): void {
  const src = row.upstreamSources[index];
  if (!src) return;
  setPortSelected(row, sourcePort(src, index), selected);
  // 勾上之后这一行就只剩「哪一批」这一个问题, 唯一候选可以直接落下去。
  autoSelectSoleUpstreamBatches();
}

function onInputSourceBatchSelect(row: SheetRow, index: number, key: string): void {
  const src = row.upstreamSources[index];
  if (src) onUpstreamSelect(src, key);
}

function onInputSourceRemove(row: SheetRow, index: number): void {
  removeUpstreamSource(row, index);
  // 清空后本行可能又只剩唯一候选 —— 立刻补回, 免得界面显示批次而模型里是空的。
  autoSelectSoleUpstreamBatches();
}

function onInputSourceAdd(row: SheetRow, template?: SelectableUpstreamRef): void {
  addUpstreamSource(row, template);
  autoSelectSoleUpstreamBatches();
}

/** 来源批余量提示文字 (兼顾 in-plan 在制 WIP 与常驻 SFI / 成品FG)。 */
function srcRemainingLabel(src: UpstreamRef): string {
  const wip = props.upstreamItems.find((b) => b.batchNumber === src.sourceBatchNumber);
  if (wip) return t('production.process_data_table.text_5409c0af65a6', { value1: String(wip.remaining), value2: String(wip.unit || processUnits.value.inputUnit) });
  const fg = fgOptions.value.find((f) => f.batchNumber === src.sourceBatchNumber);
  if (fg) return t('production.process_data_table.text_131927cace36', { value1: String(fgAvailable(fg)), value2: String(fg.unit || 'kg') });
  const sfi = sfiOptions.value.find((s) => s.intermediateBatchNo === src.sourceBatchNumber);
  if (sfi) return t('production.process_data_table.text_584a255685d8', { value1: String(sfiAvailable(sfi)), value2: String(sfi.unit || 'kg') });
  return '';
}

// -------------------------------------------------------------------------
// 熟制: pot helpers
// -------------------------------------------------------------------------
function onPotCountChange(row: SheetRow, val: number) {
  row.potCount = val;
}

function potSplitHint(row: SheetRow): string {
  try {
    const weights = buildEqualPotWeightsKg(potInputQuantity(row), processUnits.value.inputUnit, row.potCount);
    return t('production.process_data_table.text_d20a49ff3cf2', { value1: String(row.potCount), value2: String(weights[0].toFixed(2)) });
  } catch (error) {
    return error instanceof Error ? error.message : t('production.process_data_table.text_37689310a690');
  }
}

watch(
  () => [props.factoryId, props.processCode, props.productTypeId, props.allowSemiFinishedInjection, props.allowFinishedGoodsSource,
    // raw-centric: workflow 原料类型到位后必须重跑 loadRawBatches (否则 workflowRawInputs 尚空 → 误按 productTypeId 查空)。
    workflowRawInputs.value.map((p) => p.skuId).join(',')] as const,
  () => {
    rawBatchOptions.value = [];
    consumableWarehouseIds.value = [];
    rawBatchLoadSeq++;
    rawBatchLoading.value = false;
    if (isXiuYou.value || workflowRawInputs.value.length > 0) { void loadRawBatches(); void loadInputAvailability(); }
    // 混锅工序 (熟制/气调) + 单上游道 (焯水/滚揉/去舌苔) 加载常驻半成品库存供 SFI 投料下拉
    sfiOptions.value = [];
    sfiLoadSeq++;
    sfiLoading.value = false;
    if (showSfi.value) void loadSfiOptions();
    void loadQcHeldBatches();
    // ①c 同工序集加载常驻成品库存供 FG 投料下拉
    fgOptions.value = [];
    fgLoadSeq++;
    fgLoading.value = false;
    if (showFg.value) void loadFgOptions();
  },
  { immediate: true },
);

// 库存到位 / 新增行 / 重新 hydrate 之后, 把唯一候选批次补进还没选批次的投入行。
// getter 返回新数组 → 任一依赖变化都会重跑; 回调只写嵌套字段, 不改 rows 长度/身份, 不会自触发。
watch(
  () => [
    rows.value,
    rows.value.length,
    props.upstreamItems,
    sfiOptions.value,
    fgOptions.value,
    sfiLoading.value,
    fgLoading.value,
  ] as const,
  () => autoSelectSoleUpstreamBatches(),
  { immediate: true },
);

// -------------------------------------------------------------------------
// 未保存草稿检测 (防呆 Rule: 关闭「逐工序录入」抽屉前警示未保存内容)
// -------------------------------------------------------------------------
// rowStatus === 'UNSAVED' 只在用户主动「+新增」加了一行且还没保存成功时出现
// (初始加载/hydrate 来的行是 SAVED/DRAFT, 空表不会自动插一行占位)，可直接当
// "本工序有未保存草稿行" 的信号，供父组件(ProcessSheet → list.vue 抽屉)聚合。
/**
 * 这一行有没有「关掉就会丢」的内容。
 *
 * 客户 2026-07-31: 点了「保存草稿」, 关窗口还问「有未保存内容, 确认关闭?」。
 *
 * 🔴 旧判据 `rowStatus === 'UNSAVED'` 两个方向都错:
 *   - 点了「新增行」但一个字没填 → 判成脏。**没有任何东西可丢**, 却天天拦人 ——
 *     拦多了用户就学会闭眼点「确认关闭」, 这条提醒等于作废。
 *   - 保存之后又改了内容 → **不判脏**。因为 rowStatus 只会 UNSAVED → DRAFT/SAVED,
 *     没有任何地方把它改回去。真正会丢的编辑反而没被保护。
 *
 * 正确判据是**内容有没有变**: 拿这一行现在的内容和上次存进去的比。
 * 复用 buildRequest —— 它本来就是"这一行要发给后端的东西", 正是"用户填了什么"的定义,
 * 不必另外维护一份字段清单 (那份清单一定会跟 buildRequest 漂移)。
 */
function rowContentKey(row: SheetRow): string | null {
  try {
    return JSON.stringify(buildRequest(row));
  } catch {
    // buildRequest 依赖若干上下文, 行刚建出来时可能还算不出。
    // 这时不冒充"干净" —— 返回 null 交给下面按旧口径保守处理。
    return null;
  }
}

function rowIsDirty(row: SheetRow): boolean {
  if (row.submissionStatus === 'SUBMITTED' || isReadOnlyRow(row)) return false;
  const now = rowContentKey(row);
  if (now === null) return row.rowStatus === 'UNSAVED';   // 算不出就退回旧口径, 宁可多问一次
  if (row.savedSnapshot !== null) return now !== row.savedSnapshot;
  // 从未保存过: 只有当它和一张全新空行不一样时才算脏 (= 用户确实填了东西)
  const blank = rowContentKey({ ...blankRow(), clientRowId: row.clientRowId });
  return blank === null ? true : now !== blank;
}

const hasUnsavedRows = computed(() => rows.value.some(rowIsDirty));

const timeLimitPanelRef = ref<InstanceType<typeof ProcessTimeLimitPanel> | null>(null);

// -------------------------------------------------------------------------
// Bug 1 修复 (fix/process-entry-cache-and-blend-cost, F006 现场走查): 半成品(SFI)/成品(FG)/
// 原料批次余量是全局共享的常驻库存 (可被任意其它 process tab 选作投料来源), 但上面的 watch
// 只在本组件挂载 / (factoryId, processCode, productTypeId) 变化时加载一次 —— 逐工序对话框内
// 各 process tab 的 ProcessDataTable 实例长期挂载不销毁 (el-tabs 只是切换可见性), 这三份 key
// 此后永不再变, 于是 sfiOptions/fgOptions/rawBatchOptions 从首次加载后就再没刷新过。
//
// 若另一 tab 保存了一行改变这些余量的产出 (如 焯水 postSfiOutput 把 SFI 锚余量从
// 1.05kg 推到 2.03kg), 本 tab 的下拉/校验 (upstreamWarning) 仍读旧的 1.05kg → 假阳性拦截
// "用量 2.03kg 超出半成品库存余 1.05kg"。真实 Postgres 数据从未错，纯前端缓存未失效，
// 手动整页刷新才能看到新值 —— 违反 fool-proof-design Rule 1 (预先显示正确边界)。
//
// ProcessSheet.vue 在任一 tab 保存后, 对全部 process tab 的 ProcessDataTable 实例调用此方法,
// 重新拉取三类共享余量 (不清空现有值, 避免刷新期间下拉短暂清空/跳动), 消除跨 tab 假阳性拦截。
// -------------------------------------------------------------------------
function refreshSharedInventories() {
  if (isXiuYou.value || workflowRawInputs.value.length > 0) { void loadRawBatches(); void loadInputAvailability(); }
  if (showSfi.value) void loadSfiOptions();
  if (showFg.value) void loadFgOptions();
  void loadQcHeldBatches();
  void timeLimitPanelRef.value?.reload();
}

defineExpose({ hasUnsavedRows, refreshSharedInventories });
</script>

<template>
  <div class="sp-grid-wrap" :data-testid="`process-report-${processOrder}`" :data-process-code="processCode">
    <CcpEntryDialog ref="ccpDialogRef" />
    <ReworkRatioReasonDialog ref="reworkDialogRef" />

    <!-- ====================================================================
         2B Task F2 (additive, fool-proof Rule 2/3/5): workflow 计划产出/所需原料只读展示。
         仅 workflowContext 非 null (workflow-activated 计划) 时渲染; legacy 计划该 prop 恒为
         null, 这块整体不出现, 不影响任何现有布局/行为。
         ==================================================================== -->
    <CompatAlert
      v-if="workflowContext"
      class="sp-workflow-banner"
      type="info"
      :closable="false"
      show-icon
    >
      <template #title>
        <!-- 2B.2 多产出: 产出端口 > 1 时汇总展示全部产出 (品名+单位), 而不是只显首个端口。 -->
        <span v-if="isMultiOutput">
          {{ t('production.process_data_table.multi_output_banner_57dc9be2684e', { count: outputPorts.length, products: workflowOutputsLabel }) }}
        </span>
        <span v-else-if="workflowOutput">
          {{ t('production.process_data_table.planned_output_banner_273647587bb2', { product: workflowOutputLabel }) }}
          <CompatTag size="small" :type="workflowOutput.finished ? 'success' : 'warning'" style="margin-left:6px">
            {{ workflowOutput.finished ? t('production.process_data_table.text_55bf161cae0a') : t('production.process_data_table.text_763f1c2543bd') }}
          </CompatTag>
        </span>
        <span v-else style="color:var(--cs-muted)">{{ t('production.process_data_table.text_4830d80976a4') }}</span>
        <span v-if="workflowRawInputsLabel" style="margin-left:12px;color:var(--cs-muted)">
          {{ t('production.process_data_table.required_material_banner_4a6867cddb5f', { materials: workflowRawInputsLabel }) }}
        </span>
      </template>
    </CompatAlert>
    <CompatAlert
      v-if="workflowShareHidden"
      data-testid="workflow-share-secret"
      class="sp-workflow-banner"
      type="info"
      :closable="false"
      show-icon
      :title="t('production.process_data_table.confidential_recipe_manual_entry_eea5193f1637')"
    />
    <CompatAlert
      v-if="qcHeldStatusUnknown"
      data-testid="qc-held-status-unknown"
      class="sp-workflow-banner sp-workflow-banner-warning"
      type="warning"
      :closable="false"
      show-icon
    >
      <template #title>
        <span>{{ t('production.process_data_table.text_0f94b1961b64') }}</span>
      </template>
      <div>
        {{ t('production.process_data_table.qc_picker_limitation_30eccfc5df8e') }}
        <CompatLink type="primary" underline="always" data-testid="qc-held-reload" @click="loadQcHeldBatches">{{ t('production.process_data_table.text_7bdd5ce1e298') }}</CompatLink>
      </div>
    </CompatAlert>
    <CompatAlert
      v-if="outputPorts.some((p) => p.skuResolved === false)"
      class="sp-workflow-banner sp-workflow-banner-warning"
      type="error"
      :closable="false"
      show-icon
      :title="t('production.process_data_table.invalid_output_sku_e4d1fdd0cbae')"
    />
    <CompatAlert
      v-if="unresolvedWorkflowRawInputs.length > 0"
      data-testid="workflow-input-invalid"
      class="sp-workflow-banner sp-workflow-banner-warning"
      type="error"
      :closable="false"
      show-icon
    >
      <template #title>
        <span>{{ t('production.process_data_table.text_acf0e4acd47c') }}</span>
      </template>
      <div>
        {{ t('production.process_data_table.invalid_raw_materials_dd7f61a98f19', { materials: unresolvedWorkflowRawInputs.map((p) => p.materialName || p.skuId).join('、') }) }}
        <CompatLink :href="workflowConfigHref" type="primary" underline="always">
          {{ t('production.process_data_table.text_d3f1d178f2ce') }}
        </CompatLink>
        {{ t('production.process_data_table.recreate_plan_suffix_97829a0817aa') }}
      </div>
    </CompatAlert>

    <!-- 缺口 14: 时限配在 workflow 工艺版本上, legacy 计划没有; 这道工序有状态才显示 -->
    <ProcessTimeLimitPanel
      v-if="workflowContext"
      ref="timeLimitPanelRef"
      :factory-id="factoryId"
      :plan-id="planId"
      :process-order="processOrder"
      :input-ports="workflowContext.inputs ?? []"
    />

    <!-- ====================================================================
         CARD LAYOUT
         One card per row. Same row model + editors as the grid, different
         visual wrapper. Expandable labor / mix sections rendered inline.
         ==================================================================== -->
    <template v-if="viewMode === 'card'">

      <!-- ====== 已小结区块 (默认折叠，点击展开只读历史行) ====== -->
      <div v-if="settledRows.length > 0" class="sp-settled-section">
        <div class="sp-settled-header" @click="settledExpanded = !settledExpanded">
          <span style="margin-right:4px"><component :is="settledExpanded ? ArrowDown : ArrowRight" /></span>
          <span>{{ t('production.process_data_table.settled_step_count_92413098cf08', { count: settledRows.length }) }}</span>
          <UBadge variant="soft" color="info" size="sm" style="margin-left:8px">{{ t('production.process_data_table.text_3b5ec3533b0e') }}</UBadge>
        </div>
        <template v-if="settledExpanded">
          <div v-for="row in settledRows" :key="row.clientRowId" class="sp-card sp-card-settled">
            <div class="sp-card-header">
              <UBadge variant="soft" color="info" size="sm" style="white-space:nowrap">{{ t('production.process_data_table.text_ffe92f89c820') }}</UBadge>
              <span v-if="row.batchNumber" class="sp-card-batchnum">{{ row.batchNumber }}</span>
              <span class="sp-settled-summary">{{ settledRowSummary(row) }}</span>
              <span v-if="row.interimSettledAt" class="sp-settled-ts">
                {{ t('production.process_data_table.settled_at_00ba31352e9f', { time: formatSettledAt(row.interimSettledAt) }) }}
              </span>
              <div style="flex:1" />
              <CompatButton
                v-if="hasHistory(row)"
                link size="small" :icon="Clock"
                :title="t('production.process_data_table.title_b2db0d03bb7d')"
                @click="openHistory(row)" />
            </div>
          </div>
        </template>
      </div>

      <div v-if="historicalRows.length > 0" class="sp-settled-section" data-testid="legacy-readonly-row">
        <div class="sp-settled-header">
          <span>{{ t('production.process_data_table.historical_row_count_7a4d07e02d9f', { count: historicalRows.length }) }}</span>
          <UBadge variant="soft" color="info" size="sm" style="margin-left:8px">{{ t('production.process_data_table.text_f0502b6bfaaf') }}</UBadge>
        </div>
        <div v-for="row in historicalRows" :key="row.clientRowId" class="sp-card sp-card-settled">
          <div class="sp-card-header">
            <UBadge variant="soft" color="info" size="sm">{{ t('production.process_data_table.text_5467922dce50') }}</UBadge>
            <span v-if="row.batchNumber" class="sp-card-batchnum">{{ row.batchNumber }}</span>
            <span class="sp-settled-summary">{{ settledRowSummary(row) }}</span>
            <div style="flex:1" />
            <CompatButton
              v-if="hasHistory(row)"
              link size="small" :icon="Clock"
              :title="t('production.process_data_table.title_cc7376fd5b69')"
              :aria-label="t('production.process_data_table.aria_label_cc7376fd5b69')"
              @click="openHistory(row)" />
          </div>
        </div>
      </div>

      <div v-for="(row, ri) in activeRows" :key="row.clientRowId" class="sp-card"
           :class="{ 'sp-card-saved': row.rowStatus === 'SAVED', 'sp-card-draft': row.rowStatus === 'DRAFT' }">

        <!-- Card header: row index + status tag + batch + warning + actions -->
        <div class="sp-card-header">
          <span class="sp-card-idx">#{{ ri + 1 }}</span>
          <CompatTag
            :type="row.submissionStatus === 'SUBMITTED' ? 'success' : row.rowStatus === 'DRAFT' ? 'warning' : 'info'"
            size="small" style="white-space:nowrap">
            {{ row.submissionStatus === 'SUBMITTED' ? t('production.process_data_table.text_a33928383c09') : row.rowStatus === 'DRAFT' ? t('production.process_data_table.text_2a2fd29bd27a') : t('production.process_data_table.text_50ef2f4cf6a4') }}
          </CompatTag>
          <CompatTooltip v-if="upstreamWarning(row)" :content="upstreamWarning(row)!" placement="top">
            <span style="color:var(--cs-warning);cursor:pointer"><Warning /></span>
          </CompatTooltip>
          <span v-if="row.batchNumber" class="sp-card-batchnum">{{ row.batchNumber }}</span>
          <span v-else class="sp-card-batchnum sp-card-batchnum-pending">{{ t('production.process_data_table.text_7a0226c7678e') }}</span>
          <div style="flex:1" />
          <CompatButton
            v-if="hasHistory(row)"
            link size="small" :icon="Clock"
            :title="t('production.process_data_table.title_cc7376fd5b69')"
            :aria-label="t('production.process_data_table.aria_label_cc7376fd5b69')"
            @click="openHistory(row)"
            style="margin-left:4px" />
          <CompatButton
            v-if="row.submissionStatus !== 'SUBMITTED'"
            type="danger" link size="small" :icon="Delete"
            :loading="row.deleting"
            :title="t('production.process_data_table.title_7b5509fba8d3')"
            :aria-label="t('production.process_data_table.aria_label_7b5509fba8d3')"
            @click="handleDelete(row)"
            style="margin-left:4px" />
        </div>

        <ProcessStockShortageAlert
          v-if="row.stockShortage"
          data-testid="stock-shortage-alert"
          :presentation="row.stockShortage"
          style="margin:8px 12px 0"
        />
        <CompatAlert
          v-if="row.blockingMessage"
          :title="row.blockingMessage"
          type="error"
          :closable="false"
          show-icon
          style="margin:8px 12px 0"
        />
        <!-- 缺口 06 配比核对 (表格模板有同一块, 改动需同步) -->
        <BlendRatioPanel
          :evaluation="blendEvaluation(row)"
          v-model:reason="row.blendReason"
          v-model:note="row.blendNote"
          :disabled="row.submissionStatus === 'SUBMITTED'"
          style="margin:8px 12px 0"
        />

        <!-- Card body: field grid -->
        <div class="sp-card-body">

          <div
            v-if="isPortOutputMode"
            data-testid="production-date"
            class="sp-card-field sp-card-field-full sp-reporting-date"
          >
            <label class="sp-card-label">{{ t('production.process_data_table.text_5f7ee6022bd9') }}</label>
            <CompatDatePicker
              v-model="row.productionDate"
              type="date"
              value-format="YYYY-MM-DD"
              style="width:160px"
              size="small"
            />
          </div>
          <div class="sp-card-field sp-card-field-full sp-stage-heading sp-stage-heading-primary">
            <span><b>①</b> {{ t('production.process_data_table.text_21477bfd41fb') }}</span>
            <small v-if="isPortOutputMode">{{ t('production.process_data_table.enter_by_workflow_port_ea64c1e0eee5') }}</small>
            <small v-else>{{ t('production.process_data_table.text_4df9a1ea65a1') }}</small>
          </div>
          <div v-if="isPortOutputMode" class="sp-card-field sp-card-field-full sp-port-section-note">
            <strong>{{ t('production.process_data_table.text_c0e5d6ec1f95') }}</strong>
            <span>{{ t('production.process_data_table.deduct_once_allocate_bom_419c740ea701') }}</span>
          </div>

          <!-- 修油: raw-material batch dropdown + out-weight -->
          <!-- 2026-08-02: 门从 isXiuYou 放开 —— 只要这行要用 workflow 原料端口就渲染,
               否则多输入工序(熟制=上游半成品+调料)看不到调料行却被校验拦住提交。 -->
          <template v-if="isXiuYou || usesAutoMaterialTotals(row)">
            <!--
              投入也按紧凑表格排 (与产出表同一套观感)。原来每条投入是一竖列
              label/下拉/label/数字堆叠, 多条并排时字段名逐条重复, 正是客户说的「散」。
            -->
            <template v-if="usesAutoMaterialTotals(row)">
              <div
                class="sp-card-field sp-card-field-full sp-in-table"
                :class="{ 'sp-in-table--sel': anyInputSelector(row) }"
              >
                <div class="sp-in-head" aria-hidden="true">
                  <span v-if="anyInputSelector(row)">{{ t('production.process_data_table.text_ecf48370147e') }}</span>
                  <span>{{ t('production.process_data_table.text_7b2c3765ee19') }}</span>
                  <span><i class="sp-required">*</i>{{ t('production.process_data_table.text_5496e44d2fec') }}</span>
                  <span>{{ t('production.process_data_table.text_a5ddd4d98236') }}</span>
                  <span>{{ t('production.process_data_table.text_a4152d73d258') }}</span>
                </div>
                <div
                  v-for="item in row.materialInputTotals"
                  :key="item.workflowPortId || item.materialTypeId"
                  data-testid="material-input-total"
                  class="sp-in-row"
                  :class="{ 'sp-port-unselected': !item.selected }"
                >
                  <span v-if="anyInputSelector(row)" class="sp-in-cell">
                    <CompatCheckbox
                      v-if="showPortSelector(portById(item.workflowPortId))"
                      :model-value="item.selected"
                      :disabled="portSelectionDisabled(portById(item.workflowPortId))"
                      data-testid="port-selected"
                      :aria-label="t('production.process_data_table.text_089b06fbebfd', { value1: String(item.materialName) })"
                      @change="(selected: boolean) => setPortSelected(row, portById(item.workflowPortId), selected)"
                    />
                  </span>
                  <span class="sp-in-cell">
                    <!-- 品名直接显示, 不给下拉: 主料/替代料的取舍由左侧「选用」勾选决定,
                         每个候选各占一行 —— 再套一层下拉是重复操作
                         (客户 2026-07-30:「都选用了 本次投入原料就不用下拉了」「替代料就是选用的」)。 -->
                    <span data-testid="bom-authorized-material-fixed" class="sp-fixed-material">
                      {{ item.materialName || item.materialTypeId }}
                    </span>
                    <!-- 端口有替代关系时才说明选法; 没得选时这行字和 * 是重复的 -->
                    <span
                      v-if="showPortSelector(portById(item.workflowPortId))"
                      class="sp-port-selection-hint"
                    >{{ portSelectionSummary(portById(item.workflowPortId)) }}</span>
                  </span>
                  <span class="sp-in-cell">
                    <span class="sp-inline-input" role="group" :aria-label="t('production.process_data_table.aria_label_555e44b15d02')">
                      <CompatInputNumber
                        v-model="item.quantity"
                        :disabled="!item.selected"
                        :min="0"
                        :precision="6"
                        controls-position="right"
                        @change="autoFillInputsByShare(row, item)"
                        size="small"
                        :aria-label="t('production.process_data_table.text_92e6670c7856', { value1: String(item.materialName) })"
                      />
                      <span data-testid="input-unit-readonly" class="sp-fixed-unit">{{ displayProcessUnit(item.unit) }}</span>
                    </span>
                  </span>
                  <!-- 生产仓可用量: 后端权威值, 独立成列 (客户 2026-07-31 要求不要和来源批次挤一起)。
                       表格模板有同一块, 改动需同步 (该文件历史上出现过两套模板漂移)。 -->
                  <span class="sp-in-cell">
                    <span
                      v-if="workshopStockText(item)"
                      data-testid="input-available-stock"
                      class="sp-in-stock"
                      :class="{ 'sp-in-stock-zero': workshopStockIsZero(item) }"
                    >{{ workshopStockText(item) }}</span>
                    <span v-if="supplyScopeText(item)" data-testid="input-supply-scope" class="sp-in-elsewhere">
                      {{ supplyScopeText(item) }}
                    </span>
                    <span
                      v-if="elsewhereStockText(item)"
                      data-testid="input-elsewhere-stock"
                      class="sp-in-elsewhere"
                    >{{ elsewhereStockText(item) }}</span>
                    <span
                      v-if="expiredStockText(item)"
                      data-testid="input-expired-stock"
                      class="sp-in-expired"
                    >{{ expiredStockText(item) }}</span>
                    <span
                      v-if="expiredElsewhereText(item)"
                      data-testid="input-expired-elsewhere"
                      class="sp-in-expired"
                    >{{ expiredElsewhereText(item) }}</span>
                  </span>
                  <span class="sp-in-cell sp-in-note">{{ t('production.process_data_table.text_12e2a578f00e') }}</span>
                </div>
              </div>
            </template>
            <template v-else>
            <div data-testid="legacy-raw-batch-picker" class="sp-card-field">
              <label class="sp-card-label">{{ t('production.process_data_table.text_89c47ef5e018') }}</label>
              <CompatSelect
                v-model="row.rawBatchId"
                :loading="rawBatchLoading"
                :placeholder="t('production.process_data_table.placeholder_c7eb4571fdba')"
                filterable clearable
                style="width:100%" size="small">
                <CompatOption
                  v-for="b in rawBatchOptions" :key="b.id"
                  :label="rawBatchLabel(b)" :value="b.id"
                  :disabled="rawBatchAvailable(b) <= 0" />
                <!-- 防呆(load-race 修复): loading 时用独立 #loading slot, 不落回 #empty —— 否则
                     el-select 内部逻辑 (loading || 无选项 → 渲染 #empty) 会在"还在加载"时也显示
                     "暂无可用批次", 让操作员误以为真无库存, 首次打开必闪现空态。 -->
                <template #loading>
                  <span style="padding:8px;color:var(--cs-muted);font-size:12px">
                    <span class="is-loading" style="vertical-align:-2px"><Loading /></span> {{ t('production.process_data_table.text_159874e8729d') }}
                  </span>
                </template>
                <template #empty>
                  <span style="padding:8px;color:var(--cs-muted);font-size:12px">{{ t('production.process_data_table.text_045d81519dbe') }}</span>
                </template>
              </CompatSelect>
              <!-- 防呆: 未选批次时内联红色提示 (Rule 1 + 4位一体: 预先显示边界) -->
              <span v-if="!row.rawBatchId" style="display:block;margin-top:3px;font-size:11px;color:var(--cs-danger)">
                {{ t('production.process_data_table.text_d5eab3e72e31') }}
              </span>
              <!-- 防呆: 未落仓批次已从下拉隐藏, 显式提示原因 (Rule 5: 不做 dead-end) -->
              <span v-if="rawBatchExcludedNoWarehouseCount > 0" style="display:block;margin-top:3px;font-size:11px;color:var(--cs-warning)">
                {{ t('production.process_data_table.batches_without_warehouse_0c5c169b3ffa', { count: rawBatchExcludedNoWarehouseCount }) }}
              </span>
            </div>
            <div class="sp-card-field">
              <label class="sp-card-label">{{ firstProcessInputLabel }}</label>
              <span class="sp-inline-input" role="group" :aria-label="t('production.process_data_table.text_64f098f25a48', { value1: String(firstProcessInputLabel) })">
                <CompatInputNumber
                  v-model="row.rawBatchQty"
                  :min="0" :precision="2"
                  controls-position="right"
                  size="small" />
                <span data-testid="input-unit-readonly" class="sp-fixed-unit">{{ displayProcessUnit(processUnits.inputUnit) }}</span>
              </span>
            </div>
            </template>
          </template>

          <!--
            单来源上游 (焯水/滚揉/去舌苔/定量包装): 含半成品库存(SFI)/成品库存(FG)选项。
            去舌苔原来单独写了一份一模一样的分支, 已合并 —— 两份的差别只有 isQidiao 的投入量块,
            而那块本来就带 v-if, 留两份纯粹是等着漂移。
          -->
          <template v-else-if="isSingleSource">
            <div class="sp-card-field">
              <label class="sp-card-label">{{ sourceTitle }}</label>
              <!--
                唯一候选批次: 直接显示批次, 不给下拉 (客户 2026-07-30「只有一个批次时自动选中,
                不要让用户多点一次」)。表格模板有同一块, 改动需同步。
              -->
              <span
                v-if="soleSingleUpstreamCandidate()"
                data-testid="upstream-batch-fixed"
                class="sp-fixed-batch"
                :title="soleSingleUpstreamCandidate()!.label"
              >{{ soleSingleUpstreamCandidate()!.label }}</span>
              <CompatSelect
                v-else
                :model-value="singleUpstreamSelectKey(row)"
                @change="(v: string) => onSingleUpstreamSelect(row, v)"
                :placeholder="sourcePickerPlaceholder"
                filterable clearable
                :filter-method="onBatchSelectFilter"
                @visible-change="onBatchSelectVisibleChange"
                :loading="sfiLoading"
                :aria-label="sourceTitle"
                style="width:100%" size="small">
                <CompatOptionGroup v-if="wipOptionsDisplay.length" :label="t('production.process_data_table.label_e38e6c379a4d')">
                  <CompatOption
                    v-for="item in wipOptionsDisplay" :key="item.batchNumber"
                    :label="wipLabel(item)"
                    :value="srcKey(SRC_WIP, item.batchNumber)"
                    :disabled="wipDisabled(item)" />
                </CompatOptionGroup>
                <CompatOptionGroup v-if="sfiOptionsDisplay.length" :label="sfiGroupLabel">
                  <CompatOption
                    v-for="s in sfiOptionsDisplay" :key="'sfi-' + s.intermediateBatchNo"
                    :label="sfiLabel(s)"
                    :value="srcKey(SRC_SFI, s.intermediateBatchNo)"
                    :disabled="sfiDisabled(s)" />
                </CompatOptionGroup>
                <CompatOptionGroup v-if="fgOptionsDisplay.length" :label="fgGroupLabel">
                  <CompatOption
                    v-for="f in fgOptionsDisplay" :key="'fg-' + f.batchNumber"
                    :label="fgLabel(f)"
                    :value="srcKey(SRC_FG, f.batchNumber)"
                    :disabled="fgAvailable(f) <= 0" />
                </CompatOptionGroup>
              </CompatSelect>
            </div>
            <!-- 成品工序: 实际投入量可手填 (2026-07-30 Steve 拍板: 投入不一定等于上一道产出).
                 未填时沿用所选批次可用量; 超量只提示不阻断, 账实差异由盘点纠正. -->
            <div v-if="isQidiao" class="sp-card-field">
              <label class="sp-card-label">{{ t('production.process_data_table.text_570fcc849fd4') }}</label>
              <CompatInputNumber
                v-model="row.finishedInputKg"
                :min="0" :precision="3" :controls="false"
                :placeholder="String(resolvedFinishedInputKg(row) ?? '')"
                data-testid="finished-input-kg"
                :aria-label="t('production.process_data_table.aria_label_570fcc849fd4')"
                style="width:100%" size="small" />
              <div v-if="finishedInputOverAvailableHint(row)" class="sp-input-warn">
                {{ finishedInputOverAvailableHint(row) }}
              </div>
              <div v-else-if="row.finishedInputKg == null" class="sp-input-hint">
                {{ t('production.process_data_table.blank_uses_available_stock_dad0908daef2', { quantity: resolvedFinishedInputKg(row) ?? '—' }) }}
              </div>
            </div>
          </template>

          <!-- 多来源混批: configured by ProductWorkProcess.allowMultipleUpstreamSources -->
          <template v-if="isMultiSource">
            <div data-testid="upstream-sources-toggle" class="sp-card-field sp-card-field-full">
              <label class="sp-card-label">{{ sourceTitle }}</label>
              <UButton color="neutral" variant="link" size="sm" @click="row.mixExpanded = !row.mixExpanded" style="font-size:12px">
                <span style="margin-right:3px"><component :is="row.mixExpanded ? ArrowDown : ArrowRight" /></span>
                {{ formatSourceFeedSummary(row.upstreamSources.length, row.upstreamSources.reduce((s, x) => s + (x.feedQuantityKg || 0), 0), processUnits.inputUnit) }}
              </UButton>
            </div>
            <!--
              Mix expanded inline —— 行式投入表, 与产出表同一套观感。
              表格模式共用同一个子组件 (原来三份 flex 行实现已合一)。
            -->
            <ProcessInputSourceTable
              v-if="row.mixExpanded"
              class="sp-card-field sp-card-field-full sp-card-expand-section"
              :views="inputSourceViews(row)"
              :hint="t('production.process_data_table.workflow_batch_quantity_hint_ecb00837dbee')"
              :loading="sfiLoading"
              :show-add-source="workflowUpstreamInputs.length === 0"
              :add-source-label="t('production.process_data_table.add_source_label_cceff01ef38c')"
              :batch-placeholder="sourcePickerPlaceholder"
              @toggle-select="(index: number, selected: boolean) => onInputSourceToggle(row, index, selected)"
              @select-batch="(index: number, key: string) => onInputSourceBatchSelect(row, index, key)"
              @remove="(index: number) => onInputSourceRemove(row, index)"
              @add-same-material="(index: number) => onInputSourceAdd(row, row.upstreamSources[index])"
              @add-source="() => onInputSourceAdd(row)"
              @filter-batches="onBatchSelectFilter"
              @batch-picker-visible="onBatchSelectVisibleChange"
            />
          </template>

          <div
            v-if="needsPotCount"
            data-testid="seasoning-pot-count"
            class="sp-card-field sp-card-field-full sp-card-expand-section"
          >
            <label class="sp-card-label">{{ t('production.process_data_table.text_41524330e6d1') }}</label>
            <CompatInputNumber
              :model-value="row.potCount"
              @update:model-value="(v: number) => onPotCountChange(row, v)"
              :min="1"
              :precision="0"
              size="small"
              style="width:100px"
            />
            <span style="font-size:12px;color:var(--cs-muted)">{{ potSplitHint(row) }}</span>
          </div>

          <div class="sp-card-field sp-card-field-full sp-stage-heading">
            <span><b>②</b> {{ t('production.process_data_table.text_ac34643690a9') }}</span>
            <!-- 端口模式下开始/结束时间与人数已并进下方产出行, 这里只剩工序参数 -->
            <small v-if="isPortOutputMode">{{ t('production.process_data_table.work_params_per_output_39f793f4b998') }}</small>
            <small v-else>{{ t('production.process_data_table.work_params_before_labor_b6538fea92c9') }}</small>
          </div>
          <!-- Generic columns from config (skip special-cased keys) -->
          <template v-for="col in cols" :key="col.key">
            <div
              v-if="!excludedColKeys.includes(col.key)"
              class="sp-card-field"
              :class="{ 'sp-card-field-auto': col.type === 'auto' || col.type === 'readonly' }">
              <label class="sp-card-label">
                {{ col.label }}
                <!-- A: 自定义字段列头轻提示 (由管理员在工序配置里定义) -->
                <CompatTooltip v-if="isCustomFieldCol(col.key)" :content="t('production.process_data_table.content_b530655ba555')" placement="top">
                  <span class="sp-th-custom-hint"><QuestionFilled /></span>
                </CompatTooltip>
              </label>

              <CompatInputNumber
                v-if="col.type === 'number'"
                :model-value="(row.fields[col.key] as number) ?? undefined"
                @update:model-value="(v: number) => row.fields[col.key] = v"
                :min="0" :precision="fieldPrecision(col.key)"
                controls-position="right"
                :data-testid="isCustomFieldCol(col.key) ? `custom-field-${col.key}` : isSingleSource && ['input', 'before'].includes(col.key) ? 'single-source-input-quantity' : undefined"
                style="width:160px" size="small" />
              <div
                v-if="isCustomFieldCol(col.key) && paramStandardText(col.key)"
                class="sp-param-hint"
                :class="{ 'sp-param-hint-bad': paramOutOfRange(row, col.key) }"
                :data-testid="`custom-field-standard-${col.key}`">
                <template v-if="paramOutOfRange(row, col.key)">
                  {{ paramOutOfRange(row, col.key) === 'HIGH' ? t('production.process_data_table.text_cde6311d914f') : t('production.process_data_table.text_fd9b72d8dec6') }} ·
                </template>
                {{ paramStandardText(col.key) }}
              </div>

              <CompatDatePicker
                v-else-if="col.type === 'date'"
                :model-value="(row.fields[col.key] as string) || undefined"
                @update:model-value="(v: string) => row.fields[col.key] = v"
                type="date" value-format="YYYY-MM-DD"
                style="width:160px" size="small" />

              <!-- daterange picker: card mode full-width -->
              <CompatDatePicker
                v-else-if="col.type === 'daterange'"
                :model-value="(row.fields[col.key] as [string,string]) || null"
                @update:model-value="(v: [string,string] | null) => row.fields[col.key] = v ?? null"
                type="daterange"
                range-separator="~"
                :start-placeholder="t('production.process_data_table.start_placeholder_760506491eef')"
                :end-placeholder="t('production.process_data_table.end_placeholder_895cd52fbbb6')"
                value-format="YYYY-MM-DD"
                style="width:100%" size="small" />

              <CompatInput
                v-else-if="col.type === 'text'"
                :model-value="(row.fields[col.key] as string) ?? ''"
                @update:model-value="(v: string) => row.fields[col.key] = v"
                :disabled="row.submissionStatus === 'SUBMITTED' || isReadOnlyRow(row)"
                :data-testid="`custom-field-${col.key}`"
                style="width:160px" size="small" />

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'reverseInput'" class="sp-readonly">
                {{ calcReverseInput(row) != null ? `${calcReverseInput(row)!.toFixed(2)}${processUnits.inputUnit}` : '—' }}
              </span>

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'yield'" class="sp-readonly">
                {{ calcYield(row) != null ? calcYield(row)!.toFixed(2) + '%' : '—' }}
              </span>

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'remaining'" class="sp-readonly"
                :style="{ color: calcRemaining(row) != null && calcRemaining(row)! <= 0 ? 'var(--cs-danger)' : undefined }">
                {{ calcRemaining(row) != null ? calcRemaining(row)!.toFixed(2) : '—' }}
              </span>

              <!-- totalHours shown in the labor expander below; skip inline -->
              <span v-else-if="col.type === 'auto' && col.autoCalc === 'totalHours'" />

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedInbound'" class="sp-readonly">
                {{ finishedInboundQuantity(row) ?? '—' }} {{ displayProcessUnit(processUnits.outputUnit) }}
              </span>

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedRemaining'" class="sp-readonly">
                {{ finishedInboundQuantity(row) ?? '—' }} {{ displayProcessUnit(processUnits.outputUnit) }}
              </span>

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedWeight'" class="sp-readonly">
                {{ formattedWeight(finishedWeightKg(row)) }}
                <small style="display:block;color:var(--cs-muted)">{{ unitNetWeightText() }}</small>
              </span>

              <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedInboundWeight'" class="sp-readonly">
                {{ formattedWeight(finishedWeightKg(row, true)) }}
              </span>

              <span v-else-if="col.type === 'readonly'" class="sp-readonly">
                {{ row.fields[col.key] ?? '—' }}
              </span>
            </div>
          </template>

          <!-- ============================================================
               2B.2 多产出 (fan-out): N 个产出端口各自只读品名(+成品/半成品标签) + 填数量。
               产品/端口由 workflow 图固定 (fool-proof Rule 2/3 — 不给操作员自由选产品), 始终展开
               (核心必填录入, 不折叠隐藏)。

               作业时间与人数原本是上面独立的一节, 客户实测反馈布局散 —— 同一个产出品名在一张卡里
               要出现三次。现已并进产出行, 品名只出现一次; 表格模式共用同一个子组件。
               ============================================================ -->
          <ProcessOutputTable
            v-if="isPortOutputMode"
            data-testid="process-output-table"
            class="sp-card-field sp-card-field-full"
            :views="outputViews(row)"
            :show-cost-allocation="requiresManualCostAllocation(row)"
            :hint="t('production.process_data_table.workflow_fixed_sku_unit_618762083ea1')"
            :orphan-byproduct-notice="outputPartition.orphanNotice"
            @toggle-select="(portId: string, selected: boolean) => onOutputPortToggle(row, portId, selected)"
            @output-quantity-change="(portId: string, quantity: number | null) => onOutputQuantityChange(row, portId, quantity)"
            @open-spec="openSpecDialog"
          />

          <!-- Labor expander -->
          <div v-if="!isPortOutputMode" class="sp-card-field sp-card-field-full">
            <label class="sp-card-label">{{ t('production.process_data_table.text_b24c8b905cb4') }}</label>
            <UButton color="neutral" variant="link" size="sm" @click="row.laborExpanded = !row.laborExpanded" style="font-size:12px">
              <span style="margin-right:3px"><component :is="row.laborExpanded ? ArrowDown : ArrowRight" /></span>
              {{ t('production.process_data_table.labor_hours_spaced_f4051b76ea63', { hours: calcTotalHours(row).toFixed(1), count: row.laborSegments.length }) }}
            </UButton>
          </div>
          <div v-if="!isPortOutputMode && row.laborExpanded" class="sp-card-field sp-card-field-full sp-card-expand-section">
            <div style="font-size:12px;font-weight:600;color:var(--cs-text);margin-bottom:8px">
              {{ t('production.process_data_table.labor_entry_batch_46b05552aee7', { batch: row.batchNumber || t('production.process_data_table.text_d611b860c179') }) }}
            </div>
            <WorkHoursTable v-model="row.laborSegments" />
          </div>

        </div><!-- /.sp-card-body -->
        <section
          v-if="row.inputAllocations.length"
          class="sp-allocation-result"
          data-testid="automatic-input-allocations"
          :aria-label="t('production.process_data_table.aria_label_819ecb2ee56f')"
        >
          <div class="sp-allocation-result-title">
            <strong><span><Check /></span> {{ t('production.process_data_table.text_819ecb2ee56f') }}</strong>
            <span>{{ t('production.process_data_table.text_567a4dd640c0') }}</span>
          </div>
          <div class="sp-allocation-result-list">
            <div
              v-for="allocation in row.inputAllocations"
              :key="`${allocation.materialBatchId}-${allocation.allocationOrder}`"
              class="sp-allocation-result-item"
              data-testid="automatic-input-allocation"
            >
              <CompatTag size="small" :type="allocationSourceTagType(allocation.sourceType)">
                {{ allocationSourceLabel(allocation.sourceType) }}
              </CompatTag>
              <strong>{{ allocation.materialName || allocation.materialTypeId }}</strong>
              <span>{{ t('production.process_output_table.copy_3a241f8adb1b', { batch: allocation.batchNumber || allocation.materialBatchId }) }}</span>
              <span>{{ allocation.quantity }} {{ displayProcessUnit(allocation.unit) }}</span>
              <span v-if="allocation.unitPrice != null">{{ t('production.process_data_table.batch_moving_average_cost_8f6026fffb74', { price: Number(allocation.unitPrice).toFixed(4), unit: displayProcessUnit(allocation.unit) }) }}</span>
              <strong v-if="allocation.totalCost != null" class="sp-allocation-cost">{{ t('production.process_data_table.allocation_cost_580d9e1d98ea', { cost: Number(allocation.totalCost).toFixed(2) }) }}</strong>
              <span v-else class="sp-allocation-cost-missing">{{ t('production.process_data_table.text_806358849e47') }}</span>
            </div>
          </div>
        </section>
        <div class="sp-card-submit">
          <div class="sp-card-submit-copy">
            <strong><b>④</b> {{ t('production.process_data_table.text_9ebe36f8cf23') }}</strong>
            <span>{{ t('production.process_data_table.submit_locks_and_allocates_2dc4f16666cf') }}</span>
          </div>
          <UButton color="neutral"
            variant="outline"
            class="sp-draft-action"
            :loading="row.saving"
            :disabled="!!draftSaveDisabledReason(row) || row.saving"
            :title="draftSaveDisabledReason(row) || t('production.process_data_table.text_d3aab059c70d')"
            @click="handleSave(row, 'draft')"
          >{{ t('production.process_data_table.text_5329e3f0ee46') }}</UButton>
          <!--
            disabled 元素不触发鼠标事件, 原生 title 弹不出来也没法调速度。
            用 el-tooltip 包一层 span 才能既显示原因又立刻弹出(show-after=0)。
          -->
          <el-tooltip
            :content="submitDisabledReason(row) || t('production.process_data_table.text_e7897859664f')"
            placement="top"
            :show-after="0"
            :hide-after="0"
          >
            <span class="sp-submit-wrap">
              <CompatButton
                type="primary" size="large" :icon="Check"
                class="sp-submit-primary" data-testid="process-report-submit"
                :loading="row.saving"
                :disabled="!!submitDisabledReason(row) || row.saving"
                @click="handleSave(row, 'submit')"
              >{{ t('production.process_data_table.text_d54c7cc9a5af') }}</CompatButton>
            </span>
          </el-tooltip>
        </div>
        <!--
          防呆 Rule 1「预先显示边界」: 提交按钮 disabled 时, 原因必须直接印在按钮旁边。
          原来只有两条路给出原因 —— :title 原生提示, 以及 handleSave 里的 sticky 报错。
          但 disabled 元素不触发鼠标事件, title 多数浏览器不显示; click 也进不去 handleSave,
          那条报错永远弹不出来。用户看到的就是一个灰按钮、点了没反应、悬停也没提示。
        -->
        <div v-if="submitDisabledReason(row)" class="sp-blocked-hint" role="status">
          <span><Warning /></span>
          <span>{{ t('production.process_data_table.submission_blocked_578aaeb67499', { reason: submitDisabledReason(row) }) }}</span>
        </div>
      </div><!-- /v-for cards -->

      <!-- Add row button (card mode) -->
      <div style="margin-top:8px">
        <CompatAlert
          v-if="addRowBlockedReason && !sfiLoading && !fgLoading"
          :title="addRowBlockedReason"
          type="warning"
          :closable="false"
          show-icon
          style="margin-bottom:8px"
        />
        <CompatButton
          data-testid="add-process-row"
          :icon="Plus"
          :disabled="!!addRowBlockedReason"
          :title="addRowBlockedReason || t('production.process_data_table.text_1a3f4d6fb64e')"
          @click="addRow"
          style="width:100%"
          plain>{{ t('production.process_data_table.text_d6f516ba2ad3') }}</CompatButton>
      </div>
    </template>

    <!-- ====================================================================
         GRID LAYOUT (original flat spreadsheet table)
         ==================================================================== -->
    <template v-else>
    <!-- Flat spreadsheet table -->
    <div class="sp-table-scroll">
      <table class="sp-grid">
        <!-- ================================================================
             Header row
             ================================================================ -->
        <thead>
          <tr>
            <th class="sp-th sp-th-status">{{ t('production.process_data_table.text_6320b4a8722a') }}</th>
            <th v-if="isPortOutputMode" class="sp-th sp-th-date">{{ t('production.process_data_table.text_5f7ee6022bd9') }}</th>

            <!-- 修油: raw batch + out-weight cols appear before generic cols -->
            <!-- 2026-08-02: 与下面 tbody 的门**必须逐字一致**, 否则整行错位(见下方注释)。 -->
            <template v-if="isXiuYou || workflowRawInputs.length > 0">
              <th class="sp-th">{{ workflowRawInputs.length ? t('production.process_data_table.text_bd2207127556') : t('production.process_data_table.text_89c47ef5e018') }}</th>
              <th class="sp-th sp-th-num">{{ workflowRawInputs.length ? t('production.process_data_table.text_5496e44d2fec') : firstProcessInputLabel }}</th>
              <!-- 「生产仓可用」独立成列 —— 条件必须与下面 tbody 的第三个 <td> 严格互为镜像:
                   tbody 用的是 usesAutoMaterialTotals(row) (行级, 含 !row.legacyExplicitRawInput),
                   thead 是表级只能用 workflowRawInputs.length, 所以 legacy 行补一个空 <td> 占位。
                   缺了这一格, 从这列往后**整行都会错位一格** (卡片模板已有表头, 表格模板漏过一次)。 -->
              <th v-if="workflowRawInputs.length" class="sp-th">{{ t('production.process_data_table.text_a5ddd4d98236') }}</th>
            </template>

            <!-- 单来源上游 (含去舌苔 —— 原来是重复的第二份分支, 表头完全一样) -->
            <template v-else-if="isSingleSource">
              <th class="sp-th">{{ sourceTitle }}</th>
            </template>

            <!-- 多来源混批 (rendered as expander cell) -->
            <template v-else-if="isMultiSource">
              <th class="sp-th">{{ sourceTitle }}</th>
            </template>

            <th v-if="needsPotCount" class="sp-th sp-th-num">{{ t('production.process_data_table.text_40b7ff913048') }}</th>

            <!-- Generic cols from config (skip special-cased keys) -->
            <template v-for="col in cols" :key="col.key">
              <th v-if="!excludedColKeys.includes(col.key)"
                  class="sp-th"
                  :class="{
                    'sp-th-num': col.type === 'number' || col.type === 'auto',
                    'sp-th-date': col.type === 'date',
                    'sp-th-daterange': col.type === 'daterange',
                  }">
                {{ col.label }}
                <!-- A: 自定义字段列头轻提示 (由管理员在工序配置里定义) -->
                <CompatTooltip v-if="isCustomFieldCol(col.key)" :content="t('production.process_data_table.content_b530655ba555')" placement="top">
                  <span class="sp-th-custom-hint"><QuestionFilled /></span>
                </CompatTooltip>
              </th>
            </template>

            <!-- System batch (readonly) -->
            <th class="sp-th sp-th-batch">{{ t('production.process_data_table.text_cb5386f1a98a') }}</th>
            <!-- Labor expander trigger -->
            <th v-if="!isPortOutputMode" class="sp-th sp-th-labor">{{ t('production.process_data_table.text_b24c8b905cb4') }}</th>
            <!-- Actions -->
            <th class="sp-th sp-th-actions">{{ t('production.process_data_table.text_ed31fbb483ee') }}</th>
          </tr>
        </thead>

        <!-- ================================================================
             已小结区块 (BY_STOCK 小结后已转结行，默认折叠，只读显示)
             ================================================================ -->
        <tbody v-if="settledRows.length > 0">
          <!-- Banner row: 折叠/展开控制 -->
          <tr class="sp-settled-banner">
            <td :colspan="999">
              <UButton color="neutral" variant="link" size="sm" @click="settledExpanded = !settledExpanded"
                         style="font-size:12px;padding:2px 4px">
                <span style="margin-right:4px"><component :is="settledExpanded ? ArrowDown : ArrowRight" /></span>
                {{ t('production.process_data_table.settled_step_count_92413098cf08', { count: settledRows.length }) }}
              </UButton>
            </td>
          </tr>
          <!-- Settled rows: compact read-only -->
          <template v-if="settledExpanded">
            <tr v-for="row in settledRows" :key="row.clientRowId" class="sp-tr sp-tr-settled">
              <td class="sp-td sp-td-status">
                <UBadge variant="soft" color="info" size="sm" style="white-space:nowrap">{{ t('production.process_data_table.text_ffe92f89c820') }}</UBadge>
              </td>
              <td v-if="isPortOutputMode" data-testid="production-date" class="sp-td sp-td-date">
                <CompatDatePicker
                  v-model="row.productionDate"
                  type="date"
                  value-format="YYYY-MM-DD"
                  style="width:130px"
                  size="small"
                />
              </td>
              <td class="sp-td" style="color:var(--cs-muted);font-size:12px">
                {{ settledRowSummary(row) }}
              </td>
              <td class="sp-td sp-td-batch">
                <span class="sp-readonly sp-batch-num">{{ row.batchNumber || '—' }}</span>
              </td>
              <td class="sp-td" style="font-size:11px;color:#c0c4cc;white-space:nowrap">
                {{ formatSettledAt(row.interimSettledAt) }}
              </td>
              <!-- 已小结只读行: colspan=999 铺满剩余列, 不用 .sp-td-actions (sticky right:0
                   在跨列 colspan 单元格上会产生错位; 该按钮只是查看历史, 非防呆焦点)。 -->
              <td class="sp-td" style="text-align:center;white-space:nowrap" :colspan="999">
                <CompatButton
                  v-if="hasHistory(row)"
                  link size="small" :icon="Clock"
                  :title="t('production.process_data_table.title_b2db0d03bb7d')"
                  @click="openHistory(row)" />
              </td>
            </tr>
          </template>
        </tbody>

        <tbody v-if="historicalRows.length > 0" data-testid="legacy-readonly-row">
          <tr class="sp-settled-banner">
            <td :colspan="999">{{ t('production.process_data_table.historical_rows_locked_443933c60596', { count: historicalRows.length }) }}</td>
          </tr>
          <tr v-for="row in historicalRows" :key="row.clientRowId" class="sp-tr sp-tr-settled">
            <td class="sp-td"><UBadge variant="soft" color="info" size="sm">{{ t('production.process_data_table.text_5467922dce50') }}</UBadge></td>
            <td class="sp-td">{{ settledRowSummary(row) }}</td>
            <td class="sp-td sp-td-batch"><span class="sp-readonly sp-batch-num">{{ row.batchNumber || '—' }}</span></td>
            <td class="sp-td" :colspan="999">
              <CompatButton
                v-if="hasHistory(row)"
                link size="small" :icon="Clock"
                :title="t('production.process_data_table.title_cc7376fd5b69')"
                :aria-label="t('production.process_data_table.aria_label_cc7376fd5b69')"
                @click="openHistory(row)" />
            </td>
          </tr>
        </tbody>

        <tbody>
          <template v-for="(row, ri) in activeRows" :key="row.clientRowId">
            <!-- ============================================================
                 Main data row
                 ============================================================ -->
            <tr :class="['sp-tr', ri % 2 === 0 ? 'sp-tr-even' : 'sp-tr-odd', { 'sp-tr-saved': row.rowStatus === 'SAVED', 'sp-tr-draft': row.rowStatus === 'DRAFT' }]">

              <!-- Status tag -->
              <td class="sp-td sp-td-status">
                <CompatTag
                  :type="row.submissionStatus === 'SUBMITTED' ? 'success' : row.rowStatus === 'DRAFT' ? 'warning' : 'info'"
                  size="small" style="white-space:nowrap">
                  {{ row.submissionStatus === 'SUBMITTED' ? t('production.process_data_table.text_a33928383c09') : row.rowStatus === 'DRAFT' ? t('production.process_data_table.text_2a2fd29bd27a') : t('production.process_data_table.text_50ef2f4cf6a4') }}
                </CompatTag>
                <CompatTooltip v-if="upstreamWarning(row)" :content="upstreamWarning(row)!" placement="top">
                  <span style="color:var(--cs-warning);margin-left:3px;cursor:pointer"><Warning /></span>
                </CompatTooltip>
              </td>

              <!-- 生产日期 ——
                   🔴 这一格此前**只有 <th> 没有 <td>**(表头 3712 行), 于是从「投料物料」起整行
                   左移一格: 用户在「生产日期」列看到的是原料名、在「投料物料」列看到的是数量框。
                   更糟的是它同时把流程堵死 —— canSubmitRow 要求 productionDate
                   (「请选择生产日期」), 而唯一能填它的控件只存在于**卡片模板**(3210 行)与
                   **已小结只读行**(3783 行), 表格模式下压根填不了 → 投料数量框永远 disabled,
                   「正式报工」永远点不亮。2026-08-01 走查时在 prod 撞到。
                   ⚠️ 卡片/表格两套模板本来就容易漂 (本文件多处注释都在提醒), 这里是又一例。 -->
              <td v-if="isPortOutputMode" data-testid="production-date" class="sp-td sp-td-date">
                <CompatDatePicker
                  v-model="row.productionDate"
                  type="date"
                  value-format="YYYY-MM-DD"
                  :placeholder="t('production.process_data_table.placeholder_680c78ec60f4')"
                  style="width:130px"
                  size="small"
                  :disabled="row.submissionStatus === 'SUBMITTED'"
                />
              </td>

              <!-- ---- 修油: raw-material batch dropdown ---- -->
              <!-- 门与上面 thead 逐字一致: isXiuYou || workflowRawInputs.length > 0 -->
              <template v-if="isXiuYou || workflowRawInputs.length > 0">
                <template v-if="usesAutoMaterialTotals(row)">
                  <td class="sp-td">
                    <div v-for="item in row.materialInputTotals" :key="item.workflowPortId || item.materialTypeId">
                      <!-- 卡片模板有同一块, 改动需同步 (该文件历史上出现过两套模板漂移)。 -->
                      <span data-testid="bom-authorized-material-fixed" class="sp-fixed-material">
                        {{ item.materialName || item.materialTypeId }}
                      </span>
                    </div>
                  </td>
                  <td class="sp-td sp-td-num">
                    <div
                      v-for="item in row.materialInputTotals"
                      :key="item.workflowPortId || item.materialTypeId"
                      data-testid="material-input-total"
                      :class="{ 'sp-port-unselected': !item.selected }"
                      style="display:flex;align-items:center;gap:4px;margin-bottom:4px"
                    >
                      <CompatCheckbox
                        v-if="showPortSelector(portById(item.workflowPortId))"
                        :model-value="item.selected"
                        :disabled="portSelectionDisabled(portById(item.workflowPortId))"
                        data-testid="port-selected"
                        @change="(selected: boolean) => setPortSelected(row, portById(item.workflowPortId), selected)"
                      >{{ t('production.process_data_table.text_ecf48370147e') }}</CompatCheckbox>
                      <CompatInputNumber
                        v-model="item.quantity"
                        :disabled="!item.selected"
                        :min="0"
                        :precision="6"
                        controls-position="right"
                        @change="autoFillInputsByShare(row, item)"
                        style="width:110px"
                        size="small"
                      />
                      <span data-testid="input-unit-readonly" class="sp-fixed-unit">{{ displayProcessUnit(item.unit) }}</span>
                    </div>
                  </td>
                  <!-- 生产仓可用量独立成列 —— 卡片模板有同一块, 改动需同步。 -->
                  <td class="sp-td">
                    <div v-for="item in row.materialInputTotals" :key="item.workflowPortId || item.materialTypeId">
                      <span
                        v-if="workshopStockText(item)"
                        data-testid="input-available-stock"
                        class="sp-in-stock"
                        :class="{ 'sp-in-stock-zero': workshopStockIsZero(item) }"
                      >{{ workshopStockText(item) }}</span>
                      <span v-if="supplyScopeText(item)" data-testid="input-supply-scope" class="sp-in-elsewhere">
                        {{ supplyScopeText(item) }}
                      </span>
                      <span
                        v-if="elsewhereStockText(item)"
                        data-testid="input-elsewhere-stock"
                        class="sp-in-elsewhere"
                      >{{ elsewhereStockText(item) }}</span>
                      <span
                        v-if="expiredStockText(item)"
                        data-testid="input-expired-stock"
                        class="sp-in-expired"
                      >{{ expiredStockText(item) }}</span>
                      <span
                        v-if="expiredElsewhereText(item)"
                        data-testid="input-expired-elsewhere"
                        class="sp-in-expired"
                      >{{ expiredElsewhereText(item) }}</span>
                    </div>
                  </td>
                </template>
                <template v-else>
                <td class="sp-td">
                  <CompatSelect
                    data-testid="legacy-raw-batch-picker"
                    v-model="row.rawBatchId"
                    :loading="rawBatchLoading"
                    :placeholder="t('production.process_data_table.placeholder_c7eb4571fdba')"
                    filterable
                    clearable
                    style="width:220px"
                    size="small">
                    <CompatOption
                      v-for="b in rawBatchOptions"
                      :key="b.id"
                      :label="rawBatchLabel(b)"
                      :value="b.id"
                      :disabled="rawBatchAvailable(b) <= 0" />
                    <!-- 防呆(load-race 修复): 见卡片视图同款注释 — 独立 #loading slot 防"加载中"误显"暂无" -->
                    <template #loading>
                      <span style="padding:8px;color:var(--cs-muted);font-size:12px">
                        <span class="is-loading" style="vertical-align:-2px"><Loading /></span> {{ t('production.process_data_table.text_159874e8729d') }}
                      </span>
                    </template>
                    <template #empty>
                      <span style="padding:8px;color:var(--cs-muted);font-size:12px">{{ t('production.process_data_table.text_045d81519dbe') }}</span>
                    </template>
                  </CompatSelect>
                  <!-- 防呆: 未选批次时内联红色提示 (Rule 1 + 4位一体: 预先显示边界) -->
                  <div v-if="!row.rawBatchId" style="margin-top:2px;font-size:11px;color:var(--cs-danger);white-space:nowrap">
                    {{ t('production.process_data_table.text_fe6341164444') }}
                  </div>
                  <!-- 防呆: 未落仓批次已从下拉隐藏, 显式提示原因 (Rule 5: 不做 dead-end) -->
                  <CompatTooltip
                    v-if="rawBatchExcludedNoWarehouseCount > 0"
                    :content="t('production.process_data_table.batches_without_warehouse_0c5c169b3ffa', { count: rawBatchExcludedNoWarehouseCount })"
                    placement="top">
                    <span style="color:var(--cs-warning);margin-top:2px;cursor:pointer"><Warning /></span>
                  </CompatTooltip>
                </td>
                <td class="sp-td sp-td-num">
                  <CompatInputNumber
                    v-model="row.rawBatchQty"
                    :min="0" :precision="2"
                    controls-position="right"
                    style="width:110px" size="small" />
                </td>
                <!-- 「生产仓可用」占位: 同一张表里 legacyExplicitRawInput 行与自动投料行会混排,
                     表头那一列是表级 (workflowRawInputs.length) 出的, 这里不补就少一格 → 错位。
                     legacy 行按批次自选来源, 生产仓可用量对它没有意义, 所以留空而不是显示 0。 -->
                <td v-if="workflowRawInputs.length" class="sp-td"></td>
                </template>
              </template>

              <!-- ---- 单来源上游 dropdown — 含半成品库存(SFI)/成品库存(FG) ----
                   去舌苔原来是一模一样的第二份分支, 已合并 (差别只有带 v-if 的 isQidiao 投入量块)。 -->
              <template v-else-if="isSingleSource">
                <td class="sp-td">
                  <!-- 唯一候选批次直接显示, 不给下拉 (卡片模板有同一块, 改动需同步)。 -->
                  <span
                    v-if="soleSingleUpstreamCandidate()"
                    data-testid="upstream-batch-fixed"
                    class="sp-fixed-batch"
                    :title="soleSingleUpstreamCandidate()!.label"
                  >{{ soleSingleUpstreamCandidate()!.label }}</span>
                  <CompatSelect
                    v-else
                    :model-value="singleUpstreamSelectKey(row)"
                    @change="(v: string) => onSingleUpstreamSelect(row, v)"
                    :placeholder="sourcePickerPlaceholder"
                    filterable clearable
                    :filter-method="onBatchSelectFilter"
                    @visible-change="onBatchSelectVisibleChange"
                    :loading="sfiLoading"
                    :aria-label="sourceTitle"
                    style="width:200px" size="small">
                    <CompatOptionGroup v-if="wipOptionsDisplay.length" :label="t('production.process_data_table.label_e38e6c379a4d')">
                      <CompatOption
                        v-for="item in wipOptionsDisplay"
                        :key="item.batchNumber"
                        :label="wipLabel(item)"
                        :value="srcKey(SRC_WIP, item.batchNumber)"
                        :disabled="wipDisabled(item)" />
                    </CompatOptionGroup>
                    <CompatOptionGroup v-if="sfiOptionsDisplay.length" :label="sfiGroupLabel">
                      <CompatOption
                        v-for="s in sfiOptionsDisplay" :key="'sfi-' + s.intermediateBatchNo"
                        :label="sfiLabel(s)"
                        :value="srcKey(SRC_SFI, s.intermediateBatchNo)"
                        :disabled="sfiDisabled(s)" />
                    </CompatOptionGroup>
                    <CompatOptionGroup v-if="fgOptionsDisplay.length" :label="fgGroupLabel">
                      <CompatOption
                        v-for="f in fgOptionsDisplay" :key="'fg-' + f.batchNumber"
                        :label="fgLabel(f)"
                        :value="srcKey(SRC_FG, f.batchNumber)"
                        :disabled="fgAvailable(f) <= 0" />
                    </CompatOptionGroup>
                  </CompatSelect>
                  <!-- 成品工序: 实际投入量可手填, 与下拉同格避免新增列错位 (卡片模板有同一块, 改动需同步). -->
                  <div v-if="isQidiao" class="sp-inline-input-kg">
                    <span class="sp-inline-input-label">{{ t('production.process_data_table.text_21477bfd41fb') }}</span>
                    <CompatInputNumber
                      v-model="row.finishedInputKg"
                      :min="0" :precision="3" :controls="false"
                      :placeholder="String(resolvedFinishedInputKg(row) ?? '')"
                      data-testid="finished-input-kg"
                      :aria-label="t('production.process_data_table.aria_label_570fcc849fd4')"
                      style="width:96px" size="small" />
                    <span class="sp-inline-input-label">kg</span>
                  </div>
                  <div v-if="isQidiao && finishedInputOverAvailableHint(row)" class="sp-input-warn">
                    {{ finishedInputOverAvailableHint(row) }}
                  </div>
                  <div v-else-if="isQidiao && row.finishedInputKg == null" class="sp-input-hint">
                    {{ t('production.process_data_table.blank_uses_available_stock_dad0908daef2', { quantity: resolvedFinishedInputKg(row) ?? '—' }) }}
                  </div>
                </td>
              </template>

              <!-- ---- 多来源混批 expander cell ---- -->
              <template v-else-if="isMultiSource">
                <td class="sp-td">
                  <UButton color="neutral"
                    variant="link" size="sm"
                    @click="row.mixExpanded = !row.mixExpanded"
                    style="font-size:12px">
                    <span style="margin-right:3px"><component :is="row.mixExpanded ? ArrowDown : ArrowRight" /></span>
                    {{ formatSourceFeedSummary(row.upstreamSources.length, row.upstreamSources.reduce((s, x) => s + (x.feedQuantityKg || 0), 0), processUnits.inputUnit) }}
                  </UButton>
                </td>
              </template>

              <td v-if="needsPotCount" data-testid="seasoning-pot-count" class="sp-td sp-td-num">
                <CompatInputNumber
                  :model-value="row.potCount"
                  @update:model-value="(v: number) => onPotCountChange(row, v)"
                  :min="1"
                  :precision="0"
                  size="small"
                  style="width:80px"
                />
                <div style="margin-top:3px;font-size:11px;color:var(--cs-muted);white-space:nowrap">
                  {{ potSplitHint(row) }}
                </div>
              </td>

              <!-- ---- Generic columns from config ---- -->
              <template v-for="col in cols" :key="col.key">
                <td
                  v-if="!excludedColKeys.includes(col.key)"
                  class="sp-td"
                  :class="{
                    'sp-td-num': col.type === 'number' || col.type === 'auto',
                    'sp-td-date': col.type === 'date',
                    'sp-td-daterange': col.type === 'daterange',
                  }">

                  <!-- number input -->
                  <CompatInputNumber
                    v-if="col.type === 'number'"
                    :model-value="(row.fields[col.key] as number) ?? undefined"
                    @update:model-value="(v: number) => row.fields[col.key] = v"
                    :min="0" :precision="fieldPrecision(col.key)"
                    controls-position="right"
                    :data-testid="isCustomFieldCol(col.key) ? `custom-field-${col.key}` : isSingleSource && ['input', 'before'].includes(col.key) ? 'single-source-input-quantity' : undefined"
                    style="width:110px" size="small" />
                  <div
                    v-if="col.type === 'number' && isCustomFieldCol(col.key) && paramStandardText(col.key)"
                    class="sp-param-hint"
                    :class="{ 'sp-param-hint-bad': paramOutOfRange(row, col.key) }"
                    :data-testid="`custom-field-standard-${col.key}`">
                    <template v-if="paramOutOfRange(row, col.key)">
                      {{ paramOutOfRange(row, col.key) === 'HIGH' ? t('production.process_data_table.text_cde6311d914f') : t('production.process_data_table.text_fd9b72d8dec6') }} ·
                    </template>
                    {{ paramStandardText(col.key) }}
                  </div>

                  <!-- date picker (single) -->
                  <CompatDatePicker
                    v-else-if="col.type === 'date'"
                    :model-value="(row.fields[col.key] as string) || undefined"
                    @update:model-value="(v: string) => row.fields[col.key] = v"
                    type="date" value-format="YYYY-MM-DD"
                    style="width:130px" size="small" />

                  <!-- daterange picker: 开始日期 ~ 结束日期 -->
                  <CompatDatePicker
                    v-else-if="col.type === 'daterange'"
                    :model-value="(row.fields[col.key] as [string,string]) || null"
                    @update:model-value="(v: [string,string] | null) => row.fields[col.key] = v ?? null"
                    type="daterange"
                    range-separator="~"
                    :start-placeholder="t('production.process_data_table.start_placeholder_d2bb025a2e51')"
                    :end-placeholder="t('production.process_data_table.end_placeholder_c7b24e7997e9')"
                    value-format="YYYY-MM-DD"
                    style="width:230px" size="small" />

                  <CompatInput
                    v-else-if="col.type === 'text'"
                    :model-value="(row.fields[col.key] as string) ?? ''"
                    @update:model-value="(v: string) => row.fields[col.key] = v"
                    :disabled="row.submissionStatus === 'SUBMITTED' || isReadOnlyRow(row)"
                    :data-testid="`custom-field-${col.key}`"
                    style="width:160px" size="small" />

                  <!-- auto: reverseInput (去舌苔: input = scrap + output) -->
                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'reverseInput'" class="sp-readonly">
                    {{ calcReverseInput(row) != null ? `${calcReverseInput(row)!.toFixed(2)}${processUnits.inputUnit}` : '—' }}
                  </span>

                  <!-- auto: yield -->
                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'yield'" class="sp-readonly">
                    {{ calcYield(row) != null ? calcYield(row)!.toFixed(2) + '%' : '—' }}
                  </span>

                  <!-- auto: remaining -->
                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'remaining'" class="sp-readonly"
                    :style="{ color: calcRemaining(row) != null && calcRemaining(row)! <= 0 ? 'var(--cs-danger)' : undefined }">
                    {{ calcRemaining(row) != null ? calcRemaining(row)!.toFixed(2) : '—' }}
                  </span>

                  <!-- auto: totalHours — shown in dedicated labor column instead -->
                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'totalHours'" />

                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedInbound'" class="sp-readonly">
                    {{ finishedInboundQuantity(row) ?? '—' }} {{ displayProcessUnit(processUnits.outputUnit) }}
                  </span>

                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedRemaining'" class="sp-readonly">
                    {{ finishedInboundQuantity(row) ?? '—' }} {{ displayProcessUnit(processUnits.outputUnit) }}
                  </span>

                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedWeight'" class="sp-readonly">
                    {{ formattedWeight(finishedWeightKg(row)) }}
                    <small style="display:block;color:var(--cs-muted)">{{ unitNetWeightText() }}</small>
                  </span>

                  <span v-else-if="col.type === 'auto' && col.autoCalc === 'finishedInboundWeight'" class="sp-readonly">
                    {{ formattedWeight(finishedWeightKg(row, true)) }}
                  </span>

                  <!-- readonly / text -->
                  <span v-else-if="col.type === 'readonly'" class="sp-readonly">
                    {{ row.fields[col.key] ?? '—' }}
                  </span>
                </td>
              </template>

              <!-- Batch number (readonly) -->
              <td class="sp-td sp-td-batch">
                <span class="sp-readonly sp-batch-num">{{ row.batchNumber || t('production.process_data_table.text_96ce5e7b4835') }}</span>
              </td>

              <!-- Labor expander trigger -->
              <td v-if="!isPortOutputMode" class="sp-td sp-td-labor">
                <UButton color="neutral" variant="link" size="sm" @click="row.laborExpanded = !row.laborExpanded" style="font-size:12px">
                  <span style="margin-right:3px"><component :is="row.laborExpanded ? ArrowDown : ArrowRight" /></span>
                  {{ t('production.process_data_table.labor_hours_compact_34c3e5921bf2', { hours: calcTotalHours(row).toFixed(1), count: row.laborSegments.length }) }}
                </UButton>
              </td>

              <!-- Row actions -->
              <td class="sp-td sp-td-actions">
                <UButton color="neutral" variant="outline"
                  v-if="!isPortOutputMode"
                  size="sm"
                  :loading="row.saving"
                          :disabled="!!draftSaveDisabledReason(row) || row.saving"
                          :title="draftSaveDisabledReason(row) || t('production.process_data_table.text_d3aab059c70d')"
                  @click="handleSave(row, 'draft')"
                  style="padding:3px 6px">{{ t('production.process_data_table.text_5329e3f0ee46') }}</UButton>
                <!--
                  disabled 元素不触发鼠标事件, 原生 title 弹不出来(卡片模板同款注释, 见 3822 行)。
                  用 el-tooltip 包一层 span 才能在按钮点不亮时也说清楚原因(缺陷 32)。
                -->
                <el-tooltip
                  v-if="!isPortOutputMode"
                  :content="submitDisabledReason(row) || t('production.process_data_table.text_2ee2442575fe')"
                  placement="top"
                  :show-after="0"
                  :hide-after="0"
                >
                  <span class="sp-submit-wrap">
                    <CompatButton
                      type="primary" size="small" :icon="Check"
                      :loading="row.saving"
                      :disabled="!!submitDisabledReason(row) || row.saving"
                      data-testid="process-report-submit" @click="handleSave(row, 'submit')"
                      style="padding:3px 6px;margin-left:4px">{{ t('production.process_data_table.text_d54c7cc9a5af') }}</CompatButton>
                  </span>
                </el-tooltip>
                <CompatButton
                  v-if="hasHistory(row)"
                  link size="small" :icon="Clock"
                  :title="t('production.process_data_table.title_cc7376fd5b69')"
                  :aria-label="t('production.process_data_table.aria_label_cc7376fd5b69')"
                  @click="openHistory(row)"
                  style="margin-left:4px" />
                <CompatButton
                  v-if="row.submissionStatus !== 'SUBMITTED'"
                  type="danger" link size="small" :icon="Delete"
                  :loading="row.deleting"
                  :title="t('production.process_data_table.title_7b5509fba8d3')"
                  :aria-label="t('production.process_data_table.aria_label_7b5509fba8d3')"
                  @click="handleDelete(row)"
                  style="margin-left:4px" />
              </td>
            </tr>

            <!-- ============================================================
                 混锅来源 expander row (熟制 / 气调 SP-G G3b)

                 原来熟制与气调各写了一份**一模一样**的实现, 只有 v-if 上的 isQidiao 不同 ——
                 加上卡片模式那份, 同一块 UI 在这个文件里有三份。现在三份都走
                 ProcessInputSourceTable 子组件, 只剩一份实现。

                 🔴 2026-09-02 缺陷 32: 这个 <tr> 原来排在 v-for 的最末尾(labor 展开行之后),
                 而 multiout 行(③产出明细+④确认提交)排在它前面 —— 视觉顺序变成
                 ①(触发按钮) → ③ → ④ → ①(展开内容), 混批分摊面板被挤到页面最下面,
                 操作员填完产出却找不到「破碎来源」的分摊入口。挪到主行紧后面,
                 让展开内容始终紧跟它自己的触发行(①), 不再被③④插队。
                 ============================================================ -->
            <tr v-if="isMultiSource && row.mixExpanded" :key="row.clientRowId + '-mix'"
                :class="['sp-tr-expand', ri % 2 === 0 ? 'sp-tr-even' : 'sp-tr-odd']">
              <td :colspan="999" class="sp-td-expand">
                <div class="sp-expand-section">
                  <div class="sp-expand-title">{{ sourceTitle }} — {{ row.batchNumber || t('production.process_data_table.text_d611b860c179') }}</div>
                  <ProcessInputSourceTable
                    :views="inputSourceViews(row)"
                    :hint="t('production.process_data_table.workflow_batch_quantity_hint_ecb00837dbee')"
                    :loading="sfiLoading"
                    :show-add-source="workflowUpstreamInputs.length === 0"
                    :add-source-label="t('production.process_data_table.add_source_label_cceff01ef38c')"
                    :batch-placeholder="sourcePickerPlaceholder"
                    @toggle-select="(index: number, selected: boolean) => onInputSourceToggle(row, index, selected)"
                    @select-batch="(index: number, key: string) => onInputSourceBatchSelect(row, index, key)"
                    @remove="(index: number) => onInputSourceRemove(row, index)"
                    @add-same-material="(index: number) => onInputSourceAdd(row, row.upstreamSources[index])"
                    @add-source="() => onInputSourceAdd(row)"
                    @filter-batches="onBatchSelectFilter"
                    @batch-picker-visible="onBatchSelectVisibleChange"
                  />
                </div>
              </td>
            </tr>

            <!-- 缺口 06 配比核对 (卡片模板有同一块, 改动需同步) -->
            <tr
              v-if="blendEvaluation(row).status !== 'NOT_APPLICABLE'"
              :key="row.clientRowId + '-blend'"
              class="sp-tr-expand"
            >
              <td :colspan="999" class="sp-td-expand">
                <BlendRatioPanel
                  :evaluation="blendEvaluation(row)"
                  v-model:reason="row.blendReason"
                  v-model:note="row.blendNote"
                  :disabled="row.submissionStatus === 'SUBMITTED'"
                />
              </td>
            </tr>

            <tr
              v-if="row.stockShortage || row.blockingMessage"
              :key="row.clientRowId + '-blocking'"
              class="sp-tr-expand"
            >
              <td :colspan="999" class="sp-td-expand">
                <ProcessStockShortageAlert
                  v-if="row.stockShortage"
                  data-testid="stock-shortage-alert"
                  :presentation="row.stockShortage"
                />
                <CompatAlert
                  v-if="row.blockingMessage"
                  :title="row.blockingMessage"
                  type="error"
                  :closable="false"
                  show-icon
                />
              </td>
            </tr>

            <tr v-if="row.inputAllocations.length" :key="row.clientRowId + '-allocations'" class="sp-tr-expand">
              <td :colspan="999" class="sp-td-expand">
                <section class="sp-allocation-result" data-testid="automatic-input-allocations" :aria-label="t('production.process_data_table.aria_label_819ecb2ee56f')">
                  <div class="sp-allocation-result-title">
                    <strong><span><Check /></span> {{ t('production.process_data_table.text_819ecb2ee56f') }}</strong>
                    <span>{{ t('production.process_data_table.text_567a4dd640c0') }}</span>
                  </div>
                  <div class="sp-allocation-result-list">
                    <div
                      v-for="allocation in row.inputAllocations"
                      :key="`${allocation.materialBatchId}-${allocation.allocationOrder}`"
                      class="sp-allocation-result-item"
                      data-testid="automatic-input-allocation"
                    >
                      <CompatTag size="small" :type="allocationSourceTagType(allocation.sourceType)">
                        {{ allocationSourceLabel(allocation.sourceType) }}
                      </CompatTag>
                      <strong>{{ allocation.materialName || allocation.materialTypeId }}</strong>
                      <span>{{ t('production.process_output_table.copy_3a241f8adb1b', { batch: allocation.batchNumber || allocation.materialBatchId }) }}</span>
                      <span>{{ allocation.quantity }} {{ displayProcessUnit(allocation.unit) }}</span>
                      <span v-if="allocation.unitPrice != null">{{ t('production.process_data_table.batch_moving_average_cost_8f6026fffb74', { price: Number(allocation.unitPrice).toFixed(4), unit: displayProcessUnit(allocation.unit) }) }}</span>
                      <strong v-if="allocation.totalCost != null" class="sp-allocation-cost">{{ t('production.process_data_table.allocation_cost_580d9e1d98ea', { cost: Number(allocation.totalCost).toFixed(2) }) }}</strong>
                      <span v-else class="sp-allocation-cost-missing">{{ t('production.process_data_table.text_806358849e47') }}</span>
                    </div>
                  </div>
                </section>
              </td>
            </tr>

            <!-- ============================================================
                 2B.2 多产出 (fan-out) row — 始终展开 (核心必填录入, 不折叠隐藏, 与 labor/mix
                 expander 的"点击展开"不同: 多产出没有默认值, 操作员必须逐项看到才能填数量)。
                 产品/端口由 workflow 图固定, 只读; 只填数量。
                 ============================================================ -->
            <tr v-if="isPortOutputMode" :key="row.clientRowId + '-multiout'"
                :class="['sp-tr-expand', ri % 2 === 0 ? 'sp-tr-even' : 'sp-tr-odd']">
              <td :colspan="999" class="sp-td-expand">
                <div class="sp-expand-section">
                  <ProcessOutputTable
                    data-testid="process-output-table"
                    :views="outputViews(row)"
                    :show-cost-allocation="requiresManualCostAllocation(row)"
                    :hint="t('production.process_data_table.workflow_fixed_sku_deduct_once_c6b5fc5e0227')"
                    :orphan-byproduct-notice="outputPartition.orphanNotice"
                    @toggle-select="(portId: string, selected: boolean) => onOutputPortToggle(row, portId, selected)"
                    @output-quantity-change="(portId: string, quantity: number | null) => onOutputQuantityChange(row, portId, quantity)"
                    @open-spec="openSpecDialog"
                  />
                  <div class="sp-card-submit sp-grid-submit">
                    <div class="sp-card-submit-copy">
                      <strong><b>④</b> {{ t('production.process_data_table.text_9ebe36f8cf23') }}</strong>
                      <span>{{ t('production.process_data_table.submit_allocates_and_records_e1407354aa37') }}</span>
                    </div>
                    <UButton color="neutral"
                      size="sm"
                      variant="outline"
                      class="sp-draft-action"
                      :loading="row.saving"
                      :disabled="!!draftSaveDisabledReason(row) || row.saving"
                      :title="draftSaveDisabledReason(row) || t('production.process_data_table.text_d3aab059c70d')"
                      @click="handleSave(row, 'draft')"
                    >{{ t('production.process_data_table.text_5329e3f0ee46') }}</UButton>
                    <!--
                      disabled 元素不触发鼠标事件, 原生 title 弹不出来也没法调速度。
                      用 el-tooltip 包一层 span 才能既显示原因又立刻弹出(show-after=0);
                      卡片模板同款(见 3826 行) —— 缺陷 32: 表格模式此前没有这层, 混批分摊没填完时
                      按钮只是灰着, 悬停/点击都问不出原因。
                    -->
                    <el-tooltip
                      :content="submitDisabledReason(row) || t('production.process_data_table.text_e7897859664f')"
                      placement="top"
                      :show-after="0"
                      :hide-after="0"
                    >
                      <span class="sp-submit-wrap">
                        <CompatButton
                          type="primary" size="large" :icon="Check"
                          class="sp-submit-primary" data-testid="process-report-submit"
                          :loading="row.saving"
                          :disabled="!!submitDisabledReason(row) || row.saving"
                          @click="handleSave(row, 'submit')"
                        >{{ t('production.process_data_table.text_d54c7cc9a5af') }}</CompatButton>
                      </span>
                    </el-tooltip>
                  </div>
                  <!-- 防呆 Rule 1「预先显示边界」: 提交按钮 disabled 时, 原因必须直接印在按钮旁边
                       (卡片模板同款, 见 3849 行) —— 不能只靠 hover 才看得到。 -->
                  <div v-if="submitDisabledReason(row)" class="sp-blocked-hint" role="status">
                    <span><Warning /></span>
                    <span>{{ t('production.process_data_table.submission_blocked_578aaeb67499', { reason: submitDisabledReason(row) }) }}</span>
                  </div>
                </div>
              </td>
            </tr>

            <!-- ============================================================
                 Labor expander row
                 ============================================================ -->
            <tr v-if="!isPortOutputMode && row.laborExpanded" :key="row.clientRowId + '-labor'"
                :class="['sp-tr-expand', ri % 2 === 0 ? 'sp-tr-even' : 'sp-tr-odd']">
              <td :colspan="999" class="sp-td-expand">
                <div class="sp-expand-section">
                  <div class="sp-expand-title">{{ t('production.process_data_table.labor_entry_batch_46b05552aee7', { batch: row.batchNumber || t('production.process_data_table.text_d611b860c179') }) }}</div>
                  <WorkHoursTable v-model="row.laborSegments" />
                </div>
              </td>
            </tr>
            <!-- 混锅来源(混批) expander row 已挪到本行 v-for 块最前面(紧跟主行), 见「缺陷 32」注释 —— 不在这里 -->

          </template><!-- end v-for rows -->
        </tbody>
      </table>
    </div><!-- /.sp-table-scroll -->

    <!-- Add row button (grid mode) -->
    <div style="margin-top:8px">
      <CompatAlert
        v-if="addRowBlockedReason && !sfiLoading && !fgLoading"
        :title="addRowBlockedReason"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom:8px"
      />
      <CompatButton
        data-testid="add-process-row"
        :icon="Plus"
        :disabled="!!addRowBlockedReason"
        :title="addRowBlockedReason || t('production.process_data_table.text_1a3f4d6fb64e')"
        @click="addRow"
        style="width:100%"
        plain>
        {{ t('production.process_data_table.text_d6f516ba2ad3') }}
      </CompatButton>
    </div>
    </template><!-- /grid layout -->

    <!-- ====================================================================
         SP-G P3: 操作记录 (行级 diff 时间线)
         ==================================================================== -->
    <CompatDialog
      v-model="historyVisible"
      :title="t('production.process_data_table.title_b2db0d03bb7d')"
      width="560px"
      append-to-body>
      <div style="margin-bottom:8px;font-size:12px;color:var(--cs-muted)">
        {{ t('production.process_data_table.history_batch_efa545ae17e8') }} <span style="color:var(--cs-primary);font-weight:600">{{ historyBatchLabel }}</span>
      </div>
      <div v-loading="historyLoading">
        <CompatEmpty
          v-if="!historyLoading && historyRows.length === 0"
          :description="t('production.process_data_table.description_68c16d82a9bf')" :image-size="60" />
        <el-timeline v-else>
          <el-timeline-item
            v-for="h in historyRows" :key="h.id"
            :type="OP_TYPE[h.operation] || 'primary'"
            :timestamp="formatHistoryTime(h.createdAt)"
            placement="top">
            <div style="display:flex;align-items:center;gap:8px;margin-bottom:4px">
              <CompatTag :type="OP_TYPE[h.operation] || 'info'" size="small">
                {{ OP_LABEL[h.operation] || h.operation }}
              </CompatTag>
              <span v-if="h.operatorId != null" style="font-size:11px;color:var(--cs-muted)">
                {{ t('production.process_data_table.history_operator_0731c74ba088', { operator: h.operatorId }) }}
              </span>
            </div>
            <div style="font-size:12px;color:var(--cs-muted);white-space:pre-wrap;word-break:break-all">
              {{ h.diffSummary || t('production.process_data_table.text_623b7ce1f52b') }}
            </div>
          </el-timeline-item>
        </el-timeline>
      </div>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="historyVisible = false">{{ t('production.process_data_table.text_3fd47edce45b') }}</UButton>
      </template>
    </CompatDialog>

  </div>

    <!-- 就地补「每单位重量」: 报工时只缺这一个字段, 不必打开完整产品表单 -->
    <CompatDialog
      v-model="specDialog.visible"
      :title="t('production.process_data_table.text_e6b36f8bd190', { value1: String(specDialog.materialName), value2: String(specDialog.unit) })"
      width="420px"
      append-to-body
    >
      <div class="sp-spec-dialog">
        <p class="sp-spec-hint">
          {{ t('production.process_data_table.yield_conversion_help_a17fd8e598bb') }}
          {{ t('production.process_data_table.net_weight_help_prefix_e7df51b687bb') }}<strong>{{ t('production.process_data_table.net_weight_per_unit_3e5549ae3719', { unit: specDialog.unit }) }}</strong>
        </p>
        <CompatInputNumber
          v-model="specDialog.gramsPerUnit"
          :min="0"
          :precision="3"
          controls-position="right"
          style="width: 100%"
        />
        <span class="sp-spec-suffix">{{ t('production.process_data_table.grams_per_unit_5d565e9cdda0', { unit: specDialog.unit }) }}</span>
      </div>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="specDialog.visible = false">{{ t('production.process_data_table.text_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="specDialog.saving" @click="saveSpec">{{ t('production.process_data_table.text_7a4f781445e2') }}</UButton>
      </template>
    </CompatDialog>
</template>

<style scoped>
/* -------------------------------------------------------------------------
   Spreadsheet grid
   ------------------------------------------------------------------------- */
.sp-grid-wrap {
  display: flex;
  flex-direction: column;
}

/* 2B Task F2: workflow 计划产出/所需原料只读展示条 */
.sp-workflow-banner {
  margin-bottom: 8px;
}
.sp-workflow-banner-warning {
  margin-top: -4px;
}

.sp-table-scroll {
  overflow-x: auto;
  border: 1px solid var(--cs-border);
  border-radius: 4px;
}

.sp-grid {
  border-collapse: collapse;
  width: 100%;
  font-size: 12px;
  min-width: 700px;
}

/* Header */
.sp-th {
  position: sticky;
  top: 0;
  z-index: 2;
  background: var(--cs-surface-subtle);
  color: var(--cs-muted);
  font-weight: 600;
  border: 1px solid var(--cs-border);
  padding: 6px 8px;
  white-space: nowrap;
  text-align: left;
}
.sp-th-status    { width: 72px; }
.sp-th-num       { text-align: right; width: 120px; }
.sp-th-date      { width: 140px; }
.sp-th-daterange { width: 240px; }
.sp-th-batch     { width: 160px; min-width: 130px; }
.sp-th-labor     { width: 100px; }
/* 🔴 防呆 Rule 1: 操作/保存列必须始终可见, 不能被横向滚动藏起来 —
   低文化素质操作员发现不了藏在滚动区外的保存按钮, 数据可能"静默不保存"。
   position:sticky + right:0 把该列钉在可视区右缘, 无论横向滚多远都够得着。 */
.sp-th-actions   {
  width: 120px;
  text-align: center;
  position: sticky;
  right: 0;
  z-index: 4; /* 高于 .sp-th 的 z-index:2 — 表头此列同时 sticky top + right (左上/右上双固定角) */
  box-shadow: -2px 0 4px rgba(0, 0, 0, 0.08);
}

/* Body cells */
.sp-td {
  border: 1px solid var(--cs-border);
  padding: 5px 6px;
  vertical-align: middle;
}
.sp-td-status    { width: 72px; text-align: center; }
.sp-td-num       { text-align: right; }
.sp-td-date      {}
.sp-td-daterange {}
.sp-td-batch     { color: var(--cs-primary); font-weight: 600; font-size: 11px; }
.sp-td-labor   { text-align: center; }
/* 🔴 防呆 Rule 1 (同上): 每行的保存/操作列同样钉在右缘, 与表头 sticky 呼应,
   保证滚到再远也能一眼看到、点到"保存"按钮。 */
.sp-td-actions {
  text-align: center;
  white-space: nowrap;
  position: sticky;
  right: 0;
  z-index: 1;
  box-shadow: -2px 0 4px rgba(0, 0, 0, 0.06);
  /* 显式背景色 (与下方 .sp-tr-even/odd 一致) — sticky 定位后仍需不透明背景,
     否则横向滚动时后面的单元格内容会从缝隙透出来。 */
  background: #ffffff;
}

/* Row alternating background */
.sp-tr-even { background: #ffffff; }
.sp-tr-odd  { background: var(--cs-surface-subtle); }
.sp-tr-even .sp-td-actions { background: #ffffff; }
.sp-tr-odd  .sp-td-actions { background: var(--cs-surface-subtle); }
.sp-tr-saved .sp-td-status { background: var(--cs-success-soft); }
.sp-tr-draft .sp-td-status { background: var(--cs-warning-soft); }

/* Expand rows */
.sp-tr-expand td {
  border: none;
  border-bottom: 1px solid var(--cs-border);
}
.sp-td-expand {
  padding: 0 12px 8px;
}
.sp-expand-section {
  background: #f8f9fa;
  border: 1px solid #e8eaed;
  border-radius: 4px;
  padding: 10px 12px;
  margin: 4px 0;
}
.sp-expand-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--cs-text);
  margin-bottom: 8px;
}

/* Readonly display */
.sp-readonly {
  color: var(--cs-muted);
  font-size: 12px;
  display: inline-block;
}
.sp-batch-num {
  color: var(--cs-primary);
  font-size: 11px;
  word-break: break-all;
}

/* -------------------------------------------------------------------------
   已小结区块
   ------------------------------------------------------------------------- */

/* Grid: 已小结 banner row */
.sp-settled-banner td {
  background: #f0f4ff;
  border: 1px solid var(--cs-border);
  border-left: 3px solid var(--cs-muted);
  padding: 5px 10px;
  font-size: 12px;
  color: var(--cs-muted);
}

/* Grid: 已小结 compact rows */
.sp-tr-settled td {
  background: #fafbfd;
  color: var(--cs-muted);
  font-style: italic;
}
.sp-tr-settled .sp-td-batch {
  color: #a0a8b8;
}

/* Card: 已小结 collapsible section */
.sp-settled-section {
  margin-bottom: 10px;
  border: 1px solid var(--cs-border);
  border-left: 3px solid var(--cs-muted);
  border-radius: 4px;
  overflow: hidden;
}
.sp-settled-header {
  display: flex;
  align-items: center;
  padding: 8px 12px;
  background: #f0f4ff;
  font-size: 12px;
  color: var(--cs-muted);
  cursor: pointer;
  user-select: none;
}
.sp-settled-header:hover {
  background: #e8edf8;
}
.sp-card-settled {
  border-color: #c0c4cc;
  background: #fafbfd;
}
.sp-card-settled .sp-card-header {
  background: #f5f5f7;
}
.sp-settled-summary {
  font-size: 12px;
  color: var(--cs-muted);
  margin-left: 8px;
}
.sp-settled-ts {
  font-size: 11px;
  color: #c0c4cc;
  margin-left: 8px;
}

/* -------------------------------------------------------------------------
   Card layout
   ------------------------------------------------------------------------- */
.sp-card {
  border: 1px solid var(--cs-border);
  border-radius: 6px;
  margin-bottom: 10px;
  overflow: hidden;
  background: #fff;
}
.sp-card-saved {
  border-color: #b3e19d;
}
.sp-card-draft {
  border-color: #f5dab1;
}

.sp-card-header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  background: var(--cs-surface-subtle);
  border-bottom: 1px solid var(--cs-border);
  flex-wrap: wrap;
}
.sp-card-idx {
  font-size: 12px;
  color: var(--cs-muted);
  min-width: 22px;
}
.sp-card-batchnum {
  font-size: 11px;
  color: var(--cs-primary);
  font-weight: 600;
  word-break: break-all;
}
.sp-card-batchnum-pending {
  color: #c0c4cc;
  font-weight: 400;
}

.sp-card-body {
  padding: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: 12px 16px;
}

.sp-card-submit {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding: 14px 16px;
  border-top: 1px solid #dce4ef;
  background: #f7faff;
}

.sp-card-submit-copy {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  color: var(--cs-text);
  font-size: 12px;
}

.sp-card-submit-copy span {
  color: #697586;
  font-size: 11px;
}

.sp-draft-action {
  color: #5f6b7a;
}

.sp-submit-primary {
  min-width: 132px;
  font-weight: 650;
  box-shadow: 0 4px 10px rgb(22 119 255 / 18%);
}

.sp-allocation-result {
  padding: 12px 16px;
  border-top: 1px solid #cce8d4;
  background: #f3fbf5;
}

.sp-allocation-result-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
  color: #23633a;
  font-size: 12px;
}

.sp-allocation-result-title strong {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.sp-allocation-result-title span {
  color: #6f7f74;
  font-size: 11px;
}

.sp-allocation-result-list {
  display: grid;
  gap: 6px;
}

.sp-allocation-result-item {
  display: grid;
  grid-template-columns: auto minmax(150px, 1.4fr) minmax(150px, 1fr) auto auto auto;
  align-items: center;
  gap: 8px 12px;
  padding: 7px 9px;
  border: 1px solid #d7ebdc;
  border-radius: 4px;
  background: #fff;
  color: #4f5e53;
  font-size: 12px;
}

.sp-allocation-cost {
  color: #23633a;
  text-align: right;
}

.sp-allocation-cost-missing {
  color: #b88230;
}

.sp-grid-submit {
  margin-top: 14px;
  padding-right: 0;
  padding-bottom: 0;
  padding-left: 0;
  background: transparent;
}

.sp-card-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 160px;
}
/* Full-width fields (upstream source expander / labor / mix) */
.sp-card-field-full {
  flex: 1 1 100%;
  min-width: 100%;
}
/* Auto/readonly fields can be narrower */
.sp-card-field-auto {
  min-width: 110px;
}

.sp-card-label {
  font-size: 11px;
  color: var(--cs-muted);
  font-weight: 600;
  white-space: nowrap;
}

/* A: 自定义字段列头 `?` info 图标 (轻提示, 不抢占空间) */
.sp-param-hint {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.3;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}
.sp-param-hint-bad {
  color: var(--el-color-danger);
  font-weight: 600;
}
.sp-th-custom-hint {
  font-size: 12px;
  color: #c0c4cc;
  cursor: help;
  vertical-align: -1px;
  margin-left: 2px;
}

/* Inline expand sections within card (labor / mix) */
.sp-card-expand-section {
  background: #f8f9fa;
  border: 1px solid #e8eaed;
  border-radius: 4px;
  padding: 10px 12px;
}

.sp-reporting-date {
  padding-bottom: 8px;
  border-bottom: 1px solid var(--cs-border);
}
.sp-port-section-note {
  flex-direction: row;
  align-items: center;
  gap: 8px;
  color: var(--cs-muted);
  font-size: 12px;
}
.sp-port-section-note strong {
  color: var(--cs-text);
}
.sp-fixed-unit {
  display: inline-flex;
  align-items: center;
  min-height: 24px;
  padding: 0 8px;
  border-radius: 4px;
  background: var(--cs-surface-subtle);
  color: var(--cs-muted);
  font-size: 12px;
  white-space: nowrap;
}
.sp-stage-heading {
  flex-direction: row;
  align-items: baseline;
  gap: 8px;
  padding-top: 4px;
  border-top: 1px solid var(--cs-border);
  color: var(--cs-text);
  font-size: 12px;
  font-weight: 600;
}
.sp-stage-heading-primary {
  margin-top: 2px;
  padding-top: 0;
  border-top: 0;
}
.sp-stage-heading b,
.sp-card-submit-copy b {
  color: #1677ff;
}
.sp-stage-heading small {
  color: var(--cs-muted);
  font-size: 11px;
  font-weight: 400;
}
/* 产出块(含作业时间与副产)的样式已随 ProcessOutputTable 子组件迁走 */
.sp-port-unselected { opacity: 0.58; }
.sp-port-selection-hint { color: var(--cs-muted); font-size: 11px; white-space: nowrap; }

/*
  投入紧凑表 (卡片模式)。表格模式的投入本来就在真表格的 td 里, 不需要这一套。
  列宽与观感对齐 ProcessOutputTable, 免得同一张卡上下两半长得不像一家。
*/
.sp-in-table {
  border: 1px solid var(--cs-border);
  border-radius: 6px;
  overflow-x: auto;
  background: #fff;
}
/* 列数必须与 sp-in-head / sp-in-row 的 sp-in-cell 个数逐一对齐:
   本次投入原料 / 投料总量 / 生产仓可用 / 来源批次 = 4 列。少一列 grid 会开隐式行,
   把最后一格甩到下一行 —— 表头和数据看着就对不上了 (2026-07-31 加「生产仓可用」时漏改过一次)。 */
.sp-in-head,
.sp-in-row {
  display: grid;
  grid-template-columns: minmax(180px, 1.6fr) 200px minmax(140px, 0.9fr) minmax(200px, 1.2fr);
  align-items: center;
  gap: 0 10px;
  min-width: 760px;
}
/* 有可选端口时才多出「选用」列 —— 没得选就不占位, 与 showPortSelector 同一条判据 */
.sp-in-table--sel .sp-in-head,
.sp-in-table--sel .sp-in-row {
  grid-template-columns: 56px minmax(180px, 1.6fr) 200px minmax(140px, 0.9fr) minmax(200px, 1.2fr);
}
.sp-in-head {
  padding: 7px 10px;
  border-bottom: 1px solid var(--cs-border);
  background: var(--cs-surface-subtle);
  color: var(--cs-muted);
  font-size: 11px;
  font-weight: 600;
}
.sp-in-row {
  padding: 7px 10px;
  border-top: 1px solid var(--cs-surface-subtle);
}
.sp-in-row:first-of-type { border-top: 0; }
.sp-in-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 12px;
  color: var(--cs-text);
}
.sp-in-cell :deep(.el-select) { min-width: 0; }
.sp-in-note { color: var(--cs-muted); font-size: 11px; }
/* 投入行的可用量提示 (防呆 Rule 1, 2026-07-30) */
.sp-in-stock { color: var(--el-text-color-secondary); font-size: 11px; white-space: nowrap; }
.sp-in-stock-zero { color: var(--el-color-danger); font-weight: 600; }
/* 「主仓另有 200只, 待调拨入生产仓」—— 把「真没货」和「有货但没调过来」分开 (2026-07-31) */
.sp-in-elsewhere { display: block; margin-top: 2px; font-size: 11px; color: var(--el-color-warning); line-height: 1.4; }

.sp-in-expired {
  color: var(--el-color-danger);
  font-weight: 600;
}
.sp-required { margin-right: 2px; color: var(--el-color-danger); font-style: normal; font-weight: 700; }
.sp-inline-input {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  white-space: nowrap;
}
.sp-inline-input :deep(.el-input-number) {
  flex: 1;
  min-width: 0;
}
@media (max-width: 720px) {
  .sp-card-header,
  .sp-card-submit,
  .sp-port-section-note,
  .sp-stage-heading {
    align-items: flex-start;
    flex-direction: column;
  }
  .sp-card-submit {
    align-items: stretch;
  }
  .sp-card-field,
  .sp-card-field-auto {
    flex: 1 1 100%;
    min-width: 100%;
  }
  .sp-card-submit :deep(.el-button) {
    width: 100%;
    min-height: 40px;
    margin-left: 0;
  }
}

/* 提交被挡时的原因条 —— 防呆 Rule 1: 边界预先显示, 不靠 tooltip 或点击后报错 */
.sp-blocked-hint {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 4px;
  border-left: 3px solid var(--el-color-warning);
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  font-size: 13px;
  line-height: 1.5;
}

.sp-blocked-hint .el-icon {
  margin-top: 2px;
  flex: none;
}

/* 必填标识 —— 之前整张表单没有任何"哪些非填不可"的提示 */
.sp-required {
  margin-right: 2px;
  color: var(--el-color-danger);
  font-weight: 700;
}

/* tooltip 需要一个非 disabled 的宿主才能接到鼠标事件 */
.sp-submit-wrap { display: inline-flex; }

/* 出成率算不出时的说明条 —— 只显示「—」会让人以为系统坏了 */
.sp-yield-blocked {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-basis: 100%;
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-color-warning-dark-2);
}

.sp-yield-blocked .el-icon { flex: none; }

.sp-spec-dialog { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.sp-spec-hint {
  flex-basis: 100%;
  margin: 0 0 10px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-regular);
}
.sp-spec-suffix { font-size: 13px; color: var(--el-text-color-secondary); }
/* 无替代料时物料名以文本呈现, 视觉重量对齐同列的 el-select (2026-07-30) */
.sp-fixed-material { display: inline-block; padding: 1px 0; font-weight: 600; line-height: 1.5; }
/* 唯一候选批次: 显示批次文案代替下拉 (卡片/表格两套模板共用同一个类) */
.sp-fixed-batch {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  padding: 1px 0;
  font-weight: 600;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}
/* 成品工序手填投入量 (2026-07-30) */
.sp-inline-input-kg { display: flex; align-items: center; gap: 4px; margin-top: 4px; }
.sp-inline-input-label { font-size: 12px; color: var(--el-text-color-secondary); white-space: nowrap; }
.sp-input-hint { font-size: 12px; color: var(--el-text-color-secondary); margin-top: 2px; line-height: 1.4; }
.sp-input-warn { font-size: 12px; color: var(--el-color-warning); margin-top: 2px; line-height: 1.4; }
</style>
