/**
 * Factory Production Gold API client.
 *
 * Wraps the 3 /api/smartbi/factory/* endpoints exposed by the Python backend.
 * All endpoints return { success, data, message } envelope.
 *
 * NOTE: pythonFetch auto-converts snake_case → camelCase via transformKeys
 * (see common.ts). Interfaces here describe the camelCase shape callers receive.
 *
 * RBAC: cost fields (totalMaterialCost, totalLaborCost, etc.) are stripped
 *       server-side for non-price roles → returned as null. Frontend additionally
 *       gates the entire cost section behind canViewPrice.
 */
import { pythonFetch, PYTHON_LLM_TIMEOUT_MS } from './common';

// ── Shared query builder ──────────────────────────────────────────────────────

export interface FactoryDateQuery {
  factoryId: string;
  startDate?: string; // YYYY-MM-DD; omit = all history
  endDate?: string;
  productTypeId?: string;
}

function _buildQuery(args: FactoryDateQuery): string {
  const p = new URLSearchParams({ factory_id: args.factoryId });
  if (args.startDate) p.set('startDate', args.startDate);
  if (args.endDate) p.set('endDate', args.endDate);
  if (args.productTypeId) p.set('productTypeId', args.productTypeId);
  return p.toString();
}

// ── Response types ────────────────────────────────────────────────────────────

/** One day's cost structure row (all-product rollup) */
export interface CostStructureRow {
  factoryId: string;
  statDate: string; // YYYY-MM-DD
  productTypeId: string | null;
  batchCount: number;
  totalPlannedQty: number | null;
  totalActualQty: number | null;
  totalGoodQty: number | null;
  avgYieldRate: number | null;
  /** null when role lacks price view permission */
  totalMaterialCost: number | null;
  totalLaborCost: number | null;
  totalEquipmentCost: number | null;
  totalOtherCost: number | null;
  totalCost: number | null;
  version: number | null;
  updatedAt: string | null;
}

export interface CostStructureSummary {
  /** 按批次数加权的平均良品率（后端算）；null = 没有可计算良品率的批次 */
  avgYieldRate?: number | null;
  yieldBatchCount?: number;
  totalMaterialCost: number | null;
  totalLaborCost: number | null;
  totalEquipmentCost: number | null;
  totalOtherCost: number | null;
  totalCost: number | null;
  batchCount: number;
  totalActualQty: number | null;
  quantityByUnit?: Record<string, number>;
}

export interface CostStructureData {
  rows: CostStructureRow[];
  summary: CostStructureSummary | Record<string, never>;
}

export interface CostStructureResponse {
  success: boolean;
  data: CostStructureData | null;
  message: string;
}

/** One point on the yield trend */
export interface YieldTrendPoint {
  statDate: string;
  /** 良品率 = 良品 ÷ 实际产出 × 100，只算有良品率的批次 */
  avgYieldRate: number | null;
  yieldBatchCount?: number;
  batchCount: number;
  totalActualQty: number | null;
  totalGoodQty: number | null;
  /** null when role lacks price view permission */
  totalCost: number | null;
}

export interface YieldTrendData {
  trend: YieldTrendPoint[];
  productTypeId: string | null;
}

export interface YieldTrendResponse {
  success: boolean;
  data: YieldTrendData | null;
  message: string;
}

/** One product's aggregated cost comparison */
export interface ProductCostItem {
  productTypeId: string;
  unit: string | null;
  productName?: string | null;
  batchCount: number;
  totalActualQty: number | null;
  totalGoodQty: number | null;
  avgYieldRate: number | null;
  /** null when role lacks price view permission */
  totalMaterialCost: number | null;
  totalLaborCost: number | null;
  totalEquipmentCost: number | null;
  totalOtherCost: number | null;
  totalCost: number | null;
  costPerUnit: number | null;
  /** 有成本的批次数；单位成本只基于这些批次 */
  costedBatchCount?: number;
  /** 有良品率（报了良品与实际产出）的批次数；良品率只基于这些批次 */
  yieldBatchCount?: number;
}

export interface ProductCostCompareData {
  products: ProductCostItem[];
}

export interface ProductCostCompareResponse {
  success: boolean;
  data: ProductCostCompareData | null;
  message: string;
}

// ── API functions ─────────────────────────────────────────────────────────────

export interface ExternalProductionRow {
  reportDate: string;
  productCode: string;
  productName: string;
  processName: string;
  unit: string;
  goodQty: number;
  defectQty: number;
  defectRate: number | null;
  reportCount: number;
}

