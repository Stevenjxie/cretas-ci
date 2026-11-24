import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/**
 * AI 对话式建单 —— 各实体的抽屉配置。
 *
 * 2026-07-28: systemPrompt 已搬到后端 `resources/ai/form-prompts/factory/{ENTITY}.md`
 * (FormPromptRegistry + FormPromptRegistryTest 锁死防呆规则)。这里只留「前端要展示的东西」
 * (文案/示例/教程/预览字段) 和 entityType —— 后端按 entityType 查 prompt。
 * 搬走的理由见 FormPromptRegistry 的类注释: prompt 跟前端发布走 → 改不动、看不见、会复制。
 */

/** 字段类型 —— 传给后端当 formFields[].type，让模型知道该返回什么形状。 */
export type FieldType = 'string' | 'number' | 'array';

export interface FieldDef {
  key: string;
  label: string;
  displayLabel?: string;
  required?: boolean;
  /** 省略视作 'string' */
  type?: FieldType;
}

export interface TutorialStep {
  title: string;
  description: string;
  icon: string;   // emoji icon
}

export interface AiEntryConfig {
  /** 后端据此查专属 prompt (ai/form-prompts/factory/{entityType}.md) */
  entityType: string;
  title: string;
  placeholder: string;
  welcomeMessage: string;
  scopeLabel: string;            // e.g. "仅限生产计划相关操作"
  examples: string[];            // clickable quick-start prompts
  tutorialSteps: TutorialStep[]; // step-by-step guide
  fields: FieldDef[];
}

export interface ChatMessage {
  role: 'user' | 'assistant';
  content: string;
  /** 助手这条是「解析失败 / 超时」: 抽屉在它下面写「没有保存任何数据」并给「重试」。 */
  failed?: boolean;
}

/**
 * 预览卡里「明细数组」每一项的键 → 中文名。来源是后端 form-prompts/factory/*.md 里
 * items 下的字段说明 (AiEntryDrawer.stdLayout.spec 读那几份 md 逐键对账)。
 * ⛔ 没在这里的键不许藏: 预览里照原样显示键名 (写入前用户要看得见全部内容, 标准 H3 优先于 V3)。
 */
export const ITEM_KEY_LABELS: Readonly<Record<string, string>> = {
  get materialName() { return t('common.ai_entry.item_key.materialname_fa53c33f04aa'); }, // 采购 prompt 写「原料名称」、入库写「物料名称」: 取并集更宽的那个
  get productName() { return t('common.ai_entry.item_key.productname_4198a6b3c066'); },
  get quantity() { return t('common.ai_entry.item_key.quantity_5e29d121dda0'); },
  get receivedQuantity() { return t('common.ai_entry.item_key.receivedquantity_edab0aa99c10'); },
  get unit() { return t('common.ai_entry.item_key.unit_80b19d68b149'); },
  get unitPrice() { return t('common.ai_entry.item_key.unitprice_af05b87cf68d'); },
};

// ======================== Entity Configs ========================

