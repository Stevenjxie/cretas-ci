/**
 * 有专门设置卡片的阈值 key: 通用阈值表里不出现, 只经卡片读写 (写入口只有一处)。
 * QC-HOLD-SCOPE-CONFIG-1201: 关键控制点偏离扣留范围。
 * QC-F4-QUARANTINE-WH-1202: 扣着的成品挪不挪进隔离仓。
 */
export const DEDICATED_CARD_KEYS: ReadonlySet<string> = new Set([
  'quality.ccp_deviation.hold_scope',
  'quality.hold.quarantine_move_mode',
]);
