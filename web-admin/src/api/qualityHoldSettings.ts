// QC-HOLD-SCOPE-CONFIG-1201 — 质量扣留范围设置 (工厂开关 quality.ccp_deviation.hold_scope)
// QC-F4-QUARANTINE-WH-1202 — 同一张设置加「扣着的成品挪不挪进隔离仓」(quality.hold.quarantine_move_mode)
//   与「哪个仓是隔离仓」(仓库默认用途 QUARANTINE_DEFAULT)
//
// Backend: QualityHoldSettingsController @RequestMapping "/api/mobile/{factoryId}/quality-hold-settings"
//   GET  /  — 当前生效值 (经 FactoryDisciplinePolicy / WarehouseResolver, 与扣留判据读同一处)
//   PUT  /  — 写本厂值 (开关经 FactoryThresholdValueWriter.upsert, 隔离仓经
//             QuarantineSettingsService.designateQuarantineWarehouse; 都与建厂 AI 落库同一个方法)
//   POST /quarantine-moves — 专门通道「移入隔离仓」
import { get, put, post } from './request';

export type CcpDeviationHoldScope = 'WHOLE_PLAN' | 'AFFECTED_BATCH_ONLY';
export type QuarantineMoveMode = 'BLOCK' | 'INHERIT_AND_ALLOW' | 'QUARANTINE_CHANNEL';

export interface QualityHoldSettings {
  ccpDeviationHoldScope: CcpDeviationHoldScope;
  ccpDeviationHoldScopeOptions: CcpDeviationHoldScope[];
  ccpDeviationHoldScopeDefault: CcpDeviationHoldScope;
  quarantineMoveMode?: QuarantineMoveMode;
  quarantineMoveModeOptions?: QuarantineMoveMode[];
  quarantineMoveModeDefault?: QuarantineMoveMode;
  /** 未指定隔离仓时为 null: 扣着的货一律不移库 */
  quarantineWarehouseId?: string | null;
  quarantineWarehouseName?: string | null;
}

export interface QuarantineSettingsUpdate {
  quarantineMoveMode?: QuarantineMoveMode;
  /** null = 取消隔离仓 */
  quarantineWarehouseId?: string | null;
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

export async function updateQuarantineSettings(
  factoryId: string,
  body: QuarantineSettingsUpdate,
): Promise<QualityHoldSettings> {
  const res = await put<QualityHoldSettings>(`/${factoryId}/quality-hold-settings`, body);
  return res.data as QualityHoldSettings;
}

export interface QuarantineMoveResult {
  transferId: string;
  transferNumber: string;
  sourceBatchId: string;
  targetBatchId: string;
  targetWarehouseId: string;
  quantity: number;
  targetStatus: string;
  mode: QuarantineMoveMode;
}

export async function moveIntoQuarantine(
  factoryId: string,
  body: { batchId: string; quantity: number; targetWarehouseId?: string },
): Promise<QuarantineMoveResult> {
  const res = await post<QuarantineMoveResult>(`/${factoryId}/quality-hold-settings/quarantine-moves`, body);
  return res.data as QuarantineMoveResult;
}
