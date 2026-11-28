import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/**
 * 枚举码 → 中文展示。
 *
 * 客户 2026-07-30 (Sheet Row 6): 单据追踪抽屉里出现「未知状态（IN_PROGRESS）」。
 * 根因不是漏了一个码, 而是 `enumLabel` 的兜底会把**任何**没登记的码原样吐给用户,
 * 而 COMMON_ENUM_LABELS 当时只有 18 条。
 *
 * 📐 分层规则 (加新码前先想清楚放哪一层):
 *
 * 1. `COMMON_ENUM_LABELS` —— 只放**在所有单据里含义都一致**的码 (草稿 / 已取消 / 现金…)。
 * 2. `<DOMAIN>_STATUS_LABELS` —— 同一个码在不同单据里含义不同的, 必须分域放。
 *    实例: `FINANCE_APPROVED` 销售单是「财务已批准」采购单是「财务已审核」;
 *          `REJECTED` 采购收货是「已退回」别处是「已驳回」。
 *    塞进全局表就必然有一半场景显示错的中文 —— 那比显示英文码更糟 (用户不会怀疑它)。
 * 3. `ROLE_LABELS` —— 角色码 (小写下划线), 与状态码 (大写下划线) 不可能撞, 所以能同链兜底。
 *
 * 🔴 ROLE_LABELS 是**角色中文的单一来源**。此前仓库里有 4 份互相矛盾的角色表
 * (`warehouse_worker` 被写成「仓库工人」/「仓库员」/「仓管员」三种)。本表采用
 * `approval-workflow-editor/lib/approvalDirectory.ts` 的措辞并由它反向引用, 所以那边
 * 渲染不变。剩下 `hr/employees/list.vue` / `system/employees/BadgeGenerator.vue` /
 * `error/mobile-only.vue` 仍各持一份, 收敛它们会改动客户已习惯的文案, 留待单独确认。
 *
 * 取值来源均为**实测**而非推断: Java 枚举的 displayName (措辞直接沿用), String 型状态
 * 则取自后端 setter 全量 grep + prod 实际分布。`EnumDisplayCoverage` 测试对着 Java 源
 * 文件断言覆盖, 后端加枚举值忘了补中文会红。
 */

/** 在任何单据里含义都一致的码。含义随单据变化的**不要**放这里, 放分域表。 */
export const COMMON_ENUM_LABELS: Record<string, string> = {
  get PENDING() { return t('common.enum_display.common_enum_labels.pending_999a459c3f3f'); },
  get FINANCE_APPROVED() { return t('common.enum_display.common_enum_labels.finance_approved_0aba1d6ad324'); },
  get DRAFT() { return t('common.enum_display.common_enum_labels.draft_2a2fd29bd27a'); },
  get COMPLETED() { return t('common.enum_display.common_enum_labels.completed_f28461bb49c8'); },
  get CONFIRMED() { return t('common.enum_display.common_enum_labels.confirmed_d56a511f498f'); },
  get CANCELLED() { return t('common.enum_display.common_enum_labels.cancelled_a37778f17c5f'); },
  get BANK_TRANSFER() { return t('common.enum_display.common_enum_labels.bank_transfer_597b930d5c89'); },
  get CASH() { return t('common.enum_display.common_enum_labels.cash_118f18e68405'); },
  get WECHAT() { return t('common.enum_display.common_enum_labels.wechat_81b430b69643'); },
  get ALIPAY() { return t('common.enum_display.common_enum_labels.alipay_276a8bc45803'); },
  get CHECK() { return t('common.enum_display.common_enum_labels.check_5bc99e270d61'); },
  get CREDIT() { return t('common.enum_display.common_enum_labels.credit_ad69e8e7dcfb'); },
  POS: 'POS',
  get OTHER() { return t('common.enum_display.common_enum_labels.other_d2909f1647e7'); },
  get PURCHASE_ORDER() { return t('common.enum_display.common_enum_labels.purchase_order_f000dd828332'); },
  get SALES_ORDER() { return t('common.enum_display.common_enum_labels.sales_order_68bd4b5a1bf2'); },
  // ↓ 2026-07-30 补: 以下码在各单据含义一致, 之前全部会渲染成「未知状态（…）」
  get CLOSED() { return t('common.enum_display.common_enum_labels.closed_6744b4c6a9aa'); },
  get SUBMITTED() { return t('common.enum_display.common_enum_labels.submitted_bc37a6110a07'); },
  get APPROVED() { return t('common.enum_display.common_enum_labels.approved_180fcc4a4eec'); },
  get REJECTED() { return t('common.enum_display.common_enum_labels.rejected_4dbcdec8693b'); },
  get PENDING_FINANCE_REVIEW() { return t('common.enum_display.common_enum_labels.pending_finance_review_dd0153cf1ef0'); },
  get FINANCE_REJECTED() { return t('common.enum_display.common_enum_labels.finance_rejected_1479ee51f040'); },
  get WORKFLOW_RUNNING() { return t('common.enum_display.common_enum_labels.workflow_running_0064d55f958f'); },
  get IN_PROGRESS() { return t('common.enum_display.common_enum_labels.in_progress_dc9591e56d50'); },
  get PROCESSING() { return t('common.enum_display.common_enum_labels.processing_694b71bc8013'); },
  get PAUSED() { return t('common.enum_display.common_enum_labels.paused_eb0c326b60ae'); },
  get PLANNED() { return t('common.enum_display.common_enum_labels.planned_26e515a6709d'); },
  get PLANNING() { return t('common.enum_display.common_enum_labels.planning_26e515a6709d'); },
};