export interface ExternalProductionData {
  sourceSystem: 'blacklake';
  sourceLabel: string;
  snapshotCollectedAt: string;
  stale: boolean;
  yieldRate: null;
  cost: null;
  unavailableMessage: string;
  rows: ExternalProductionRow[];
}

export function getExternalProduction(args: FactoryDateQuery, summaryOnly = false, configuredSource = false) {
  const query = new URLSearchParams(_buildQuery(args));
  if (summaryOnly) query.set('summaryOnly', 'true');
  if (configuredSource) query.set('configuredSource', 'true');
  return pythonFetch<{ success: boolean; data: ExternalProductionData | null; message: string }>(
    `/api/smartbi/factory/external-production?${query}`,
  );
}

export interface ExternalIssueQuantity {
  unit: string | null;
  quantity: number;
}

export interface ExternalCostMetrics {
  materialCost: number | null;
  materialCostMissingOrders: number;
  laborCost: number | null;
  laborCostMissingOrders: number;
  totalCost: number | null;
  costMissingOrders: number;
  unitCosts: Array<{
    unit: string;
    cost: number;
    workOrderCount: number;
    zeroMaterialCostOrders: number;
  }>;
  unitCostMissingOrders: number;
  inputByUnit: ExternalIssueQuantity[];
  issuedMaterialCost: number | null;
  yieldRate: number | null;
  yieldComparableOrders: number;
  workOrderCount: number;
  priceMissingCount: number | null;
  valuationIssueCount: number | null;
  overheadMissingCount: number;
  /** Orders whose Blacklake cost includes a negatively priced issue line; withheld from every sum. */
  costUnreliableOrders?: number;
  excludedTotalCost?: number | null;
}

export interface ExternalUnreliableLine {
  lineId: string;
  materialCode: string;
  materialName: string | null;
  unit: string | null;
  quantity: number;
  unitPrice: number;
}

/** 黑湖录入异常：领料单价为负（数量为正）。 */
export interface ExternalCostAlert {
  type: 'negative_unit_price';
  severity: 'high';
  lineId: string;
  issueDate: string;
  workOrderCode: string | null;
  materialCode: string;
  materialName: string | null;
  unit: string | null;
  quantity: number;
  unitPrice: number;
}

export interface ExternalWorkOrderCost {
  workOrderCode: string;
  costDate: string;
  productCode: string;
  productName: string | null;
  outputUnit: string | null;
  outputQty: number | null;
  materialCost: number | null;
  laborCost: number | null;
  totalCost: number | null;
  unitCost: number | null;
  inputByUnit: ExternalIssueQuantity[];
  yieldRate: number | null;
  yieldUnavailableReason: 'missing_issue' | 'incompatible_units' | 'missing_output' |
    'snapshot_mismatch' | 'nonpositive_input' | null;
  /** 黑湖人工按工序（已舍入到分，舍入差在最后一道工序）。材料没有工序，不拆。 */
  processLabor?: ExternalProcessLabor[];
  /** 各工序之和是否等于工单人工（到分）；null = 没有工序明细或工单人工缺失。 */
  processLaborMatchesOrder?: boolean | null;
  /** True: cost fields are null because Blacklake summed a negatively priced line; raw values below. */
  costUnreliable?: boolean;
  componentMismatch?: boolean | null;
  rawMaterialCost?: number | null;
  rawTotalCost?: number | null;
  unreliableLines?: ExternalUnreliableLine[];
}

export interface ExternalProcessLabor {
  processName: string;
  laborCost: number;
  /** null = 黑湖没有记录这道工序的工时（缺失或 0），不是 0 秒。 */
  durationSeconds: number | null;
}

export interface ExternalMaterialIssue {
  lineId: string;
  issueDate: string;
  workOrderCode: string | null;
  materialCode: string;
  materialName: string | null;
  unit: string | null;
  quantity: number;
  effectiveUnitPrice: number | null;
  issueCost: number | null;
  priceSource: 'reported' | 'moving_avg' | 'price_missing' | 'invalid_valuation';
  negativeUnitPrice?: number | null;
}

export interface ExternalCostData {
  sourceSystem: 'blacklake';
  sourceLabel: string;
  costCollectedAt: string | null;
  issueCollectedAt: string | null;
  stale: boolean;
  permissionMessage: string | null;
  summary: ExternalCostMetrics | null;
  daily: Array<ExternalCostMetrics & { costDate: string; hasMaterialCredit: boolean }>;
  products: Array<ExternalCostMetrics & { productCode: string; productName: string | null }>;
  workOrders: ExternalWorkOrderCost[];
  materialIssues: ExternalMaterialIssue[];
  alerts?: ExternalCostAlert[];
}

