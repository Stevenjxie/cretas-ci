/**
 * Production Plan API
 * Import/Export and reference data endpoints for production plans
 */
import request from './request'
import { get, post } from './request'
import type { ProductionDocumentTrace } from '@/types/productionDocumentTrace'

/** Download the Excel import template (returns Blob) */
export function downloadImportTemplate(factoryId: string) {
  return request.get(`/${factoryId}/production-plans/import-template`, {
    responseType: 'blob',
  })
}

/** Import production plans from an Excel file */
export function importProductionPlans(factoryId: string, formData: FormData) {
  return post<{
    totalCount: number
    successCount: number
    failureCount: number
    failureDetails?: Array<{ rowNumber: number; reason: string }>
  }>(`/${factoryId}/production-plans/import`, formData)
}

/** Export production plans as Excel (returns Blob) */
export function exportProductionPlans(factoryId: string, params?: Record<string, string>) {
  return request.get(`/${factoryId}/production-plans/export`, {
    params,
    responseType: 'blob',
  })
}

/** Get all production lines for a factory */
export function getProductionLines(factoryId: string, status?: string) {
  return get<Array<{ id: string; name: string; status: string; [key: string]: unknown }>>(`/${factoryId}/scheduling/production-lines`, {
    params: status ? { status } : undefined
  })
}

/** Get supervisors (workshop supervisors) for a factory */
export function getSupervisors(factoryId: string) {
  // 🔴 2026-08-22: 改调只读名录。原来调 GET /users(要 **hr** 权限) ⇒ 生产经理打开
  //   生产计划页当场「加载参考数据失败」+ 弹窗「您的角色[生产经理]在[人事管理]模块无权限」。
  //   ▎选一个车间主管只需要「谁是谁」, ⛔ 不该要求人事权限。
  // ⚠️ 这一处是我上一批修选人器时**漏掉的** —— 它藏在 api/ 封装里,
  //   而漂移扫描器只认视图里的模板串调用(它自己文件头写明的盲区)。
  // ⚠️ roleCode 必须**小写**: 库里 users.role_code 是 workshop_supervisor,
  //   原来传的 'WORKSHOP_SUPERVISOR' 分页端点根本不认(和排班页同一个潜伏缺陷) ——
  //   ⇒ 有 hr 权限的人拿到的是**全厂的人**, 而且不报错。
  return get<Array<{ id: number; username: string; realName?: string; [key: string]: unknown }>>(
    `/${factoryId}/users/directory`, { params: { roleCode: 'workshop_supervisor' } })
}

/**
 * 工厂级"免工序报工默认值" (Fable 审计修复 — 多租户安全, 问题1).
 * 新建计划对话框据此初始化"免工序报工"开关: F006=true (默认两点), 其他工厂=false (默认逐道)。
 */
export function getReportModeDefault(factoryId: string) {
  return get<boolean>(`/${factoryId}/production-plans/report-mode-default`)
}

/**
 * 缺料预警的类型 —— 三种处境的**下一步动作完全不同**，不能共用一句话。
 *
 * 🔴 2026-08-18 新增 `NOT_IN_WORKSHOP`：原来只有「全厂不够」一种，于是
 * 「货在原料仓、生产仓一粒都没有」落不进任何一类，列表报「暂无缺料预警」，
 * 而逐道录入页四行全是 0。
 */
export type MaterialAdvisoryKind = 'FACTORY_SHORTAGE' | 'NOT_IN_WORKSHOP' | 'UNIT_UNCONVERTIBLE'

export interface MaterialAdvisoryItem {
  materialTypeId: string
  materialName: string
  requiredQuantity: number | null
  /** 全厂可用量（不限仓库）。 */
  availableQuantity: number | null
  shortageQuantity: number | null
  unit: string | null
  message: string
  /** 老后端不返回时为 undefined，按 FACTORY_SHORTAGE 理解。 */
  kind?: MaterialAdvisoryKind
  /** 生产仓可用量 —— 与 availableQuantity 同口径，只多一个仓库限定。 */
  workshopAvailableQuantity?: number | null
}

export interface ProductionPlanMaterialAdvisory {
  planId: string
  planNumber: string
  hasWarning: boolean
  message: string
  warnings: MaterialAdvisoryItem[]
}

