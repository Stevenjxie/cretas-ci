/** 成品实物余量 = 生产入库 − 已发货 − 抽样消耗; 可用量再减预留。口径与后端 FinishedGoodsBatch 一致, 页面不再各写一份减法。 */
export interface FinishedGoodsQuantities {
  producedQuantity?: unknown;
  shippedQuantity?: unknown;
  sampleConsumedQuantity?: unknown;
  reservedQuantity?: unknown;
}

function number(value: unknown): number {
  const parsed = Number(value ?? 0);
  return Number.isFinite(parsed) ? parsed : 0;
}

/** 抽样消耗: 后端没有抽样时不返回这个字段, 就是 0。 */
export function sampledQuantity(batch: FinishedGoodsQuantities): number {
  return number(batch.sampleConsumedQuantity);
}

export function finishedGoodsPhysical(batch: FinishedGoodsQuantities): number {
  return number(batch.producedQuantity) - number(batch.shippedQuantity) - sampledQuantity(batch);
}

export function finishedGoodsAvailable(batch: FinishedGoodsQuantities): number {
  return finishedGoodsPhysical(batch) - number(batch.reservedQuantity);
}