/** 角色码 → 中文。**角色中文的单一来源**, 见文件头注释。 */
export const ROLE_LABELS: Record<string, string> = {
  get platform_admin() { return t('common.enum_display.role_labels.platform_admin_56891d009efa'); },
  get factory_super_admin() { return t('common.enum_display.role_labels.factory_super_admin_c90d7b955316'); },
  get factory_admin() { return t('common.enum_display.role_labels.factory_admin_6d7d51f512d9'); },
  get permission_admin() { return t('common.enum_display.role_labels.permission_admin_6e85b6bc2b7d'); },
  get department_admin() { return t('common.enum_display.role_labels.department_admin_bdffb051b152'); },
  get procurement_manager() { return t('common.enum_display.role_labels.procurement_manager_ef69dae34687'); },
  get sales_manager() { return t('common.enum_display.role_labels.sales_manager_500abe7ee9f8'); },
  get operations_coordinator() { return t('common.enum_display.role_labels.operations_coordinator_9bedabc578d5'); },
  get production_manager() { return t('common.enum_display.role_labels.production_manager_be50a81d1baa'); },
  get production_clerk() { return t('common.enum_display.role_labels.production_clerk_9c058d5ebd37'); },
  get dispatcher() { return t('common.enum_display.role_labels.dispatcher_eb1077ab9b76'); },
  get workshop_supervisor() { return t('common.enum_display.role_labels.workshop_supervisor_9ae9ae36c44d'); },
  get quality_manager() { return t('common.enum_display.role_labels.quality_manager_daa66e0aec89'); },
  get quality_inspector() { return t('common.enum_display.role_labels.quality_inspector_648ae1b65ca6'); },
  get quality_controller() { return t('common.enum_display.role_labels.quality_controller_51e5ebd54900'); },
  get warehouse_manager() { return t('common.enum_display.role_labels.warehouse_manager_9c9361ec2898'); },
  get warehouse_worker() { return t('common.enum_display.role_labels.warehouse_worker_bf05fbabc20e'); },
  get finance_manager() { return t('common.enum_display.role_labels.finance_manager_43b2ab1f43c8'); },
  get cashier() { return t('common.enum_display.role_labels.cashier_6657e4faf933'); },
  get hr_admin() { return t('common.enum_display.role_labels.hr_admin_a4d2b1c95893'); },
  get equipment_admin() { return t('common.enum_display.role_labels.equipment_admin_c56c6fba3180'); },
  // 🔴 2026-09-01 owner 裁定改名: 「出成率录入员」→「报工操作员」。
  //
  // 本表其余措辞刻意与 Java 枚举的 displayName 不同(采用 approvalDirectory 那一套,
  // 见文件头) —— `factory_super_admin` 这边是「工厂总管理员」而枚举是「工厂总监」,
  // `warehouse_worker` 是「仓管员」而枚举是「仓库员」。那些是**措辞**差异, 保留。
  //
  // 这一条不是措辞差异, 是**名字指错了事**: 枚举职责写着「报工写入: 产量/工时/工序报告」,
  // 与「出成率」无关; LIUSHANMEN 挂这个角色的 9 个账号也叫 baogong00X(报工)。
  // 缺陷 2 修完之后这些账号第一次在列表里显示中文, 显示一个指错事的中文比显示英文码
  // 更糟 —— 用户不会怀疑它。⇒ 与枚举对齐。
  get yield_operator() { return t('common.enum_display.role_labels.yield_operator_29b73f612dc0'); },
  get restaurant_manager() { return t('common.enum_display.role_labels.restaurant_manager_6286868d9f24'); },
  get restaurant_owner() { return t('common.enum_display.role_labels.restaurant_owner_1a9e480ffe45'); },
  get restaurant_chef() { return t('common.enum_display.role_labels.restaurant_chef_ceb054bc25f0'); },
  get restaurant_purchaser() { return t('common.enum_display.role_labels.restaurant_purchaser_0ab51a02e986'); },
  get team_leader() { return t('common.enum_display.role_labels.team_leader_264e9ecb105b'); },
  get group_leader() { return t('common.enum_display.role_labels.group_leader_c182421398c0'); },
  get operator() { return t('common.enum_display.role_labels.operator_454ed9f387d4'); },
  get viewer() { return t('common.enum_display.role_labels.viewer_961b2e74d046'); },
  get unactivated() { return t('common.enum_display.role_labels.unactivated_fdc1183b6810'); },
};

// ─── 分域状态表 (措辞沿用后端枚举的 displayName) ────────────────────────────

/** `SalesOrderStatus` */
export const SALES_ORDER_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.sales_order_status_labels.draft_2a2fd29bd27a'); },
  get CONFIRMED() { return t('common.enum_display.sales_order_status_labels.confirmed_d56a511f498f'); },
  get PENDING_FINANCE_REVIEW() { return t('common.enum_display.sales_order_status_labels.pending_finance_review_dd0153cf1ef0'); },
  get FINANCE_APPROVED() { return t('common.enum_display.sales_order_status_labels.finance_approved_32325c625418'); },
  get FINANCE_REJECTED() { return t('common.enum_display.sales_order_status_labels.finance_rejected_1479ee51f040'); },
  get PROCESSING() { return t('common.enum_display.sales_order_status_labels.processing_694b71bc8013'); },
  get PARTIAL_DELIVERED() { return t('common.enum_display.sales_order_status_labels.partial_delivered_ec28c4c8704a'); },
  get COMPLETED() { return t('common.enum_display.sales_order_status_labels.completed_f28461bb49c8'); },
  get CANCELLED() { return t('common.enum_display.sales_order_status_labels.cancelled_a37778f17c5f'); },
  // T-SHORT-SHIP (2026-09-04): 与后端 SalesOrderStatus.SHORT_CLOSED.getDisplayName() 同文案。
  get SHORT_CLOSED() { return t('common.enum_display.sales_order_status_labels.short_closed_458b3d69003c'); },
};

