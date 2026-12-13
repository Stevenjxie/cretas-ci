const { t } = useT();
import type { Component } from 'vue';
import dayjs from 'dayjs';
import { Box, Goods, Operation, QuestionFilled, Van } from '@element-plus/icons-vue';
import { isRawWorkflowOwnerAnchorName } from '@/constants/rawWorkflowOwnerAnchor';
import { useT } from '@/i18n-pilot/useT';

/**
 * 溯源页与个体抽屉共用的**显示**映射 —— 文案与 el-tag 色型的唯一出处。
 *
 * 语义对齐手机端 `screens/traceability/components/dnaStatus.tsx` 与
 * `TraceabilityDetailScreen.tsx` 里的 QUALITY_STATUS_LABEL / qualityStatusTone。
 *
 * ⚠️ 未知状态码**原样显示那个码**、用中性色，⛔ 不翻译成「未知」之类看起来正常的值 ——
 * 把不认识的输入翻译成一个合法值，正是本仓踩过多次的那个坑。
 */

export type TagType = 'primary' | 'success' | 'warning' | 'danger' | 'info';

// ── DNA ────────────────────────────────────────────────────────────────────

export const DNA_STATUS_LABEL: Record<string, string> = {
  get UNSAMPLED() { return t('traceability.traceability_tracedisplay.text_db9b80727b06'); },
  get SAMPLED() { return t('traceability.traceability_tracedisplay.text_cc571fe11204'); },
  get MATCHED() { return t('traceability.traceability_tracedisplay.text_77754f007fcc'); },
  get MISMATCH() { return t('traceability.traceability_tracedisplay.text_5e8950443231'); },
};

/**
 * MATCHED 成功(绿) / SAMPLED 信息(蓝) / UNSAMPLED 中性(灰) / MISMATCH 错误(红)。
 * Element Plus 里「蓝」是 `primary`、「灰」是 `info` —— 手机端的 info/neutral 两档
 * 在这里落到这两个型上。认不出来的码走 `info`。
 */
export const DNA_STATUS_TAG: Record<string, TagType> = {
  MATCHED: 'success',
  SAMPLED: 'primary',
  UNSAMPLED: 'info',
  MISMATCH: 'danger',
};

export function dnaStatusLabel(status?: string | null): string | null {
  if (!status) return null;
  return DNA_STATUS_LABEL[status] ?? status;
}

export function dnaStatusTag(status?: string | null): TagType {
  if (!status) return 'info';
  return DNA_STATUS_TAG[status] ?? 'info';
}

// ── 质量状态 ────────────────────────────────────────────────────────────────

export const QUALITY_STATUS_LABEL: Record<string, string> = {
  get PENDING() { return t('traceability.traceability_tracedisplay.text_f671b4fafb42'); },
  get PENDING_INSPECTION() { return t('traceability.traceability_tracedisplay.text_15fef04b7d3b'); },
  get INSPECTING() { return t('traceability.traceability_tracedisplay.text_f6790d80c1b7'); },
  get NEEDS_REVIEW() { return t('traceability.traceability_tracedisplay.text_7bf25421c6df'); },
  get PASSED() { return t('traceability.traceability_tracedisplay.text_3fa9b684903a'); },
  get PASS() { return t('traceability.traceability_tracedisplay.text_c84ad61b176d'); },
  get QUALIFIED() { return t('traceability.traceability_tracedisplay.text_c84ad61b176d'); },
  get FAILED() { return t('traceability.traceability_tracedisplay.text_2875bc4f7fcb'); },
  get FAIL() { return t('traceability.traceability_tracedisplay.text_08f69e042710'); },
  get CONDITIONAL() { return t('traceability.traceability_tracedisplay.text_aca30fe44524'); },
  get PARTIAL_PASS() { return t('traceability.traceability_tracedisplay.text_872962f2c03a'); },
  get REWORK_REQUIRED() { return t('traceability.traceability_tracedisplay.text_222f4d0aa21c'); },
  get REWORKING() { return t('traceability.traceability_tracedisplay.text_51999da281bd'); },
  get REWORK_COMPLETED() { return t('traceability.traceability_tracedisplay.text_fa9a05851bf5'); },
  get SCRAPPED() { return t('traceability.traceability_tracedisplay.text_59558db0c090'); },
};

