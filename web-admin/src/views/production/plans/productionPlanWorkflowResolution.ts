import { useT } from '@/i18n-pilot/useT';
import type { WorkflowResolutionCandidate } from '@/api/productionPlan';

const { t: localize } = useT();

export type PlanWorkflowResolutionMode = 'SINGLE_OUTPUT' | 'SHARED_MULTI_OUTPUT' | 'NONE';

export interface PlanWorkflowResolution {
  mode: PlanWorkflowResolutionMode;
  candidates: WorkflowResolutionCandidate[];
  /**
   * 覆盖了所选成品、但**还多产出别的联产成品**的图(2026-09-02)。
   *
   * ⛔ 它们**不进** `candidates` —— 精确匹配那条规则(D6)不动。
   * 存在的唯一理由是让界面能说清「为什么不行」：`mode: 'NONE'` 原本让界面打
   * 「未找到覆盖该产品的工序 Workflow，请前往 Workflow 配置」，把用户支去重配一张
   * **本来就正确**的图。实测(本机 UAT, 汉堡肉产品族)：后端返回的是
   * 「匹配到包含额外联产成品的 Workflow，请确认完整产出集合」+ 4 个终端产出,
   * 而界面显示「未找到」—— 内容对不上, 且指错方向。
   */
  jointSupersets: WorkflowResolutionCandidate[];
}

function uniqueIds(ids: readonly string[]): string[] {
  return [...new Set(ids.filter(Boolean))];
}

export function workflowCandidateOutputIds(candidate: WorkflowResolutionCandidate): string[] {
  const terminalIds = (candidate.terminalOutputs || []).map((output) => output.productTypeId);
  return uniqueIds(terminalIds.length > 0 ? terminalIds : (candidate.outputProductTypeIds || []));
}

/**
 * 计划匹配只看已发布 Workflow 的真实终端产出，不看 owner：
 * - 只认完全匹配：图的终端产出集合必须等于所选成品集合（2026-08-10 D6）；
 * - 没有完全匹配就返回 NONE，不再退回「额外联产成品最少」的超集候选；
 * - 完全匹配有多张时全部保留，交给用户按工序链显式选择。
 */
export function resolvePlanWorkflowCandidates(
  requestedProductTypeIds: readonly string[],
  candidates: readonly WorkflowResolutionCandidate[],
): PlanWorkflowResolution {
  const requested = uniqueIds(requestedProductTypeIds);
  if (requested.length === 0) return { mode: 'NONE', candidates: [], jointSupersets: [] };

  const matching = candidates.filter((candidate) => {
    const outputs = workflowCandidateOutputIds(candidate);
    const coversRequested = requested.every((id) => outputs.includes(id));
    return coversRequested;
  });

  // 🔴 2026-08-10 (D6): 只认精确匹配, 不再退回「额外联产成品最少」的超集候选。
  //
  // 后端写入侧(requireResolutionForAnchor / resolvePinnedPlanOutputContract /
  // assertPinnedWorkflowCoversOutputs)已收紧为相等判定; 这里若保留兜底, 候选列表会把
  // 联产图摆给用户, 点下去才被后端拒 —— 同一条规则两处口径打架。
  //
  // 注意: 后端**发现路径**(resolveForOutputs)仍是包含语义, 那是给 BOM 复制与辅料
  // 工作台用的。本文件服务的是建计划, 用精确口径。
  const samePriority = matching.filter((candidate) => {
    const outputs = workflowCandidateOutputIds(candidate);
    return outputs.length === requested.length && requested.every((id) => outputs.includes(id));
  });

  return {
    mode: samePriority.length === 0
      ? 'NONE'
      : requested.length === 1 ? 'SINGLE_OUTPUT' : 'SHARED_MULTI_OUTPUT',
    candidates: samePriority,
    // 只在没有精确匹配时才有意义 —— 有精确匹配时界面根本不该提别的图。
    jointSupersets: samePriority.length === 0
      ? matching.filter((candidate) => workflowCandidateOutputIds(candidate).length > requested.length)
      : [],
  };
}

export function workflowCandidateBindingProductTypeId(
  candidate: WorkflowResolutionCandidate,
  requestedProductTypeIds: readonly string[],
): string | null {
  return candidate.bindingProductTypeId
    || candidate.ownerProductTypeId
    || (requestedProductTypeIds.length === 1 ? requestedProductTypeIds[0] : null);
}

export function workflowCandidateProcessSummary(candidate: WorkflowResolutionCandidate): string {
  const steps = (candidate.processSteps || []).map((step) => step.trim()).filter(Boolean);
  return steps.length > 0 ? steps.join(' → ') : localize('production.productionplanworkflowresolution.text_0d8323fa3d62');
}

export function workflowCandidateExtraOutputs(
  candidate: WorkflowResolutionCandidate,
  requestedProductTypeIds: readonly string[],
): string[] {
  const requested = new Set(uniqueIds(requestedProductTypeIds));
  return workflowCandidateOutputIds(candidate).filter((id) => !requested.has(id));
}

export function workflowCandidateTopologyLabel(candidate: WorkflowResolutionCandidate): string {
  if (candidate.workflowType === 'RAW_MATERIAL_SPLIT') return localize('production.productionplanworkflowresolution.text_08e510ae41a3');
  if (candidate.workflowType === 'JOINT_PRODUCTION') return localize('production.productionplanworkflowresolution.text_5d31ce0cbe17');
  if (candidate.workflowType === 'SINGLE_OUTPUT_PRODUCT') {
    if (candidate.logicalRootInputCount != null && candidate.logicalRootInputCount > 1) {
      return localize('production.productionplanworkflowresolution.text_284302306b5d');
    }
    if (candidate.logicalRootInputCount === 1) return localize('production.productionplanworkflowresolution.text_41a8d34485c6');
    return localize('production.productionplanworkflowresolution.text_c9d36b7ef417');
  }
  return localize('production.productionplanworkflowresolution.text_15397500d2ed');
}