/** `PurchaseOrderStatus` */
export const PURCHASE_ORDER_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.purchase_order_status_labels.draft_2a2fd29bd27a'); },
  get SUBMITTED() { return t('common.enum_display.purchase_order_status_labels.submitted_bc37a6110a07'); },
  get WORKFLOW_RUNNING() { return t('common.enum_display.purchase_order_status_labels.workflow_running_0064d55f958f'); },
  get APPROVED() { return t('common.enum_display.purchase_order_status_labels.approved_180fcc4a4eec'); },
  get PENDING_FINANCE_REVIEW() { return t('common.enum_display.purchase_order_status_labels.pending_finance_review_dd0153cf1ef0'); },
  get FINANCE_APPROVED() { return t('common.enum_display.purchase_order_status_labels.finance_approved_0aba1d6ad324'); },
  get FINANCE_REJECTED() { return t('common.enum_display.purchase_order_status_labels.finance_rejected_18891a986f6a'); },
  get PARTIAL_RECEIVED() { return t('common.enum_display.purchase_order_status_labels.partial_received_d4feda5df199'); },
  get COMPLETED() { return t('common.enum_display.purchase_order_status_labels.completed_f28461bb49c8'); },
  get CANCELLED() { return t('common.enum_display.purchase_order_status_labels.cancelled_a37778f17c5f'); },
  get CLOSED() { return t('common.enum_display.purchase_order_status_labels.closed_6744b4c6a9aa'); },
};

/** `PurchaseReceiveStatus` —— 注意 REJECTED 在收货语境是「已退回」不是「已驳回」。 */
export const PURCHASE_RECEIVE_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.purchase_receive_status_labels.draft_2a2fd29bd27a'); },
  get PENDING_QC() { return t('common.enum_display.purchase_receive_status_labels.pending_qc_15fef04b7d3b'); },
  get CONFIRMED() { return t('common.enum_display.purchase_receive_status_labels.confirmed_d56a511f498f'); },
  get REJECTED() { return t('common.enum_display.purchase_receive_status_labels.rejected_2e46e85c142b'); },
  // M-15 (2026-08-20): 后端为「分批收货」加了作废草稿的能力, 新增了这个枚举值。
  // ⚠️ 措辞取自 Java 枚举自己的注释 —— 它明确写着与 REJECTED 是两件事:
  //   CANCELLED = 仓储主动作废、**从未生成入库批次**;
  //   REJECTED  = 质检不合格**退回供应商**。
  // ⛔ 不要为了看起来一致而把两者写成同一个词。
  get CANCELLED() { return t('common.enum_display.purchase_receive_status_labels.cancelled_59d5d9ae7440'); },
};

/** `FactoryMaterialRequisition.Status` (措辞取自该枚举的行内注释) */
export const MATERIAL_REQUISITION_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.material_requisition_status_labels.draft_2a2fd29bd27a'); },
  get PENDING() { return t('common.enum_display.material_requisition_status_labels.pending_19c935b59e39'); },
  get PICKING() { return t('common.enum_display.material_requisition_status_labels.picking_10728add2f1c'); },
  get TRANSFERRED() { return t('common.enum_display.material_requisition_status_labels.transferred_6a1dfa028f91'); },
  get ISSUED() { return t('common.enum_display.material_requisition_status_labels.issued_ce5b2e0c1dad'); },
  get IN_USE() { return t('common.enum_display.material_requisition_status_labels.in_use_efc42eb363bc'); },
  get CLOSED() { return t('common.enum_display.material_requisition_status_labels.closed_c78785896ca5'); },
  get CANCELLED() { return t('common.enum_display.material_requisition_status_labels.cancelled_a37778f17c5f'); },
};

/** `ProductionBatchStatus` —— IN_PROGRESS 在生产批次语境是「生产中」(客户撞到的就是这个)。 */
export const PRODUCTION_BATCH_STATUS_LABELS: Record<string, string> = {
  get PLANNED() { return t('common.enum_display.production_batch_status_labels.planned_26e515a6709d'); },
  get PLANNING() { return t('common.enum_display.production_batch_status_labels.planning_26e515a6709d'); },
  get IN_PROGRESS() { return t('common.enum_display.production_batch_status_labels.in_progress_efc42eb363bc'); },
  get PRODUCING() { return t('common.enum_display.production_batch_status_labels.producing_efc42eb363bc'); },
  get PAUSED() { return t('common.enum_display.production_batch_status_labels.paused_eb0c326b60ae'); },
  get COMPLETED() { return t('common.enum_display.production_batch_status_labels.completed_f28461bb49c8'); },
  get CANCELLED() { return t('common.enum_display.production_batch_status_labels.cancelled_a37778f17c5f'); },
};