export function getMaterialAdvisory(factoryId: string, planId: string) {
  return get<ProductionPlanMaterialAdvisory>(`/${factoryId}/production-plans/${planId}/material-advisory`)
}

export function getProductionDocumentTrace(factoryId: string, planId: string) {
  return get<ProductionDocumentTrace>(`/${factoryId}/production-plans/${planId}/document-trace`)
}

export interface ProductionSettlementStatus {
  settlementId: string
  productionPlanId: string
  planNumber: string
  status: string
  plannedQuantity: number
  actualFinishedQuantity: number | null
  actualSemiFinishedQuantity: number
  quantityUnit?: string | null
  postingStatus: string
  postingMessage?: string | null
  warehouseReceivedQuantity?: number | null
  warehouseVarianceQuantity?: number | null
  finishedGoodsBatchId?: string | null
  transitLedgerId?: string | null
  warnings?: string[]
  outputLines?: ProductionOutputLine[]
}

export interface ProductionOutputLine {
  productTypeId: string
  reportedBatchNumber: string
  reportedQuantity: number
  quantityUnit: string
  bomFamilyId?: string | null
  bomRecipeId?: string | null
  bomRecipeVersion?: number | null
  outputRole?: string | null
  costAllocationRatio?: number | null
  allocatedCost?: number | null
  unitCost?: number | null
  receivedQuantity?: number | null
  finishedGoodsBatchId?: string | null
  status?: string | null
}

export interface ProductionWarehouseReceiptRequest {
  idempotencyKey: string
  receivedQuantity?: number | null
  quantityUnit?: string | null
  varianceReason?: string | null
  responsibilitySide?: string | null
  varianceNote?: string | null
  outputLines?: Array<{
    productTypeId: string
    batchNumber: string
    receivedQuantity: number
    quantityUnit: string
  }>
}

export interface ProductionWarehouseReceiptResponse {
  settlementId: string
  productionPlanId: string
  planNumber: string
  productionReportedQuantity: number | null
  warehouseReceivedQuantity: number | null
  varianceQuantity: number | null
  toleranceQuantity: number | null
  quantityUnit: string | null
  postingStatus: string
  finishedGoodsBatchId?: string | null
  transitLedgerId?: string | null
  message?: string | null
  warnings?: string[]
  outputLines?: ProductionOutputLine[]
}

export interface ProductionTransitClearingRequest {
  clearingReason: string
  clearingNote?: string | null
}

/**
 * 查询生产结单状态。
 *
 * ⚠️ 后端对**没有结单行**的计划返回 404「该生产计划尚未结单, 不能确认入库」。
 * 那不总是错误 —— 存货生产(SAFETY_STOCK)走的是「小结」，结单真值在
 * `production_interim_settlements`，`production_settlements` 里本来就没有行。
 *
 * ⇒ 列表批量拉状态时请传 `{ _silent: true }`：那是**尽力而为的增强**，
 * 失败已经逐行接住了，再弹一个全局红条只会让人以为自己刚做的操作失败了
 * (2026-08-19 客户实际反馈: 结单成功后右上角一直报错, 换页面还报,
 *  筛「已结单」就不报 —— 因为报的是列表里另一条**过往**计划)。
 * 用户主动点开某一行时不要传，那时候报错该弹。
 */
export function getProductionSettlement(factoryId: string, planId: string, config?: object) {
  return get<ProductionSettlementStatus>(`/${factoryId}/production-plans/${planId}/settlement`, config)
}

/** 原料成本逐条回溯明细 (批次/数量/单价/金额/回溯深度)，与 OrderCostBreakdownDTO.SourceCost 同形。 */
export interface ProductionCostContribution {
  batchId?: string | null
  batchName?: string | null
  quantity?: number | null
  unit?: string | null
  unitPrice?: number | null
  cost?: number | null
  weightSharePct?: number | null
  costSharePct?: number | null
  depth?: number | null
}

