// QC-HOLD-SCOPE-CONFIG-1201 — 质量扣留范围设置 (工厂开关 quality.ccp_deviation.hold_scope)
//
// Backend: QualityHoldSettingsController @RequestMapping "/api/mobile/{factoryId}/quality-hold-settings"
//   GET  /  — 当前生效值 (经 FactoryDisciplinePolicy, 与扣留判据读同一处)
//   PUT  /  — 写本厂值 (经 FactoryThresholdValueWriter.upsert, 与建厂 AI 落库同一个方法)
import { get, put } from './request';

export type CcpDeviationHoldScope = 'WHOLE_PLAN' | 'AFFECTED_BATCH_ONLY';

export interface QualityHoldSettings {
  ccpDeviationHoldScope: CcpDeviationHoldScope;
  ccpDeviationHoldScopeOptions: CcpDeviationHoldScope[];
  ccpDeviationHoldScopeDefault: CcpDeviationHoldScope;
}

export async function getQualityHoldSettings(factoryId: string): Promise<QualityHoldSettings> {
  const res = await get<QualityHoldSettings>(`/${factoryId}/quality-hold-settings`);
  return res.data as QualityHoldSettings;
}

export async function updateQualityHoldSettings(
  factoryId: string,
  ccpDeviationHoldScope: CcpDeviationHoldScope,
): Promise<QualityHoldSettings> {
  const res = await put<QualityHoldSettings>(`/${factoryId}/quality-hold-settings`, { ccpDeviationHoldScope });
  return res.data as QualityHoldSettings;
}