export const PRODUCTION_PLAN_CONFIG: AiEntryConfig = {
  entityType: 'PRODUCTION_PLAN',
  get title() { return t('common.ai_entry.production_plan.title_819f2c9fe805'); },
  get placeholder() { return t('common.ai_entry.production_plan.placeholder_f868496382c3'); },
  get welcomeMessage() { return t('common.ai_entry.production_plan.welcomemessage_f1da8d44c060'); },
  get scopeLabel() { return t('common.ai_entry.production_plan.scopelabel_2e5ee5cacf31'); },
  examples: [
    '帮我创建一个明天生产500kg [产品名] 的计划',
    '给 [客户名] 客户排一批 [产品名]，300kg，后天交货',
    '创建生产计划：[产品名] 200kg，工序分切，批次日期今天',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.production_plan.tutorial_title_1_79614131168c'); }, get description() { return t('common.ai_entry.production_plan.tutorial_description_1_91c5e36a951e'); }, icon: '1' },
    { get title() { return t('common.ai_entry.production_plan.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.production_plan.tutorial_description_2_4eea7a750b60'); }, icon: '2' },
    { get title() { return t('common.ai_entry.production_plan.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.production_plan.tutorial_description_3_b6b5f0244424'); }, icon: '3' },
    { get title() { return t('common.ai_entry.production_plan.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.production_plan.tutorial_description_4_3320373f3c9c'); }, icon: '4' },
  ],
  fields: [
    { key: 'productTypeName', label: '产品名称', get displayLabel() { return t('common.ai_entry.production_plan.field_producttypename_4198a6b3c066'); }, required: true },
    { key: 'plannedQuantity', label: '计划数量', get displayLabel() { return t('common.ai_entry.production_plan.field_plannedquantity_19a908ffd1ae'); }, required: true, type: 'number' },
    { key: 'quantityUnit', label: '数量单位', get displayLabel() { return t('common.ai_entry.production_plan.field_quantityunit_ba839cb92c1c'); }, required: true },
    { key: 'plannedDate', label: '计划日期', get displayLabel() { return t('common.ai_entry.production_plan.field_planneddate_011247215d19'); }, required: true },
    { key: 'sourceCustomerName', label: '客户名称', get displayLabel() { return t('common.ai_entry.production_plan.field_sourcecustomername_27375b325d9d'); } },
    { key: 'processName', label: '工序', get displayLabel() { return t('common.ai_entry.production_plan.field_processname_648cd106a0b7'); } },
    { key: 'batchDate', label: '批次日期', get displayLabel() { return t('common.ai_entry.production_plan.field_batchdate_4ab95394a48e'); } },
    { key: 'notes', label: '备注', get displayLabel() { return t('common.ai_entry.production_plan.field_notes_daede9881787'); } },
  ],
};

export const PRODUCT_CONFIG: AiEntryConfig = {
  entityType: 'PRODUCT',
  get title() { return t('common.ai_entry.product.title_7842a0de6db3'); },
  get placeholder() { return t('common.ai_entry.product.placeholder_9e185fbfdbd6'); },
  get welcomeMessage() { return t('common.ai_entry.product.welcomemessage_9f2f11287d8f'); },
  get scopeLabel() { return t('common.ai_entry.product.scopelabel_2710127bf904'); },
  examples: [
    '添加一个成品 [产品名] 规格310g 单位kg',
    '录入原料：[原料名]，单位kg',
    '新增包辅材 纸箱 规格60*40*30 单位个',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.product.tutorial_title_1_2b127fd42199'); }, get description() { return t('common.ai_entry.product.tutorial_description_1_90f0eac1ebbc'); }, icon: '1' },
    { get title() { return t('common.ai_entry.product.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.product.tutorial_description_2_fedf758b1944'); }, icon: '2' },
    { get title() { return t('common.ai_entry.product.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.product.tutorial_description_3_cb1b10e26cc3'); }, icon: '3' },
    { get title() { return t('common.ai_entry.product.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.product.tutorial_description_4_d15688245513'); }, icon: '4' },
  ],
  fields: [
    { key: 'name', label: '产品名称', get displayLabel() { return t('common.ai_entry.product.field_name_4198a6b3c066'); }, required: true },
    { key: 'productCategory', label: '产品大类', get displayLabel() { return t('common.ai_entry.product.field_productcategory_3e2a16b6593d'); }, required: true },
    { key: 'unit', label: '单位', get displayLabel() { return t('common.ai_entry.product.field_unit_80b19d68b149'); }, required: true },
    { key: 'specification', label: '规格', get displayLabel() { return t('common.ai_entry.product.field_specification_381879e1e191'); } },
    { key: 'relatedCustomer', label: '关联客户', get displayLabel() { return t('common.ai_entry.product.field_relatedcustomer_911d6bb9fd90'); } },
    { key: 'notes', label: '备注', get displayLabel() { return t('common.ai_entry.product.field_notes_daede9881787'); } },
  ],
};