/** `SalesDeliveryStatus` (母子发运单 11 态) */
export const SALES_DELIVERY_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.sales_delivery_status_labels.draft_2a2fd29bd27a'); },
  get PENDING_WAREHOUSE_CONFIRM() { return t('common.enum_display.sales_delivery_status_labels.pending_warehouse_confirm_615e48a3af76'); },
  get PICKED() { return t('common.enum_display.sales_delivery_status_labels.picked_0413ce18df13'); },
  get PENDING_SPLIT() { return t('common.enum_display.sales_delivery_status_labels.pending_split_acf2def8421d'); },
  get PARTIALLY_SCHEDULED() { return t('common.enum_display.sales_delivery_status_labels.partially_scheduled_c53216b4434b'); },
  get FULLY_SCHEDULED() { return t('common.enum_display.sales_delivery_status_labels.fully_scheduled_414f69b0d1f0'); },
  get PARTIALLY_SHIPPED() { return t('common.enum_display.sales_delivery_status_labels.partially_shipped_590dd135701c'); },
  get SHIPPED() { return t('common.enum_display.sales_delivery_status_labels.shipped_717318052793'); },
  get DELIVERED() { return t('common.enum_display.sales_delivery_status_labels.delivered_ce5b2e0c1dad'); },
  get CANCELLED() { return t('common.enum_display.sales_delivery_status_labels.cancelled_a37778f17c5f'); },
  get RETURNED() { return t('common.enum_display.sales_delivery_status_labels.returned_2e46e85c142b'); },
};

/**
 * `ProductionSettlement.postingStatus` —— String 列不是枚举, 取值来自后端
 * `setPostingStatus("…")` 全量 grep + 实体默认值。
 */
export const PRODUCTION_SETTLEMENT_POSTING_STATUS_LABELS: Record<string, string> = {
  get PENDING_POSTING() { return t('common.enum_display.production_settlement_posting_status_labels.pending_posting_173dcc8b78e3'); },
  get PENDING_CLEARING() { return t('common.enum_display.production_settlement_posting_status_labels.pending_clearing_d39f90060354'); },
  get PENDING_WAREHOUSE_RECEIPT() { return t('common.enum_display.production_settlement_posting_status_labels.pending_warehouse_receipt_ac75010df6e9'); },
  get POSTED() { return t('common.enum_display.production_settlement_posting_status_labels.posted_7c20c090133d'); },
  get POSTED_WITH_TOLERANCE() { return t('common.enum_display.production_settlement_posting_status_labels.posted_with_tolerance_7d63f1462a07'); },
};

/** `FinishedGoodsBatch.status` —— 同为 String 列, 取值来自后端 setter grep。 */
export const FINISHED_GOODS_BATCH_STATUS_LABELS: Record<string, string> = {
  get AVAILABLE() { return t('common.enum_display.finished_goods_batch_status_labels.available_4d99c976beb8'); },
  get DEFECTIVE() { return t('common.enum_display.finished_goods_batch_status_labels.defective_cdfad7941f8e'); },
  get DEPLETED() { return t('common.enum_display.finished_goods_batch_status_labels.depleted_ab7e26edb099'); },
  // 缺口 11 质检放行: 需检产品入库先待检, 放行后才可分配/发货
  get PENDING_INSPECTION() { return t('common.enum_display.finished_goods_batch_status_labels.pending_inspection_ffddff266823'); },
};

/**
 * `MaterialBatchStatus` (原材料批次 12 态)。
 *
 * 2026-08-20: 客户在「入库任务与批次」列表里看到状态显示成 `INSPECTING` ——
 * 那个页面自带一份只有 4 个码 (AVAILABLE/RESERVED/DEPLETED/EXPIRED) 的私有表,
 * 剩下 8 个码原样吐英文。中文取后端枚举的 displayName, 一字不改。
 */
export const MATERIAL_BATCH_STATUS_LABELS: Record<string, string> = {
  get IN_STOCK() { return t('common.enum_display.material_batch_status_labels.in_stock_2692d668ee7d'); },
  get AVAILABLE() { return t('common.enum_display.material_batch_status_labels.available_4d99c976beb8'); },
  get FRESH() { return t('common.enum_display.material_batch_status_labels.fresh_415e6c67db57'); },
  get FROZEN() { return t('common.enum_display.material_batch_status_labels.frozen_21c08a0c561f'); },
  get DEPLETED() { return t('common.enum_display.material_batch_status_labels.depleted_ab7e26edb099'); },
  get USED_UP() { return t('common.enum_display.material_batch_status_labels.used_up_4db0a6fd5841'); },
  get EXPIRED() { return t('common.enum_display.material_batch_status_labels.expired_2fe0e3339ac4'); },
  get INSPECTING() { return t('common.enum_display.material_batch_status_labels.inspecting_f6790d80c1b7'); },
  get SCRAPPED() { return t('common.enum_display.material_batch_status_labels.scrapped_59558db0c090'); },
  get RESERVED() { return t('common.enum_display.material_batch_status_labels.reserved_ba9967830605'); },
  get PRODUCING_RESERVED() { return t('common.enum_display.material_batch_status_labels.producing_reserved_e997c584f5b8'); },
  get DEFECTIVE() { return t('common.enum_display.material_batch_status_labels.defective_cdfad7941f8e'); },
};

