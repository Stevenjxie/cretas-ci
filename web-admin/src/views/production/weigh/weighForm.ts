import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * 迁移 P5 称重报工表单（纯函数，前端字段旁提示；服务端 WeighingEntryRules 同口径兜底）。
 *
 * 口径（原型 R23/R25/R34/R36）：
 *   良品净重 = 良品毛重 − 皮重；工序出成率 = 良品净重 ÷ 投入；单位 kg，两位小数。
 *   R36：开始 / 结束时间晚于现在 5 分钟以上 ⇒ 字段旁提示「时间晚于现在」，不能保存。
 *   R34：出成率 ≥ 100%、开始 = 结束 ⇒ 只提示「会标为数据疑点」，不拦（不改原值，由车间核对）。
 *   时间按北京时间：报工日期 + HH:mm；结束早于开始视为跨零点（结束算次日）。
 */
import type { WeighingSubmitPayload } from '@/api/weighing';

export const FUTURE_TOLERANCE_MS = 5 * 60 * 1000;
const BJ_OFFSET = '+08:00';

export interface WeighDraft {
  inputKg: string;
  goodGrossKg: string;
  tareKg: string;
  defectKg: string;
  /** YYYY-MM-DD（北京时间） */
  date: string;
  /** HH:mm */
  start: string;
  end: string;
}

export type WeighField = keyof WeighDraft;

export interface WeighCheck {
  errors: Partial<Record<WeighField, string>>;
  warnings: Partial<Record<WeighField, string>>;
  /** 良品净重（kg）；毛重或皮重不合法时为 null */
  netKg: number | null;
  /** 本笔出成率（0~1+）；算不出为 null */
  yieldRate: number | null;
  ok: boolean;
}

const r2 = (n: number) => Math.round(n * 100) / 100;

/** 小数位数（去掉末尾 0）；'2.50' → 1，'0.125' → 3。 */
function decimals(v: string): number {
  const frac = (v ?? '').trim().split('.')[1] ?? '';
  return frac.replace(/0+$/, '').length;
}

function num(v: string): number | null | 'bad' {
  const t = (v ?? '').trim();
  if (!t) return null;
  const n = Number(t);
  return Number.isFinite(n) ? n : 'bad';
}

/** 北京时间的「今天」YYYY-MM-DD 与「现在」HH:mm。 */
export function beijingNow(now: Date): { date: string; time: string } {
  const bj = new Date(now.getTime() + 8 * 3600 * 1000);
  const p = (n: number) => String(n).padStart(2, '0');
  return {
    date: `${bj.getUTCFullYear()}-${p(bj.getUTCMonth() + 1)}-${p(bj.getUTCDate())}`,
    time: `${p(bj.getUTCHours())}:${p(bj.getUTCMinutes())}`,
  };
}

function at(date: string, hhmm: string): number | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || !/^\d{1,2}:\d{2}$/.test(hhmm)) return null;
  const [h, m] = hhmm.split(':');
  const t = Date.parse(`${date}T${h.padStart(2, '0')}:${m}:00${BJ_OFFSET}`);
  return Number.isFinite(t) ? t : null;
}

export function checkWeigh(d: WeighDraft, now: Date): WeighCheck {
  const errors: WeighCheck['errors'] = {};
  const warnings: WeighCheck['warnings'] = {};

  const input = num(d.inputKg);
  if (input === null) errors.inputKg = t('production.weigh_weighform.text_659968010261');
  else if (input === 'bad') errors.inputKg = t('production.weigh_weighform.text_968eed33c148');
  else if (input <= 0) errors.inputKg = t('production.weigh_weighform.text_bf0ced832db4');

  const gross = num(d.goodGrossKg);
  if (gross === null) errors.goodGrossKg = t('production.weigh_weighform.text_7eb62d756c84');
  else if (gross === 'bad') errors.goodGrossKg = t('production.weigh_weighform.text_e0d228ad489f');
  else if (gross < 0) errors.goodGrossKg = t('production.weigh_weighform.text_58bc7ca17048');

  const tare = num(d.tareKg);
  if (tare === 'bad') errors.tareKg = t('production.weigh_weighform.text_e160b943e5c3');
  else if (tare !== null && tare < 0) errors.tareKg = t('production.weigh_weighform.text_f0996bd2a3d8');
  else if (tare !== null && decimals(d.tareKg) > 2) errors.tareKg = t('production.weigh_weighform.text_f38ff46be14e');
  else if (tare !== null && typeof gross === 'number' && tare > gross) {
    errors.tareKg = t('production.weigh_weighform.text_504df37a2378', [tare, gross]);
  }

  const defect = num(d.defectKg);
  if (defect === 'bad') errors.defectKg = t('production.weigh_weighform.text_c5cf6f7ba664');
  else if (defect !== null && defect < 0) errors.defectKg = t('production.weigh_weighform.text_9beddb8f11f3');

  let netKg: number | null = null;
  if (typeof gross === 'number' && gross >= 0 && !errors.tareKg) netKg = r2(gross - (typeof tare === 'number' ? tare : 0));
  let yieldRate: number | null = null;
  if (netKg !== null && typeof input === 'number' && input > 0) {
    yieldRate = netKg / input;
    if (yieldRate >= 1) {
      warnings.goodGrossKg = t('production.weigh_weighform.text_631e81e3c78c', [(yieldRate * 100).toFixed(2)]);
    }
  }

  const s = at(d.date, d.start);
  let e = at(d.date, d.end);
  if (!d.date) errors.date = t('production.weigh_weighform.text_f98987db63a3');
  if (s === null) errors.start = t('production.weigh_weighform.text_8dd57cb6cace');
  if (e === null) errors.end = t('production.weigh_weighform.text_7c32f9389415');
  if (s !== null && e !== null) {
    if (d.start === d.end) warnings.end = t('production.weigh_weighform.text_7d3f39e66d5c');
    else if (e < s) e += 24 * 3600 * 1000;
  }
  const limit = now.getTime() + FUTURE_TOLERANCE_MS;
  if (s !== null && s > limit) errors.start = t('production.weigh_weighform.text_86d708c551e8');
  if (e !== null && e > limit) errors.end = t('production.weigh_weighform.text_86d708c551e8');

  return { errors, warnings, netKg, yieldRate, ok: Object.keys(errors).length === 0 };
}

export function buildPayload(d: WeighDraft, taskId: number, clientRequestId: string, netKg: number): WeighingSubmitPayload {
  const tare = num(d.tareKg);
  const defect = num(d.defectKg);
  return {
    workProcessTaskId: taskId,
    clientRequestId,
    inputQuantity: r2(Number(d.inputKg)),
    inputUnit: 'kg',
    outputQuantity: netKg,
    outputUnit: 'kg',
    tareWeight: typeof tare === 'number' ? r2(tare) : null,
    defectQuantity: typeof defect === 'number' ? r2(defect) : null,
    laborSegments: [{ startTime: d.start, endTime: d.end }],
    businessDate: d.date,
    markComplete: false,
  };
}

/** 服务端 hintTarget（如 laborSegments[0].endTime / tareWeight）映射回表单字段，错误显示在字段旁。 */
export function fieldOfHintTarget(target: string | undefined | null): WeighField | null {
  if (!target) return null;
  if (/startTime$/.test(target)) return 'start';
  if (/endTime$/.test(target)) return 'end';
  if (target === 'tareWeight') return 'tareKg';
  if (target === 'inputQuantity') return 'inputKg';
  if (target === 'outputQuantity') return 'goodGrossKg';
  if (target === 'businessDate') return 'date';
  return null;
}