export const PURCHASE_ORDER_CONFIG: AiEntryConfig = {
  entityType: 'PURCHASE_ORDER',
  get title() { return t('common.ai_entry.purchase_order.title_966edb1a124e'); },
  get placeholder() { return t('common.ai_entry.purchase_order.placeholder_a597c6e6adbf'); },
  get welcomeMessage() { return t('common.ai_entry.purchase_order.welcomemessage_296f3e8778dd'); },
  get scopeLabel() { return t('common.ai_entry.purchase_order.scopelabel_894fbe710190'); },
  examples: [
    '从XX供应商采购500[单位][原料名]，下周三交货',
    '紧急采购200[单位][原料A]和100[单位][原料B]，供应商YY',
    '创建采购单：供应商ZZ，[原料名]300[单位]单价5元',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.purchase_order.tutorial_title_1_5c7b202e5d54'); }, get description() { return t('common.ai_entry.purchase_order.tutorial_description_1_857656989185'); }, icon: '1' },
    { get title() { return t('common.ai_entry.purchase_order.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.purchase_order.tutorial_description_2_9abebc3ca615'); }, icon: '2' },
    { get title() { return t('common.ai_entry.purchase_order.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.purchase_order.tutorial_description_3_e99f04aabea3'); }, icon: '3' },
    { get title() { return t('common.ai_entry.purchase_order.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.purchase_order.tutorial_description_4_7eb71d88a189'); }, icon: '4' },
  ],
  fields: [
    { key: 'supplierName', label: '供应商', get displayLabel() { return t('common.ai_entry.purchase_order.field_suppliername_033ed5945254'); }, required: true },
    { key: 'purchaseType', label: '采购类型', get displayLabel() { return t('common.ai_entry.purchase_order.field_purchasetype_de15b8bf38f4'); } },
    { key: 'expectedDeliveryDate', label: '期望交货日期', get displayLabel() { return t('common.ai_entry.purchase_order.field_expecteddeliverydate_2fe418e9049e'); } },
    { key: 'items', label: '采购明细', get displayLabel() { return t('common.ai_entry.purchase_order.field_items_dabef4b1211d'); }, required: true, type: 'array' },
    { key: 'remark', label: '备注', get displayLabel() { return t('common.ai_entry.purchase_order.field_remark_daede9881787'); } },
  ],
};

export const SALES_ORDER_CONFIG: AiEntryConfig = {
  entityType: 'SALES_ORDER',
  get title() { return t('common.ai_entry.sales_order.title_ab707cd62fcd'); },
  get placeholder() { return t('common.ai_entry.sales_order.placeholder_dac23090bb10'); },
  get welcomeMessage() { return t('common.ai_entry.sales_order.welcomemessage_212290bf4009'); },
  get scopeLabel() { return t('common.ai_entry.sales_order.scopelabel_e042a60b0977'); },
  examples: [
    '给 [客户名] 创建100[单位][产品名完整名称含规格]的订单，下周五交货',
    '新建销售单：客户XX，[产品A]500[单位]，[产品B]200[单位]',
    '创建订单给YY客户，[产品名]800[单位]单价12元，送到XX路',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.sales_order.tutorial_title_1_e40d4208babd'); }, get description() { return t('common.ai_entry.sales_order.tutorial_description_1_832fe9b35b2f'); }, icon: '1' },
    { get title() { return t('common.ai_entry.sales_order.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.sales_order.tutorial_description_2_24929442e91b'); }, icon: '2' },
    { get title() { return t('common.ai_entry.sales_order.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.sales_order.tutorial_description_3_dbfabafe7eb0'); }, icon: '3' },
    { get title() { return t('common.ai_entry.sales_order.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.sales_order.tutorial_description_4_7eb71d88a189'); }, icon: '4' },
  ],
  fields: [
    { key: 'customerName', label: '客户', get displayLabel() { return t('common.ai_entry.sales_order.field_customername_ad4af312dbc2'); }, required: true },
    { key: 'requiredDeliveryDate', label: '交货日期', get displayLabel() { return t('common.ai_entry.sales_order.field_requireddeliverydate_baa39a8e6fc5'); } },
    { key: 'deliveryAddress', label: '交货地址', get displayLabel() { return t('common.ai_entry.sales_order.field_deliveryaddress_f74ba5c54ab2'); } },
    { key: 'items', label: '产品明细', get displayLabel() { return t('common.ai_entry.sales_order.field_items_5cb21e0f6006'); }, required: true, type: 'array' },
    { key: 'remark', label: '备注', get displayLabel() { return t('common.ai_entry.sales_order.field_remark_daede9881787'); } },
  ],
};