/** `ProductionPlanStatus` —— 注意 PREPARED 在生产计划语境是「草稿」不是「已准备」。 */
export const PRODUCTION_PLAN_STATUS_LABELS: Record<string, string> = {
  get PLANNED() { return t('common.enum_display.production_plan_status_labels.planned_c543d8e1dd10'); },
  get PREPARED() { return t('common.enum_display.production_plan_status_labels.prepared_2a2fd29bd27a'); },
  get PENDING() { return t('common.enum_display.production_plan_status_labels.pending_999a459c3f3f'); },
  get IN_PROGRESS() { return t('common.enum_display.production_plan_status_labels.in_progress_dc9591e56d50'); },
  get COMPLETED() { return t('common.enum_display.production_plan_status_labels.completed_f28461bb49c8'); },
  get CANCELLED() { return t('common.enum_display.production_plan_status_labels.cancelled_a37778f17c5f'); },
  get PAUSED() { return t('common.enum_display.production_plan_status_labels.paused_8d12fc0d4eb2'); },
  get PENDING_APPROVAL() { return t('common.enum_display.production_plan_status_labels.pending_approval_dcb49342a5e5'); },
};

/** `TransferStatus` —— 调拨语境下 REJECTED 是「已驳回」(申请被拒), RECEIVED 是「已签收」。 */
export const INTERNAL_TRANSFER_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.internal_transfer_status_labels.draft_2a2fd29bd27a'); },
  get REQUESTED() { return t('common.enum_display.internal_transfer_status_labels.requested_7f975936fe24'); },
  get APPROVED() { return t('common.enum_display.internal_transfer_status_labels.approved_180fcc4a4eec'); },
  get REJECTED() { return t('common.enum_display.internal_transfer_status_labels.rejected_4dbcdec8693b'); },
  get SHIPPED() { return t('common.enum_display.internal_transfer_status_labels.shipped_717318052793'); },
  get RECEIVED() { return t('common.enum_display.internal_transfer_status_labels.received_ce5b2e0c1dad'); },
  get CONFIRMED() { return t('common.enum_display.internal_transfer_status_labels.confirmed_d56a511f498f'); },
  get CANCELLED() { return t('common.enum_display.internal_transfer_status_labels.cancelled_a37778f17c5f'); },
  get REVERSED() { return t('common.enum_display.internal_transfer_status_labels.reversed_f143956327c2'); },
};

/**
 * `TransferDiffRecord.status` —— String 列不是枚举, 取值来自后端
 * `TransferDiffServiceImpl.setStatus("…")` 全量 grep + 实体默认值。
 */
export const TRANSFER_DIFF_STATUS_LABELS: Record<string, string> = {
  get PENDING() { return t('common.enum_display.transfer_diff_status_labels.pending_999a459c3f3f'); },
  get RESOLVED() { return t('common.enum_display.transfer_diff_status_labels.resolved_59f6c8369293'); },
};

/**
 * `PurchaseInvoice.reconcileStatus` —— String 列, 取值来自实体注释 + 后端 setter grep。
 * 注意这是**对账**状态不是审批状态, PENDING 是「待对账」不是「待处理」。
 */
export const PURCHASE_INVOICE_RECONCILE_STATUS_LABELS: Record<string, string> = {
  get PENDING() { return t('common.enum_display.purchase_invoice_reconcile_status_labels.pending_c41b73d49d27'); },
  get MATCHED() { return t('common.enum_display.purchase_invoice_reconcile_status_labels.matched_d40fd3e78913'); },
  get MISMATCHED() { return t('common.enum_display.purchase_invoice_reconcile_status_labels.mismatched_2be0ba2502fd'); },
};

/** `PaymentRequestStatus` —— PENDING 在付款申请语境是「待财务初审」。 */
export const PAYMENT_REQUEST_STATUS_LABELS: Record<string, string> = {
  get PENDING() { return t('common.enum_display.payment_request_status_labels.pending_b1b590c59a3b'); },
  get FINANCE_REVIEW() { return t('common.enum_display.payment_request_status_labels.finance_review_43f7b35f5b99'); },
  get APPROVED() { return t('common.enum_display.payment_request_status_labels.approved_1ad42e312329'); },
  get PAID() { return t('common.enum_display.payment_request_status_labels.paid_73dd345ef1c8'); },
  get REJECTED() { return t('common.enum_display.payment_request_status_labels.rejected_f098218a3032'); },
  get CANCELLED() { return t('common.enum_display.payment_request_status_labels.cancelled_0462a8aa7036'); },
};

/**
 * `ApprovalWorkflowInstance.InstanceStatus` (嵌套 enum, 不是独立文件)。
 *
 * owner 2026-08-20: 采购订单详情页「OA 状态」显示成「未知状态（RUNNING）」——
 * 这个码此前一张表都没登记过。措辞取自该枚举自己的 javadoc 状态机说明:
 *   RUNNING = 至少 1 个节点 active 等待人工/超时; CANCELLED = 业务发起方主动 cancel;
 *   TIMEOUT = 自动 escalate 多次失败后的终态。
 *
 * ⛔ 不要把 RUNNING 塞进 COMMON_ENUM_LABELS —— 它在审批语境是「审批中」, 在生产/任务
 * 语境会是「运行中」, 压进全局表就必然有一半场景显示错的中文。
 */
export const APPROVAL_INSTANCE_STATUS_LABELS: Record<string, string> = {
  get RUNNING() { return t('common.enum_display.approval_instance_status_labels.running_0064d55f958f'); },
  get APPROVED() { return t('common.enum_display.approval_instance_status_labels.approved_642cfa74e9d8'); },
  get REJECTED() { return t('common.enum_display.approval_instance_status_labels.rejected_4dbcdec8693b'); },
  get CANCELLED() { return t('common.enum_display.approval_instance_status_labels.cancelled_fef96e34f77b'); },
  get TIMEOUT() { return t('common.enum_display.approval_instance_status_labels.timeout_667e0329433c'); },
};