export interface ProductionCostRecalculationResult {
  productionPlanId: string
  settlementId: string
  authoritativeTotalCost: number
  sharedUnitCost?: number | null
  outputLineCount: number
  finishedGoodsBatchCount: number
  reworkWipCount: number
  productionBatchCount: number
  /** 审计透明度：原料成本归集的逐项明细，供核对是否把同一个批次算了两遍。 */
  costContributions?: ProductionCostContribution[] | null
  /**
   * 客供主料成本口径 (a)（owner 裁定，2026-09-04）：本次重算里按加工口径显式记 0 的客供
   * (CUSTOMER_OWNED) 主料批次，"CUSTOMER_SUPPLIED:批次号" 形态。
   */
  customerSuppliedItems?: string[] | null
  /** 上面那份清单的人话版，可直接展示；本轮没有客供料按口径记 0 时为 null。 */
  customerSuppliedNote?: string | null
  /**
   * 辅料先估（owner 裁定，2026-09-06）：本次重算里按「BOM 配比 × 实际主料投入」估出来的
   * 辅料/调料逐条明细。金额已计入 authoritativeTotalCost，每条 basis 恒为「按配比估算」。
   */
  estimatedAuxItems?: EstimatedAuxItem[] | null
  /** 上面那份清单的人话版，可直接展示；本轮没有按配比估算的辅料时为 null。 */
  estimatedAuxNote?: string | null
}

/** 一条按 BOM 配比估算出来的辅料成本明细（后端 OrderCostBreakdownDTO.EstimatedAuxItem）。 */
export interface EstimatedAuxItem {
  materialCode?: string | null
  materialName?: string | null
  bomRecipeId?: string | null
  bomVersion?: number | null
  batchNumber?: string | null
  /** BOM 配比：g 辅料 / kg 投入主料。 */
  dosagePerKgG?: number | null
  /** 估算基数：本批实际主料投入量（kg）。 */
  rawInputKg?: number | null
  quantity?: number | null
  unit?: string | null
  unitPrice?: number | null
  amount?: number | null
  /** 恒为「按配比估算」——⛔ 不要在前端另写一份这个字面量。 */
  basis?: string | null
  collectionStatus?: string | null
  ratioSource?: string | null
  priceSource?: string | null
}

/** 重算已入库计划成本；客户端不传任何成本数字。 */
export function recalculateSettledPlanCosts(factoryId: string, planId: string) {
  return post<ProductionCostRecalculationResult>(
    `/${factoryId}/production-plans/${planId}/recalculate-settled-costs`,
  )
}

/** 本厂仓库多收规则 (纪律排查 A11, 工厂配置): BLOCK 硬拦 / WITHIN_RATE 比例内填原因 / ALWAYS_WITH_REASON 一律填原因。 */
export type OverReceiveMode = 'BLOCK' | 'WITHIN_RATE' | 'ALWAYS_WITH_REASON'

export interface OverReceiveRule {
  mode: OverReceiveMode
  /** WITHIN_RATE 下的多收比例 (小数, 0.05 = 5%) */
  rate: number
}

export function getOverReceiveRule(factoryId: string) {
  return get<OverReceiveRule>(`/${factoryId}/production-plans/discipline/over-receive-rule`)
}

export function confirmProductionWarehouseReceipt(
  factoryId: string,
  planId: string,
  data: ProductionWarehouseReceiptRequest,
) {
  return post<ProductionWarehouseReceiptResponse>(`/${factoryId}/production-plans/${planId}/warehouse-receipt`, data)
}

export function clearProductionTransitLedger(
  factoryId: string,
  planId: string,
  data: ProductionTransitClearingRequest,
) {
  return post<ProductionWarehouseReceiptResponse>(`/${factoryId}/production-plans/${planId}/transit-ledger/clear`, data)
}

/** SP2: WIP 半成品可用库存列表 (GET /wip/available) */
export interface WipInventoryItem {
  id: number
  intermediateBatchNo: string
  productTypeId: string
  producedQuantity: number
  consumedQuantity: number
  availableQuantity: number
  unit: string | null
  status: string
  accumulatedCost: number | null
  unitCost: number | null
  batchId: number | null
  createdAt: string | null
}

export function listAvailableWip(factoryId: string) {
  return get<WipInventoryItem[]>(`/${factoryId}/wip/available`)
}

/** SP2: 创建二次加工计划 (POST /processing/secondary-plan) */
export interface CreateSecondaryPlanRequest {
  wipId: number
  quantity: number
  productTypeId: string
  plannedDate?: string
}

export function createSecondaryPlan(factoryId: string, data: CreateSecondaryPlanRequest) {
  return post<Record<string, unknown>>(`/${factoryId}/processing/secondary-plan`, data)
}

