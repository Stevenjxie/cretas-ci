/**
 * 财务经理工作台审批的「预览 → 确认」两阶段流程。
 *
 * 协议照 AIQuery.vue + AiOperationCard.vue 的现成做法 (TCC):
 *   1. /ai-intents/execute 带 previewOnly=true → status=PREVIEW + confirmableAction
 *   2. 用户在对话框点确认 → /ai-intents/confirm (confirmIntentAction, 令牌放请求头)
 * 前端不自带 confirmed:true 绕过后端确认闸; 失败如实抛出后端原因。
 */
import type { IntentExecuteResponse } from '@/api/smartbi/intent-chat';
import { useT } from '@/i18n-pilot/useT';

export type ApprovalActionKind = 'APPROVE' | 'REJECT';
export type ConfirmableAction = NonNullable<IntentExecuteResponse['confirmableAction']>;

export interface ApprovalTarget {
  instanceId: string;
  currentNodeId?: string;
}

export interface ApprovalFlowDeps {
  /** 预览调用: 必须以 previewOnly 发出, 不执行。 */
  preview: (params: Record<string, unknown>) => Promise<IntentExecuteResponse>;
  /** 确认调用: 带预览返回的令牌, 执行已预览的写操作。 */
  confirm: (action: ConfirmableAction) => Promise<IntentExecuteResponse>;
}

export interface ApprovalPreview {
  instanceId: string;
  action: ApprovalActionKind;
  message: string;
  confirmable: ConfirmableAction;
}

const { t } = useT();
const checkHint = () => t('common.financeApproval.checkHint');

function reasonOf(response: IntentExecuteResponse | null | undefined, fallback: string): string {
  return response?.message || response?.formattedText || fallback;
}

/** 第一阶段: 预览。返回可确认的预览, 否则抛出带真实原因的错误。 */
export async function requestApprovalPreview(
  deps: ApprovalFlowDeps,
  target: ApprovalTarget,
  action: ApprovalActionKind,
  notes: string,
): Promise<ApprovalPreview> {
  const expectedNodeId = target.currentNodeId?.trim();
  if (!expectedNodeId) {
    throw new Error(t('common.financeApproval.missingNode'));
  }
  const response = await deps.preview({
    instanceId: target.instanceId,
    action,
    notes,
    expectedNodeId,
  });
  const confirmable = response?.confirmableAction;
  if (response?.status !== 'PREVIEW' || !confirmable
    || !confirmable.confirmToken || !confirmable.commandDigest || !confirmable.expiresAt) {
    throw new Error(`${reasonOf(response, t('common.financeApproval.noPreview'))} ${checkHint()}`);
  }
  // 生产的 previewData 是预览 JSON 整体 {success, data:{instanceId, action, message, ...}}，
  // 业务字段在里面一层；兼容没有外层包装的形状。
  const raw = confirmable.previewData as Record<string, unknown> | null | undefined;
  const inner = (raw && typeof raw.data === 'object' && raw.data !== null ? raw.data : raw) as Record<string, unknown> | null | undefined;
  if (!inner || inner.instanceId !== target.instanceId || inner.action !== action) {
    throw new Error(`${t('common.financeApproval.previewMismatch')}${checkHint()}`);
  }
  const detail = typeof inner.message === 'string' ? inner.message.trim() : '';
  return {
    instanceId: target.instanceId,
    action,
    message: detail || confirmable.description || '',
    confirmable,
  };
}

/** 第二阶段: 用户点确认后才调用。只有 SUCCESS 且回显一致才返回结果。 */
export async function confirmApprovalPreview(
  deps: ApprovalFlowDeps,
  preview: ApprovalPreview,
): Promise<IntentExecuteResponse> {
  const response = await deps.confirm(preview.confirmable);
  const echoed = response?.resultData;
  if (response?.status !== 'SUCCESS' || echoed?.instanceId !== preview.instanceId
    || echoed.action !== preview.action) {
    const detail = response?.status === 'SUCCESS'
      ? t('common.financeApproval.noResultForDoc')
      : reasonOf(response, t('common.financeApproval.noExecutedResult'));
    throw new Error(`${detail} ${checkHint()}`);
  }
  return response;
}