/**
 * `PurchaseInvoiceStatus` —— 挂在 `PurchaseOrder.invoiceStatus` 上的**收票**进度。
 *
 * ⚠️ 与上面的 `PURCHASE_INVOICE_RECONCILE_STATUS_LABELS` 是两件事, 别混:
 *   本表   = 采购订单收没收到票 (purchase_orders.purchase_invoice_status);
 *   那一张 = 某张发票对没对上账 (purchase_invoices.reconcile_status)。
 * owner 2026-08-20 撞到的「未知状态（NOT_RECEIVED）」是本表这一路。
 */
export const PURCHASE_ORDER_INVOICE_STATUS_LABELS: Record<string, string> = {
  get NOT_RECEIVED() { return t('common.enum_display.purchase_order_invoice_status_labels.not_received_4aa954369e4b'); },
  get RECEIVED() { return t('common.enum_display.purchase_order_invoice_status_labels.received_d3ee341a26ac'); },
  get RECONCILED() { return t('common.enum_display.purchase_order_invoice_status_labels.reconciled_bcf39bd5f39d'); },
};

/**
 * `SettlementType` —— 措辞逐字取自该枚举的 displayName。
 *
 * 2026-08-20 收编: 这张表原来以行内字面量的形式写死在采购订单详情页的 template 里,
 * 属于「同一个东西有两份」—— 后端加第 7 个结算方式时那份不会跟着变, 且没有任何闸
 * 会红。收进本文件后由 EnumDisplayCoverage 对着 Java 源文件钉住。
 */
export const SETTLEMENT_TYPE_LABELS: Record<string, string> = {
  get PREPAID() { return t('common.enum_display.settlement_type_labels.prepaid_7d408814c09e'); },
  get CREDIT_FIRST() { return t('common.enum_display.settlement_type_labels.credit_first_00ec98b6f366'); },
  get NO_INVOICE() { return t('common.enum_display.settlement_type_labels.no_invoice_f2bd678ab386'); },
  get MONTHLY() { return t('common.enum_display.settlement_type_labels.monthly_a9c723716612'); },
  get CREDIT_PERIOD() { return t('common.enum_display.settlement_type_labels.credit_period_09b3b6651f3c'); },
  get IMMEDIATE() { return t('common.enum_display.settlement_type_labels.immediate_53bb7e4df73d'); },
};

/** `ReturnOrderStatus` —— FINANCE_APPROVED 在退货语境是「财务已审」。 */
export const RETURN_ORDER_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.return_order_status_labels.draft_2a2fd29bd27a'); },
  get SUBMITTED() { return t('common.enum_display.return_order_status_labels.submitted_bc37a6110a07'); },
  get APPROVED() { return t('common.enum_display.return_order_status_labels.approved_180fcc4a4eec'); },
  get FINANCE_APPROVED() { return t('common.enum_display.return_order_status_labels.finance_approved_f16c1a6e1a4d'); },
  get REJECTED() { return t('common.enum_display.return_order_status_labels.rejected_4dbcdec8693b'); },
  get PROCESSING() { return t('common.enum_display.return_order_status_labels.processing_694b71bc8013'); },
  get COMPLETED() { return t('common.enum_display.return_order_status_labels.completed_f28461bb49c8'); },
};

/** `InvoiceStatus` (backend/.../enums/InvoiceStatus.java) —— 措辞与财务开票列表一致。 */
export const INVOICE_STATUS_LABELS: Record<string, string> = {
  get REQUESTED() { return t('common.enum_display.invoice_status_labels.requested_7bf25421c6df'); },
  get APPROVED() { return t('common.enum_display.invoice_status_labels.approved_c0545d486e42'); },
  get ISSUED() { return t('common.enum_display.invoice_status_labels.issued_98fe6f484fd3'); },
  get REJECTED() { return t('common.enum_display.invoice_status_labels.rejected_4dbcdec8693b'); },
  get CANCELLED() { return t('common.enum_display.invoice_status_labels.cancelled_a37778f17c5f'); },
};

/** `InvoiceType` displayName (InvoiceType.java)。 */
export const INVOICE_TYPE_LABELS: Record<string, string> = {
  get NORMAL() { return t('common.enum_display.invoice_type_labels.normal_55b8f1271a9e'); },
  get SPECIAL() { return t('common.enum_display.invoice_type_labels.special_fa948e7f7c6e'); },
  get DIGITAL() { return t('common.enum_display.invoice_type_labels.digital_27f6b5e6dbbb'); },
  get RECEIPT() { return t('common.enum_display.invoice_type_labels.receipt_f1bd7f7711b0'); },
  get NONE() { return t('common.enum_display.invoice_type_labels.none_b424784cb9bd'); },
  get OTHER() { return t('common.enum_display.invoice_type_labels.other_d2909f1647e7'); },
};

/** `PaymentRecordStatus` (收款单)。 */
export const PAYMENT_RECORD_STATUS_LABELS: Record<string, string> = {
  get PENDING() { return t('common.enum_display.payment_record_status_labels.pending_ccf9206892f8'); },
  get VERIFIED() { return t('common.enum_display.payment_record_status_labels.verified_173e9809e175'); },
  get REJECTED() { return t('common.enum_display.payment_record_status_labels.rejected_4dbcdec8693b'); },
};