export function qualityStatusLabel(status?: string | null): string | null {
  if (status == null || status === '') return null;
  const key = status.toUpperCase();
  return Object.prototype.hasOwnProperty.call(QUALITY_STATUS_LABEL, key)
    ? QUALITY_STATUS_LABEL[key]
    : status;
}

/** 待检验类=warning、合格类=success、不合格类=danger、认不出来=info。 */
export function qualityStatusTag(status?: string | null): TagType {
  switch (status?.toUpperCase()) {
    case 'PASSED':
    case 'PASS':
    case 'QUALIFIED':
    case 'REWORK_COMPLETED':
      return 'success';
    case 'FAILED':
    case 'FAIL':
    case 'SCRAPPED':
      return 'danger';
    case 'PENDING':
    case 'PENDING_INSPECTION':
    case 'INSPECTING':
    case 'NEEDS_REVIEW':
    case 'CONDITIONAL':
    case 'PARTIAL_PASS':
    case 'REWORK_REQUIRED':
    case 'REWORKING':
      return 'warning';
    default:
      return 'info';
  }
}

/** 表格单元格用: 认识的码给中文, 认不出来按全站约定写「未知状态（原码）」, 空值返回空串。 */
export function qualityStatusCellText(status?: string | null): string {
  if (status == null || `${status}`.trim() === '') return '';
  const label = qualityStatusLabel(status);
  return label !== status ? (label ?? '') : t('traceability.traceability_tracedisplay.text_72a35182d857', [status]);
}

// ── 产品名 ──────────────────────────────────────────────────────────────────

/** 批次挂在「多产出计划」的内部锚点产品上时的说法: 不暴露 __RAW_WORKFLOW_OWNER__ 内部常量。 */
export const unlinkedProductText = () => t('traceability.traceability_tracedisplay.text_2f97da57eb51');

export function traceProductName(name?: string | null): string {
  if (name == null || `${name}`.trim() === '') return '';
  return isRawWorkflowOwnerAnchorName(name) ? unlinkedProductText() : name;
}

// ── 召回箱数缺口 ────────────────────────────────────────────────────────────

const BOX_GAP_ACTION: Record<string, string> = {
  BOX_PACKAGING_SNAPSHOT_UNKNOWN: 'common.recallBox.packaging',
  BOX_UNIT_CONVERSION_UNKNOWN: 'common.recallBox.conversion',
  SHIPMENT_DEDUCTION_UNKNOWN: 'common.recallBox.deductionQuantity',
  SHIPMENT_EDGE_FACT_MISSING: 'common.recallBox.deduction',
  SHIPMENT_DEDUCTION_INCOMPLETE: 'common.recallBox.reconcile',
};

const BOX_GAP_LABEL: Record<string, string> = {
  get PHYSICAL_QUANTITY_UNKNOWN() { return t('traceability.traceability_tracedisplay.text_86bb6faf5c43'); },
  get RESERVED_QUANTITY_UNKNOWN() { return t('traceability.traceability_tracedisplay.text_f9676f566917'); },
  get SHIPMENT_LINE_FACT_MISSING() { return t('traceability.traceability_tracedisplay.text_04e018d49f34'); },
  get FINISHED_BATCH_FACT_MISSING() { return t('traceability.traceability_tracedisplay.text_aa14ecdf1172'); },
};

const UUID_RE = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi;

/**
 * 召回箱数缺口给人看的一行。认识的缺口码用中文; 认不出来的才退回后端 message,
 * 且把里面的 UUID 抹掉 (内部主键不展示)。⛔ 不显示 `BOX_..._UNKNOWN` 这类内部码。
 */
export function boxGapText(gap: { code?: string | null; message?: string | null }): string {
  const code = gap.code ?? '';
  if (Object.hasOwn(BOX_GAP_ACTION, code)) return useT().t(BOX_GAP_ACTION[code]);
  if (Object.prototype.hasOwnProperty.call(BOX_GAP_LABEL, code)) return BOX_GAP_LABEL[code];
  const message = (gap.message ?? '').replace(UUID_RE, '').replace(/\s{2,}/g, ' ').trim();
  return message;
}