// ===== Day 7 — Stocktaking (库存盘点调整) =====
export const STOCKTAKING_CONFIG: AiEntryConfig = {
  entityType: 'STOCKTAKING',
  get title() { return t('common.ai_entry.stocktaking.title_83f15b2a8515'); },
  get placeholder() { return t('common.ai_entry.stocktaking.placeholder_edda4469f7a2'); },
  get welcomeMessage() { return t('common.ai_entry.stocktaking.welcomemessage_616f349f91f6'); },
  get scopeLabel() { return t('common.ai_entry.stocktaking.scopelabel_48e9ef42108b'); },
  examples: [
    '批次号 PB-20260516-001 盘亏 5kg，原因实物清点少 5kg',
    'PB-001 实物 30kg 系统 35kg 差 -5kg, 称重误差',
    '盘点批次 RM-2026-100 多 2kg, 上次入库登记偏差',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.stocktaking.tutorial_title_1_13351f16d854'); }, get description() { return t('common.ai_entry.stocktaking.tutorial_description_1_3b0dce19eb2f'); }, icon: '1' },
    { get title() { return t('common.ai_entry.stocktaking.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.stocktaking.tutorial_description_2_679cb29a4fbe'); }, icon: '2' },
    { get title() { return t('common.ai_entry.stocktaking.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.stocktaking.tutorial_description_3_b37a292f73fd'); }, icon: '3' },
    { get title() { return t('common.ai_entry.stocktaking.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.stocktaking.tutorial_description_4_13e1775d3210'); }, icon: '4' },
  ],
  fields: [
    { key: 'batchNumber', label: '批次号', get displayLabel() { return t('common.ai_entry.stocktaking.field_batchnumber_cb5386f1a98a'); }, required: true },
    { key: 'adjustQuantity', label: '调整数量', get displayLabel() { return t('common.ai_entry.stocktaking.field_adjustquantity_65e7266c595d'); }, required: true, type: 'number' },
    { key: 'reason', label: '调整原因', get displayLabel() { return t('common.ai_entry.stocktaking.field_reason_56c57e9f1629'); }, required: true },
  ],
};