/** 销售报价单状态 (sales/quotes/list.vue 同款, 另含后端会写入的 QUOTED)。 */
export const QUOTE_STATUS_LABELS: Record<string, string> = {
  get DRAFT() { return t('common.enum_display.quote_status_labels.draft_2a2fd29bd27a'); },
  get PENDING_QUOTE() { return t('common.enum_display.quote_status_labels.pending_quote_9927c187e624'); },
  get QUOTED() { return t('common.enum_display.quote_status_labels.quoted_5f7d1282b85a'); },
  get PENDING_APPROVAL() { return t('common.enum_display.quote_status_labels.pending_approval_dcb49342a5e5'); },
  get APPROVED() { return t('common.enum_display.quote_status_labels.approved_b42cb548c1d4'); },
  get REJECTED() { return t('common.enum_display.quote_status_labels.rejected_4dbcdec8693b'); },
  get EXPIRED() { return t('common.enum_display.quote_status_labels.expired_2fe0e3339ac4'); },
};

/**
 * 单据追踪抽屉: documentType → 该单据的状态表。
 *
 * 抽屉本来就知道自己在渲染哪种单据, 所以能精确选表, 不必忍受全局表的同码歧义。
 * key 与后端 `ProductionDocumentTraceService.document(type, …)` 与
 * `BusinessDocumentTraceService.document(type, …)` 传入的字面量一一对应。
 */
export const TRACE_STATUS_LABELS_BY_DOCUMENT_TYPE: Record<string, Record<string, string>> = {
  SALES_ORDER: SALES_ORDER_STATUS_LABELS,
  PURCHASE_ORDER: PURCHASE_ORDER_STATUS_LABELS,
  PURCHASE_RECEIPT: PURCHASE_RECEIVE_STATUS_LABELS,
  MATERIAL_REQUISITION: MATERIAL_REQUISITION_STATUS_LABELS,
  PRODUCTION_PLAN: PRODUCTION_PLAN_STATUS_LABELS,
  PRODUCTION_BATCH: PRODUCTION_BATCH_STATUS_LABELS,
  PRODUCTION_SETTLEMENT: PRODUCTION_SETTLEMENT_POSTING_STATUS_LABELS,
  FINISHED_GOODS_BATCH: FINISHED_GOODS_BATCH_STATUS_LABELS,
  SALES_DELIVERY: SALES_DELIVERY_STATUS_LABELS,
  SALES_RETURN: RETURN_ORDER_STATUS_LABELS,
  PURCHASE_RETURN: RETURN_ORDER_STATUS_LABELS,
  PURCHASE_INVOICE: PURCHASE_INVOICE_RECONCILE_STATUS_LABELS,
  PAYMENT_REQUEST: PAYMENT_REQUEST_STATUS_LABELS,
  INTERNAL_TRANSFER: INTERNAL_TRANSFER_STATUS_LABELS,
  TRANSFER_DIFF: TRANSFER_DIFF_STATUS_LABELS,
};

/** 按单据类型取状态中文; 未知单据类型退回全局表 (不臆造)。 */
export function traceStatusLabel(
  documentType: unknown,
  status: unknown,
  empty = '—',
): string {
  const type = String(documentType ?? '').trim();
  return enumLabel(status, TRACE_STATUS_LABELS_BY_DOCUMENT_TYPE[type] ?? {}, empty);
}

export function enumLabel(
  code: unknown,
  localLabels: Record<string, string> = {},
  empty = '—',
): string {
  const normalized = String(code ?? '').trim();
  if (!normalized) return empty;
  return localLabels[normalized]
    || COMMON_ENUM_LABELS[normalized]
    || ROLE_LABELS[normalized]
    || t('common.enum_display.unknown_c9a180cc4af1', { code: normalized });
}

/** 财务交易流水类型 (finance/costs 交易记录) —— 之前写在页面里, 抽到这里与其它枚举同源。 */
export const FINANCE_TRANSACTION_TYPE_LABELS: Record<string, string> = {
  get RECEIVABLE() { return t('common.enum_display.finance_transaction_type_labels.receivable_752b4e302272'); },
  get AR_INVOICE() { return t('common.enum_display.finance_transaction_type_labels.ar_invoice_58c79011a2b0'); },
  get AR_PAYMENT() { return t('common.enum_display.finance_transaction_type_labels.ar_payment_9ce94cebbd30'); },
  get AR_ADJUSTMENT() { return t('common.enum_display.finance_transaction_type_labels.ar_adjustment_1e4860484d50'); },
  get AP_ADJUSTMENT() { return t('common.enum_display.finance_transaction_type_labels.ap_adjustment_a89db2a64009'); },
  get AR_CREDIT_NOTE() { return t('common.enum_display.finance_transaction_type_labels.ar_credit_note_86c2d1a68fa9'); },
  get AP_CREDIT_NOTE() { return t('common.enum_display.finance_transaction_type_labels.ap_credit_note_f210d83db8f0'); },
  get AR_REFUND() { return t('common.enum_display.finance_transaction_type_labels.ar_refund_970a22e65416'); },
  get PAYABLE() { return t('common.enum_display.finance_transaction_type_labels.payable_1f41ee226f8d'); },
  get AP_INVOICE() { return t('common.enum_display.finance_transaction_type_labels.ap_invoice_eaf8eacaa061'); },
  get AP_PAYMENT() { return t('common.enum_display.finance_transaction_type_labels.ap_payment_70d0eb1e3e03'); },
  get ADJUSTMENT() { return t('common.enum_display.finance_transaction_type_labels.adjustment_a5cc5409e2fc'); },
};