export interface ExternalProductionOverview {
  sourceSystem: 'blacklake';
  sourceLabel: string;
  snapshotCollectedAt: string | null;
  stale: boolean;
  repeatedSnapshot?: boolean;
  latestReportDate: string | null;
  earliestActivityDate?: string | null;
  latestActivityDate?: string | null;
  dailyReportCounts?: Array<{ date: string; count: number }>;
  latestOutput: Array<{ unit: string; quantity: number | string }>;
  weekOutput: Array<{ unit: string; quantity: number | string }>;
  weekStart: string;
  weekEnd: string;
}

export function getExternalProductionOverview(factoryId: string) {
  return pythonFetch<{ success: boolean; data: ExternalProductionOverview | null; message: string }>(
    `/api/smartbi/factory/external-production/overview?${_buildQuery({ factoryId })}`,
  );
}

export function getExternalCost(args: FactoryDateQuery, configuredSource = false) {
  const query = new URLSearchParams(_buildQuery(args));
  if (configuredSource) query.set('configuredSource', 'true');
  return pythonFetch<{ success: boolean; data: ExternalCostData | null; message: string }>(
    `/api/smartbi/factory/external-cost?${query}`,
  );
}

/**
 * GET /api/smartbi/factory/cost-structure
 * Returns daily cost breakdown (material/labor/equipment/other) + summary.
 * Dates optional → full history.
 */
export async function getFactoryCostStructure(
  args: FactoryDateQuery,
): Promise<CostStructureResponse> {
  return pythonFetch<CostStructureResponse>(
    `/api/smartbi/factory/cost-structure?${_buildQuery(args)}`,
    { timeoutMs: PYTHON_LLM_TIMEOUT_MS },
  );
}

/**
 * GET /api/smartbi/factory/yield-trend
 * Returns daily yield-rate trend (optionally filtered by product type).
 */
export async function getFactoryYieldTrend(
  args: FactoryDateQuery,
): Promise<YieldTrendResponse> {
  return pythonFetch<YieldTrendResponse>(
    `/api/smartbi/factory/yield-trend?${_buildQuery(args)}`,
    { timeoutMs: PYTHON_LLM_TIMEOUT_MS },
  );
}

/**
 * GET /api/smartbi/factory/product-cost-compare
 * Returns per-product cost aggregation, sorted by totalCost DESC.
 */
export async function getFactoryProductCostCompare(
  args: FactoryDateQuery,
): Promise<ProductCostCompareResponse> {
  return pythonFetch<ProductCostCompareResponse>(
    `/api/smartbi/factory/product-cost-compare?${_buildQuery(args)}`,
    { timeoutMs: PYTHON_LLM_TIMEOUT_MS },
  );
}

// ── T6 Phase-2: Fused timeseries (production domain) ─────────────────────────

/** One fused timeseries row as returned by the resolver. */
export interface FusedTimeseriesRow {
  period: string;
  canonicalField: string;
  valueNum: number | null;
  dims: Record<string, unknown>;
}

export interface FusedTimeseriesResponse {
  success: boolean;
  data: FusedTimeseriesRow[] | null;
  message: string;
}

/** Valid domain values for the fused timeseries endpoint. */
export type FusedDomain = 'production' | 'sales' | 'purchase' | 'inventory';

/**
 * GET /api/smartbi/factory/production-fused
 *
 * Returns timeseries rows from the resolver for the specified domain.
 * ``domain`` defaults to ``'production'`` — callers that omit it get the
 * same behaviour as before (backward-compatible).
 * Fail-open: server returns [] when no data is available.
 */
export async function getFactoryProductionFused(args: {
  factoryId: string;
  start?: string;
  end?: string;
  /** Timeseries domain. Defaults to 'production' when omitted. */
  domain?: FusedDomain;
}): Promise<FusedTimeseriesResponse> {
  const p = new URLSearchParams({ factory_id: args.factoryId });
  if (args.start) p.set('start', args.start);
  if (args.end) p.set('end', args.end);
  if (args.domain) p.set('domain', args.domain);
  return pythonFetch<FusedTimeseriesResponse>(
    `/api/smartbi/factory/production-fused?${p.toString()}`,
    { timeoutMs: PYTHON_LLM_TIMEOUT_MS },
  );
}