// ===== Day 9 — Warehouse Inbound (采购入库) =====
export const WH_INBOUND_CONFIG: AiEntryConfig = {
  entityType: 'WH_INBOUND',
  get title() { return t('common.ai_entry.wh_inbound.title_634ec761196f'); },
  get placeholder() { return t('common.ai_entry.wh_inbound.placeholder_39b8337b3681'); },
  get welcomeMessage() { return t('common.ai_entry.wh_inbound.welcomemessage_6b28ab96a0e3'); },
  get scopeLabel() { return t('common.ai_entry.wh_inbound.scopelabel_594fe7e862db'); },
  examples: [
    '从XX供应商收货 500kg 大豆，今天入库',
    '紧急入库 200kg 小麦粉，供应商 YY，明天到货',
    '关联采购订单 PO-001 收货 300kg 大豆',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.wh_inbound.tutorial_title_1_cb4eadc49705'); }, get description() { return t('common.ai_entry.wh_inbound.tutorial_description_1_557148cdfbbd'); }, icon: '1' },
    { get title() { return t('common.ai_entry.wh_inbound.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.wh_inbound.tutorial_description_2_86ee1189e694'); }, icon: '2' },
    { get title() { return t('common.ai_entry.wh_inbound.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.wh_inbound.tutorial_description_3_8a270290e7e6'); }, icon: '3' },
    { get title() { return t('common.ai_entry.wh_inbound.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.wh_inbound.tutorial_description_4_7eb71d88a189'); }, icon: '4' },
  ],
  fields: [
    { key: 'supplierName', label: '供应商', get displayLabel() { return t('common.ai_entry.wh_inbound.field_suppliername_033ed5945254'); }, required: true },
    { key: 'receiveDate', label: '入库日期', get displayLabel() { return t('common.ai_entry.wh_inbound.field_receivedate_12adbd42e7c9'); }, required: true },
    { key: 'purchaseOrderNumber', label: '采购订单号', get displayLabel() { return t('common.ai_entry.wh_inbound.field_purchaseordernumber_df53e0cd470f'); } },
    { key: 'items', label: '入库明细', get displayLabel() { return t('common.ai_entry.wh_inbound.field_items_fd2d9d325732'); }, required: true, type: 'array' },
    { key: 'remark', label: '备注', get displayLabel() { return t('common.ai_entry.wh_inbound.field_remark_daede9881787'); } },
  ],
};

// ===== Day 9 — Process Task / Production Batch (生产批次) =====
export const PROCESS_TASK_CONFIG: AiEntryConfig = {
  entityType: 'PROCESS_TASK',
  get title() { return t('common.ai_entry.process_task.title_24191e9e570f'); },
  get placeholder() { return t('common.ai_entry.process_task.placeholder_76def69603f6'); },
  get welcomeMessage() { return t('common.ai_entry.process_task.welcomemessage_9171ab550f1b'); },
  get scopeLabel() { return t('common.ai_entry.process_task.scopelabel_864f2bfebbdc'); },
  examples: [
    '创建批次：[产品名] 500kg',
    '新开生产批次，产品 [产品名] 300kg 单位 kg',
    '[产品名] 200kg 创建批次，备注客户 [客户名] 订单',
  ],
  tutorialSteps: [
    { get title() { return t('common.ai_entry.process_task.tutorial_title_1_e45afcd40c9b'); }, get description() { return t('common.ai_entry.process_task.tutorial_description_1_46fb17dc4e5b'); }, icon: '1' },
    { get title() { return t('common.ai_entry.process_task.tutorial_title_2_dbf4d7a56557'); }, get description() { return t('common.ai_entry.process_task.tutorial_description_2_b53049e28c4a'); }, icon: '2' },
    { get title() { return t('common.ai_entry.process_task.tutorial_title_3_302c9a4a2128'); }, get description() { return t('common.ai_entry.process_task.tutorial_description_3_7e0e74b62c2f'); }, icon: '3' },
    { get title() { return t('common.ai_entry.process_task.tutorial_title_4_80d72ea94a50'); }, get description() { return t('common.ai_entry.process_task.tutorial_description_4_d98a7764b435'); }, icon: '4' },
  ],
  fields: [
    { key: 'productTypeName', label: '产品名称', get displayLabel() { return t('common.ai_entry.process_task.field_producttypename_4198a6b3c066'); }, required: true },
    { key: 'plannedQuantity', label: '计划数量', get displayLabel() { return t('common.ai_entry.process_task.field_plannedquantity_19a908ffd1ae'); }, required: true, type: 'number' },
    { key: 'unit', label: '单位', get displayLabel() { return t('common.ai_entry.process_task.field_unit_80b19d68b149'); } },
    { key: 'notes', label: '备注', get displayLabel() { return t('common.ai_entry.process_task.field_notes_daede9881787'); } },
  ],
};