/**
 * 盘点过账生成的凭证类型 (prod 凭证列表实测出现 INVENTORY_STOCKTAKE; api/voucher.ts 的 VoucherType 联合
 * 里没有它们, 不能直接并进 VOUCHER_TYPE_LABEL —— 凭证模板编辑器拿那张表当可选类型下拉)。
 */
export const VOUCHER_STOCKTAKE_TYPE_LABELS: Record<string, string> = {
  get INVENTORY_STOCKTAKE() { return t('common.enum_display.voucher_stocktake_type_labels.inventory_stocktake_f96b491d525a'); },
  get SEMI_FINISHED_STOCKTAKE() { return t('common.enum_display.voucher_stocktake_type_labels.semi_finished_stocktake_811dcca36db1'); },
};

/**
 * 凭证类型全集 (后端 VoucherType 枚举 12 个值 + 盘点过账来源码); 凭证详情头部和凭证列表共用, 不再露原码。
 * TRANSFER 后端枚举里没有, 只是历史/外部数据里见过的写法, 兜底给「调拨」; 其余未知码显示「其他类型」, 不露英文。
 * 与 api/voucher.ts 的 VOUCHER_TYPE_LABEL 必须一致 (enumDisplay.spec 钉住)。
 */
const VOUCHER_TYPE_TEXT: Record<string, string> = {
  get SALES_RECEIPT() { return t('common.enum_display.voucher_type_text.sales_receipt_d44a3facf6a5'); },
  get PURCHASE_PAYMENT() { return t('common.enum_display.voucher_type_text.purchase_payment_d9e5a0eb164e'); },
  get INVENTORY_TRANSFER() { return t('common.enum_display.voucher_type_text.inventory_transfer_834794305de5'); },
  get EXPENSE() { return t('common.enum_display.voucher_type_text.expense_5dfbe843e2e8'); },
  get WAGE() { return t('common.enum_display.voucher_type_text.wage_ba4f0a6c3454'); },
  get RETURN() { return t('common.enum_display.voucher_type_text.return_28ea9851fa65'); },
  get DEPRECATION() { return t('common.enum_display.voucher_type_text.deprecation_7367bcbf1518'); },
  get PL_CLOSING() { return t('common.enum_display.voucher_type_text.pl_closing_9254d822019c'); },
  get INVENTORY_STOCKTAKE() { return t('common.enum_display.voucher_type_text.inventory_stocktake_f96b491d525a'); },
  get COST_CARRYOVER() { return t('common.enum_display.voucher_type_text.cost_carryover_9c7731d70971'); },
  get CASH_RECEIPT() { return t('common.enum_display.voucher_type_text.cash_receipt_b377a185eea8'); },
  get CASH_PAYMENT() { return t('common.enum_display.voucher_type_text.cash_payment_81e281ccb232'); },
  get SEMI_FINISHED_STOCKTAKE() { return t('common.enum_display.voucher_type_text.semi_finished_stocktake_811dcca36db1'); },
  get TRANSFER() { return t('common.enum_display.voucher_type_text.transfer_aa967b319af6'); },
};
export function voucherTypeText(code: unknown): string {
  const c = String(code ?? '').trim();
  if (!c) return '—';
  return VOUCHER_TYPE_TEXT[c] ?? t('common.enum_display.voucher_type_text.unknown_c8e431692c43');
}

/** 收款方式 (`PaymentMethod`)。CREDIT 与全局表一致写「赊账」(旧页面写「信用」)。 */
export const PAYMENT_METHOD_LABELS: Record<string, string> = {
  get BANK_TRANSFER() { return t('common.enum_display.payment_method_labels.bank_transfer_597b930d5c89'); },
  get CASH() { return t('common.enum_display.payment_method_labels.cash_118f18e68405'); },
  get WECHAT() { return t('common.enum_display.payment_method_labels.wechat_81b430b69643'); },
  get ALIPAY() { return t('common.enum_display.payment_method_labels.alipay_276a8bc45803'); },
  get CHECK() { return t('common.enum_display.payment_method_labels.check_5bc99e270d61'); },
  get CREDIT() { return t('common.enum_display.payment_method_labels.credit_ad69e8e7dcfb'); },
  POS: 'POS',
  get OTHER() { return t('common.enum_display.payment_method_labels.other_d2909f1647e7'); },
};

/** 月结对账结论 (accounting-period 「月结报表」列)。 */
export const RECONCILIATION_STATUS_LABELS: Record<string, string> = {
  get PASS() { return t('common.enum_display.reconciliation_status_labels.pass_1e9f2561b7cf'); },
  get WARNING() { return t('common.enum_display.reconciliation_status_labels.warning_ff8f561ecee9'); },
  get FAIL() { return t('common.enum_display.reconciliation_status_labels.fail_2875bc4f7fcb'); },
};

/**
 * B523：审批节点显示名。节点 label 可能为空（后端退回 nodeId）或本身就是角色码
 * （如 `quality_manager`）——两种都翻成角色中文；翻不出就显示「待审批」，绝不露英文码。
 */
const CODE_LIKE = /^[A-Za-z][A-Za-z0-9]*(?:[_-][A-Za-z0-9]+)*$/;

export function approvalNodeLabel(label: unknown, nodeId?: unknown): string {
  const text = String(label ?? '').trim();
  if (text && !CODE_LIKE.test(text)) return text;
  for (const candidate of [text, String(nodeId ?? '').trim()]) {
    const role = ROLE_LABELS[candidate.toLowerCase().replace(/-/g, '_')];
    if (role) return role;
  }
  return t('common.enum_display.approval_node_pending');
}