/** 中转挂账对账 DTO */
export interface ProductionTransitLedgerItem {
  id: string
  factoryId: string
  settlementId: string
  productionPlanId: string
  planNumber: string
  ledgerType: string
  reportedQuantity: number
  confirmedQuantity: number
  varianceQuantity: number
  toleranceQuantity: number
  quantityUnit: string | null
  varianceReason: string
  responsibilitySide: string
  status: string
  note: string | null
  createdBy: number | null
  createdAt: string | null
  updatedAt: string | null
}

/**
 * 查询工厂全部中转挂账记录 (web-admin 对账页)
 * GET /api/mobile/{factoryId}/production-plans/transit-ledgers
 */
export function listTransitLedgers(factoryId: string, status?: string) {
  return get<ProductionTransitLedgerItem[]>(
    `/${factoryId}/production-plans/transit-ledgers`,
    status ? { params: { status } } : undefined,
  )
}

/** 生产汇总 — 批次层面的统计行 */
export interface ProductionSummaryBatch {
  batchNumber: string
  processOrder: number
  processName: string
  produced: number
  remaining: number
  status: string
  cumulativeYieldRate: number | null
}

/**
 * 生产计划阅读汇总 DTO
 * GET /api/mobile/{factoryId}/production-plans/{planId}/production-summary
 */
export interface ProductionSummaryDTO {
  planId: string
  planNumber: string
  productTypeId: string
  productName: string
  totalRawInput: number
  totalFinishedOutput: number
  /** 成品总重(kg) — 末道行录入 productWeight 的 Σ; 未录时 null */
  totalFinishedWeight: number | null
  remainingSemiFinished: number
  /** 真实总出成率(%) — weight-based; 成品重未录时 null */
  realYieldRate: number | null
  /** 成品重量未录入时的提示文字; realYieldRate 为 null 时填充 */
  yieldNote: string | null
  /** 总成本为 null 且不是脱敏时的原因(哪个批次、缺什么)。⛔ 不要把 null 画成 ¥0。 */
  costComplete?: boolean
  missingCostItems?: string[] | null
  costNote?: string | null
  totalCost: number | null
  priceMasked: boolean
  batches: ProductionSummaryBatch[]
}

/**
 * 查询生产计划阅读汇总 (总投入原料 / 产出 / 剩余半成品折回原料当量 / 真实出成率 / 成本)
 * GET /api/mobile/{factoryId}/production-plans/{planId}/production-summary
 */
export function getProductionSummary(factoryId: string, planId: string) {
  return get<ProductionSummaryDTO>(`/${factoryId}/production-plans/${planId}/production-summary`)
}

/** 生产计划基础 DTO */
export interface ProductionPlanBase {
  id: string
  planNumber: string
  status?: string
  planName?: string
  sourceType?: string
  [key: string]: unknown
}

/**
 * 小结 (存货生产 SAFETY_STOCK 计划专用): 增量入库成品 + 扣料, 计划继续挂起
 * POST /{factoryId}/production-plans/{planId}/interim-settle
 */
export function interimSettle(factoryId: string, planId: string, note?: string) {
  return post<Record<string, unknown>>(
    `/${factoryId}/production-plans/${planId}/interim-settle`,
    { note: note?.trim() || null },
  )
}

/**
 * 未开工的计划跟上新配方: 把计划重钉到当前生效的工艺修订 + BOM。
 * POST /{factoryId}/production-plans/{planId}/repin-authority
 *
 * 已开工(有 SUBMITTED 报工行, 或已被生产小结扣过料)时后端返回 409
 * PRODUCTION_PLAN_ALREADY_STARTED —— 前端不自己判开工, 免得与后端口径漂移。
 */
export function repinPlanAuthority(factoryId: string, planId: string) {
  return post<Record<string, unknown>>(`/${factoryId}/production-plans/${planId}/repin-authority`)
}

/** 撤销小结申请/审批记录。 */
export interface InterimSettleReversalRequest {
  id: string
  factoryId: string
  productionPlanId: string
  sessionSeq: number
  settlementPostedAt: string
  reason: string
  status: 'PENDING_APPROVAL' | 'EXECUTED' | 'REJECTED'
  requestedBy?: number
  requestedAt: string
  approvedBy?: number
  approvedAt?: string
  rejectReason?: string
  executedAt?: string
  affectedBatchNumbers?: string
}