/** 去重后的缺口文案: 多个来源同一种缺口只列一行。 */
export function boxGapLines(gaps: ReadonlyArray<{ code?: string | null; message?: string | null }>): string[] {
  const seen = new Set<string>();
  for (const g of gaps) {
    const text = boxGapText(g);
    if (text) seen.add(text);
  }
  return [...seen];
}

// ── 出货状态 ────────────────────────────────────────────────────────────────

export function shipmentStatusLabel(status?: string | null): string {
  switch (status?.toLowerCase()) {
    case 'delivered':
      return t('traceability.traceability_tracedisplay.text_1fb12e48bde3');
    case 'shipped':
      return t('traceability.traceability_tracedisplay.text_717318052793');
    case 'pending':
      return t('traceability.traceability_tracedisplay.text_7abacdb0087f');
    case 'returned':
      return t('traceability.traceability_tracedisplay.text_ff89d8790819');
    default:
      // 认不出来就原样显示; 空的说「未知」是手机端既有口径, 这里沿用。
      return status || t('traceability.traceability_tracedisplay.text_4d8c1c5b4283');
  }
}

export function shipmentStatusTag(status?: string | null): TagType {
  switch (status?.toLowerCase()) {
    case 'delivered':
      return 'success';
    case 'shipped':
      return 'primary';
    case 'pending':
      return 'warning';
    case 'returned':
      return 'danger';
    default:
      return 'info';
  }
}

// ── 血缘节点 ────────────────────────────────────────────────────────────────

export const NODE_TYPE_LABEL: Record<string, string> = {
  get MATERIAL_BATCH() { return t('traceability.traceability_tracedisplay.text_89c47ef5e018'); },
  get PRODUCTION_BATCH() { return t('traceability.traceability_tracedisplay.text_c675b0572236'); },
  get FINISHED_BATCH() { return t('traceability.traceability_tracedisplay.text_68742d730ccd'); },
  get SHIPMENT_RECORD() { return t('traceability.traceability_tracedisplay.text_ade7e323e25f'); },
};

/** 原料 / 生产 / 成品 / 出货 四种节点的图标 —— 与侧栏「仓储=Box」「生产=Operation」同一族。 */
export const NODE_TYPE_ICON: Record<string, Component> = {
  MATERIAL_BATCH: Box,
  PRODUCTION_BATCH: Operation,
  FINISHED_BATCH: Goods,
  SHIPMENT_RECORD: Van,
};

export function nodeTypeLabel(nodeType: string): string {
  return NODE_TYPE_LABEL[nodeType] ?? nodeType;
}

export function nodeTypeIcon(nodeType: string): Component {
  return NODE_TYPE_ICON[nodeType] ?? QuestionFilled;
}

/** 既没有批次号、也不许回显内部主键时的诚实说法。⛔ 不拿 nodeId 当兜底。 */
export const unnamedNodeText = () => t('traceability.traceability_tracedisplay.text_f8a9a927698b');

/** 「直接上游」「上游第 2 层」…… */
export function depthLabel(depth: number): string {
  return depth === 1 ? t('traceability.traceability_tracedisplay.text_5d3e25b5a5cc') : t('traceability.traceability_tracedisplay.text_d66d7ff63591', [depth]);
}

// ── 空段折叠 ────────────────────────────────────────────────────────────────

export const EMPTY_SECTION_LABEL = {
  get processingStages() { return t('traceability.traceability_tracedisplay.text_c55c5b03e585'); },
  get qualityInspections() { return t('traceability.traceability_tracedisplay.text_8a4bd8a4a5a9'); },
  get shipments() { return t('traceability.traceability_tracedisplay.text_23068a5d80ce'); },
} as const;

export type EmptySectionKey = keyof typeof EMPTY_SECTION_LABEL;

/** 三段里真正为空的那些合成一行灰字; 一段都不空时返回 null (那一行不出现)。 */
export function emptySectionsLine(empties: ReadonlyArray<EmptySectionKey>): string | null {
  if (empties.length === 0) return null;
  return t('traceability.traceability_tracedisplay.text_da1583ebd856', [empties.map((k) => EMPTY_SECTION_LABEL[k]).join('/')]);
}