/**
 * 撤销小结-申请 (存货生产 SAFETY_STOCK): 创建撤销申请 (待审批, 零库存副作用)。
 *   1天时间窗内可申请; reason 必填。执行在审批通过时进行。
 * POST /{factoryId}/production-plans/{planId}/interim-settle/reverse
 * @param reason     撤销原因 (必填)
 * @param sessionSeq 指定小结次序 (缺省 = 最近一次)
 */
export function requestReverseInterimSettle(
  factoryId: string, planId: string, reason: string, sessionSeq?: number
) {
  return post<InterimSettleReversalRequest>(
    `/${factoryId}/production-plans/${planId}/interim-settle/reverse`,
    sessionSeq != null ? { reason, sessionSeq } : { reason }
  )
}

/**
 * 撤销小结-审批通过 (STOCKTAKE_APPROVAL_ROLES): 审批 → 内联执行逆转 (下游已消耗仍 loud-fail)。
 * POST /{factoryId}/production-plans/interim-settle-reversal-requests/{requestId}/approve
 */
export function approveReversalRequest(factoryId: string, requestId: string) {
  return post<InterimSettleReversalRequest>(
    `/${factoryId}/production-plans/interim-settle-reversal-requests/${requestId}/approve`
  )
}

/**
 * 撤销小结-驳回 (STOCKTAKE_APPROVAL_ROLES): 关闭申请 (零副作用)。
 * POST /{factoryId}/production-plans/interim-settle-reversal-requests/{requestId}/reject
 */
export function rejectReversalRequest(factoryId: string, requestId: string, reason: string) {
  return post<InterimSettleReversalRequest>(
    `/${factoryId}/production-plans/interim-settle-reversal-requests/${requestId}/reject`,
    { reason }
  )
}

/**
 * 撤销小结-申请列表 (审批中心 + 审计): 工厂级, 可选 status / planId 过滤。
 * GET /{factoryId}/production-plans/interim-settle-reversal-requests
 */
export function listReversalRequests(
  factoryId: string,
  params?: { status?: 'PENDING_APPROVAL' | 'EXECUTED' | 'REJECTED'; planId?: string; page?: number; size?: number }
) {
  return get<{ content: InterimSettleReversalRequest[]; totalElements: number }>(
    `/${factoryId}/production-plans/interim-settle-reversal-requests`,
    { params }
  )
}

/**
 * 停产 (存货生产 SAFETY_STOCK 计划专用): 关闭计划, 不可再小结
 * POST /{factoryId}/production-plans/{planId}/stop-production
 */
export function stopProduction(factoryId: string, planId: string) {
  return post<Record<string, unknown>>(`/${factoryId}/production-plans/${planId}/stop-production`)
}

/** Workflow 终端成品。 */
export interface WorkflowResolutionTerminal {
  productTypeId: string
  productName: string
  unit: string
}

export interface WorkflowResolutionPreviewNode {
  id: string
  kind: 'RAW_MATERIAL' | 'PROCESS' | 'SEMI_FINISHED' | 'FINISHED_GOOD'
  label: string
  unit?: string | null
}

export interface WorkflowResolutionPreviewEdge {
  id?: string | null
  source: string
  target: string
}

/**
 * 工序图解析候选 — 覆盖所选成品集合的 workflow 及其 owner 信息。
 */
export interface WorkflowResolutionCandidate {
  workflowId: number
  definitionVersion: number
  /** 兼容旧 owner-centric DTO；新 DTO 可改用 bindingProductTypeId。 */
  ownerProductTypeId?: string
  ownerProductName?: string
  ownerProductCategory?: string
  ownerUnit?: string
  /** 计划真正绑定的兼容锚点，不代表 Workflow 类型。 */
  bindingProductTypeId?: string
  bindingProductName?: string
  /** 后端按图派生的只读类型。 */
  workflowType?: 'SINGLE_OUTPUT_PRODUCT' | 'RAW_MATERIAL_SPLIT' | 'JOINT_PRODUCTION'
  rootInputProductTypeIds?: string[]
  /** 可替代原料组折叠后的逻辑投入数量。 */
  logicalRootInputCount?: number
  /** 中间工序的拓扑顺序，用于候选主标题；Workflow 名称只作辅助。 */
  processSteps?: string[]
  /** 只读、安全裁剪后的 Cell 图，不包含公式或可编辑配置。 */
  previewNodes?: WorkflowResolutionPreviewNode[]
  previewEdges?: WorkflowResolutionPreviewEdge[]
  plannedUnit: string | null
  terminalOutputs?: WorkflowResolutionTerminal[]
  /** 兼容拟定的精简 resolve DTO。 */
  outputProductTypeIds?: string[]
  exactMatch: boolean
}