// ── 时间 ────────────────────────────────────────────────────────────────────

/**
 * 后端 LocalDateTime(`2026-09-15T18:46:38`) → `2026-09-15 18:46`。溯源页「查询时间」「工序起止」
 * 与抽屉共用这一个出口。
 * ⛔ 不用 `toLocaleString()` —— 它跟浏览器语言走, 投屏机上实测出来的是 `9/15/2026, 6:46:38 PM`。
 * 解析不了的输入返回空串(调用方按「没有」处理, 那一行不渲染), 不抛、⛔ 不显示 `Invalid Date`。
 * ⚠️ 空值必须先挡: `dayjs(undefined)` 是「现在」, 不是无效。
 */
export function formatQueryTime(value?: string | null): string {
  if (value == null || `${value}`.trim() === '') return '';
  const parsed = dayjs(value);
  return parsed.isValid() ? parsed.format('YYYY-MM-DD HH:mm') : '';
}

/**
 * 「起 ~ 止」: 同一天只念一次日期 (`2026-09-10 08:00 ~ 08:40`), 跨天两头都带日期。
 * 起点解析不了整段为空; 止点解析不了只显示起点。
 */
export function formatTimeRange(start?: string | null, end?: string | null): string {
  const s = formatQueryTime(start);
  if (!s) return '';
  const e = formatQueryTime(end);
  if (!e) return s;
  const sameDay = s.slice(0, 10) === e.slice(0, 10);
  return `${s} ~ ${sameDay ? e.slice(11) : e}`;
}

// ── 损耗率 ──────────────────────────────────────────────────────────────────

/**
 * 工序「损耗率」显示: 只由投入/产出重量现算, ⛔ 不读后端 lossRate 字段
 * (历史工序记录该字段是百分数 0-100, 工艺单路径是比例 0-1, 口径不一, 乘 100 会得到 10000.0% 这类数)。
 * 投入 5% 损耗: 217.5 → 206.625 显示「5.0%」; 产出大于投入显示「增重 x%」; 投入为 0/缺失/单位不一致显示「—」。
 */
export function formatStageLossRate(
  input?: number | null,
  output?: number | null,
  unitsComparable = true,
): { text: string; reason: string } {
  if (input == null || output == null || !Number.isFinite(input) || !Number.isFinite(output)) {
    return { text: '—', get reason() { return t('traceability.traceability_tracedisplay.text_69df7d8e4c4d'); } };
  }
  if (!unitsComparable) return { text: '—', get reason() { return t('traceability.traceability_tracedisplay.text_2500450958f0'); } };
  if (input <= 0) return { text: '—', get reason() { return t('traceability.traceability_tracedisplay.text_084cd932b973'); } };
  const pct = ((input - output) / input) * 100;
  if (pct < 0) return { text: t('traceability.traceability_tracedisplay.text_9b042e6b4ac6', [(-pct).toFixed(1)]), get reason() { return t('traceability.traceability_tracedisplay.text_6244ecdb7b21'); } };
  return { text: `${pct.toFixed(1)}%`, get reason() { return t('traceability.traceability_tracedisplay.text_4bec75151a31'); } };
}

// ── 小工具 ──────────────────────────────────────────────────────────────────

export function isBlank(value: unknown): boolean {
  return value == null || value === '' || value === '-';
}

/**
 * 「品种 · 来源场 · 性别」这类拼接行: 缺哪一项就不显示哪一项。
 * ⛔ 不填「未知」占位 —— 占位会让「没登记」长得和「就叫未知」一样。
 */
export function joinPresent(parts: Array<string | null | undefined>): string | null {
  const present = parts.filter((p): p is string => !!p && `${p}`.trim().length > 0);
  return present.length === 0 ? null : present.join(' · ');
}

/**
 * 质检节点/行的显示名: 「质检 + 结论」。后端只有内部 inspectionId (UUID), 没有业务编号,
 * ⛔ 不拿它的片段(如 #823d7330)当编号显示给用户。
 */
export function inspectionNodeTitle(result?: string | null): string {
  return t('traceability.traceability_tracedisplay.text_c6ce5a887952', [qualityStatusLabel(result) || t('traceability.traceability_tracedisplay.text_63ec276c6386')]);
}