/**
 * POST /product-process-workflows/resolve-by-outputs 响应体。
 * 前端不以 owner 模式决定业务语义，而是复核候选的终端产出集合：
 * 完全匹配优先；没有完全匹配时接受覆盖所选成品的最小产出超集。
 * union 同时兼容现网旧 DTO 与拟定的新 DTO。
 */
export type WorkflowOutputResolutionMode =
  | 'SELF_WORKFLOW'
  | 'RAW_OWNED'
  | 'SINGLE_OUTPUT'
  | 'MULTI_OUTPUT'
  | 'SHARED_MULTI_OUTPUT'
  | 'NONE'

export interface WorkflowOutputResolution {
  requestedProductTypeIds: string[]
  resolutionMode: WorkflowOutputResolutionMode
  message?: string | null
  candidates: WorkflowResolutionCandidate[]
}

/**
 * 按所选「生产成品」集合解析可用的工序图 (Workflow) 候选。
 * POST /{factoryId}/product-process-workflows/resolve-by-outputs
 */
export function resolveWorkflowByOutputs(factoryId: string, productTypeIds: string[]) {
  return post<WorkflowOutputResolution>(
    `/${factoryId}/product-process-workflows/resolve-by-outputs`,
    { productTypeIds }
  )
}

/**
 * 读取计划固定的那一版工序路线预览 —— 不要求它仍是启用版本(路线被新版本替换后旧计划仍要能看)。
 * GET /{factoryId}/product-process-workflows/pinned/{workflowId}?version=..  (工艺保密守卫: 无权者 403)
 * 版本不存在/串厂/草稿 → data 为 null。
 */
export function findPinnedWorkflow(factoryId: string, workflowId: number, version: number) {
  return get<WorkflowResolutionCandidate | null>(
    `/${factoryId}/product-process-workflows/pinned/${encodeURIComponent(String(workflowId))}`
      + `?version=${encodeURIComponent(String(version))}`
  )
}

/** 配置侧反查结果里的一张图。 */
export interface WorkflowOutputDirectoryEntry {
  workflowId: number
  definitionVersion: number
  /** 这张图的**存放锚点** —— 打开它要用这个 id, 但它不代表这张图只产出它。 */
  ownerProductTypeId: string
  ownerProductName: string
  workflowType: 'SINGLE_OUTPUT_PRODUCT' | 'RAW_MATERIAL_SPLIT' | 'JOINT_PRODUCTION'
  terminalOutputs: { productTypeId: string; productName: string }[]
  /** false = 锚点不是这张图的产出之一(归属对象与产出对不上的那种图)。 */
  anchorIsTerminalOutput: boolean
}

export interface WorkflowOutputDirectory {
  finishedGoodProductTypeId: string
  workflows: WorkflowOutputDirectoryEntry[]
}

/**
 * 配置侧「按产出成品反查工艺图」——「哪些已启用的图会产出这个成品」。
 * GET /{factoryId}/product-process-workflows/producing?finishedGoodProductTypeId=...
 *
 * ⛔ 与上面的 resolveWorkflowByOutputs 是**两个入口**, 不要互相替代:
 * 那条是计划侧精确语义(勾选集合 == 终端集合, 只返最高优先层), 会把超集图丢掉;
 * 这条是配置侧包含语义, 全部返回 —— 配置界面要靠它把用户领到图上, 丢一张就是找不到。
 *
 * 查询串直接拼进 URL(并做 encodeURIComponent), 不走 axios config.params ——
 * 这个项目踩过「raw fetch 通但页面调不通」正是 config 传参写法引起的。
 */
export function findWorkflowsProducing(factoryId: string, finishedGoodProductTypeId: string) {
  return get<WorkflowOutputDirectory>(
    `/${factoryId}/product-process-workflows/producing`
      + `?finishedGoodProductTypeId=${encodeURIComponent(finishedGoodProductTypeId)}`
  )
}
