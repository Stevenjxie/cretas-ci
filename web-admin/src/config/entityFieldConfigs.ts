import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

const GROUP_LABELS = {
  get basic() { return t('common.entity_fields.group_basic_e8df05872569'); },
  get pricing() { return t('common.entity_fields.group_pricing_68fc7b761bcf'); },
  get inventory() { return t('common.entity_fields.group_inventory_88fa4e37d361'); },
  get production() { return t('common.entity_fields.group_production_76ab7d3b41f2'); },
  get other() { return t('common.entity_fields.group_other_d2909f1647e7'); },
  get contact() { return t('common.entity_fields.group_contact_323a881ebd47'); },
  get billing() { return t('common.entity_fields.group_billing_2b9c04a3e38b'); },
  get credit() { return t('common.entity_fields.group_credit_1cb90b6ed074'); },
  get amounts() { return t('common.entity_fields.group_amounts_c0e9694ec1c2'); },
  get logistics() { return t('common.entity_fields.group_logistics_40416ed59137'); },
  get financial() { return t('common.entity_fields.group_financial_e523815820c4'); },
  get links() { return t('common.entity_fields.group_links_748cd875b23a'); },
  get items() { return t('common.entity_fields.group_items_206ea896472e'); },
}

/**
 * 实体字段元数据注册表
 *
 * 添加新字段只需在对应数组中加一行配置，无需修改任何模板。
 * 后期可对接后端 FormTemplate API 实现 per-factory 动态配置。
 */

export interface FieldConfig {
  /** 字段 key，对应后端 entity camelCase 字段名 */
  key: string
  /** 显示标签 */
  label: string
  /** 字段类型 */
  type: 'text' | 'number' | 'decimal' | 'select' | 'date' | 'datetime' | 'boolean' | 'textarea' | 'image'
  /** 分组 — 表单按组渲染 */
  group: string
  groupLabel?: string
  /** 是否必填 */
  required?: boolean
  /** 占列数 (el-col span, 默认12=半行, 24=整行) */
  span?: number
  /** 下拉选项 (type=select 时) */
  options?: { label: string; value: string }[]
  /** 小数位 (type=decimal 时) */
  precision?: number
  /** 后缀文本 (如 "元", "kg") */
  suffix?: string
  /** 占位提示 */
  placeholder?: string
  /** 只在详情展示，不可编辑 */
  readonly?: boolean
  /** 排序权重 (越小越靠前, 默认100) */
  order?: number
  /** 是否默认隐藏 (可通过配置开启) */
  hidden?: boolean
  /** select: 允许用户手动输入创建新选项 (filterable + allow-create) */
  allowCreate?: boolean
  /** tooltip 说明文字 */
  tooltip?: string
}

export interface EntityFieldGroup {
  name: string
  label: string
  fields: FieldConfig[]
}

/** 将扁平字段数组按 group 聚合 */
export function groupFields(fields: FieldConfig[]): EntityFieldGroup[] {
  const sorted = [...fields].sort((a, b) => (a.order ?? 100) - (b.order ?? 100))
  const map = new Map<string, FieldConfig[]>()
  for (const f of sorted) {
    if (f.hidden) continue
    const arr = map.get(f.group) || []
    arr.push(f)
    map.set(f.group, arr)
  }
  return Array.from(map.entries()).map(([name, fields]) => ({
    name,
    label: fields[0]?.groupLabel ?? name,
    fields,
  }))
}

// ======================== 产品信息表 ========================

export const productTypeFields: FieldConfig[] = [
  // --- 基本信息 ---
  { key: 'code', get label() { return t('common.entity_fields.code.label_c178e46fea14'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, required: true, order: 1 },
  { key: 'name', get label() { return t('common.entity_fields.name.label_4198a6b3c066'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, required: true, order: 2 },
  { key: 'category', get label() { return t('common.entity_fields.category.label_515559957fd3'); }, type: 'select', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 3,
    options: [
      { get label() { return t('common.entity_fields.category.option_finished_product.label_55bf161cae0a'); }, value: 'FINISHED_PRODUCT' },
      { get label() { return t('common.entity_fields.category.option_raw_material.label_e63280c7ebcc'); }, value: 'RAW_MATERIAL' },
      { get label() { return t('common.entity_fields.category.option_packaging.label_1837b3d86062'); }, value: 'PACKAGING' },
      { get label() { return t('common.entity_fields.category.option_seasoning.label_ba46dfa11c11'); }, value: 'SEASONING' },
      { get label() { return t('common.entity_fields.category.option_customer_material.label_ec84d8cba196'); }, value: 'CUSTOMER_MATERIAL' },
      { get label() { return t('common.entity_fields.category.option_contract_manufacturing.label_b6f02a4656ed'); }, value: 'CONTRACT_MANUFACTURING' },
    ] },
  { key: 'productCategory', get label() { return t('common.entity_fields.productcategory.label_3e2a16b6593d'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 4 },
  { key: 'specification', get label() { return t('common.entity_fields.specification.label_381879e1e191'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 5, get placeholder() { return t('common.entity_fields.specification.placeholder_46e4921bf5aa'); } },
  { key: 'unit', get label() { return t('common.entity_fields.unit.label_80b19d68b149'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 6 },
  { key: 'brand', get label() { return t('common.entity_fields.brand.label_fb9b835c28ee'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 7 },
  { key: 'imageUrl', get label() { return t('common.entity_fields.imageurl.label_f0448c17975b'); }, type: 'image', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 8, span: 24 },

  // --- 价格/商务 ---
  { key: 'unitPrice', get label() { return t('common.entity_fields.unitprice.label_55ccc9b257d1'); }, type: 'decimal', group: '价格与商务', get groupLabel() { return GROUP_LABELS.pricing; }, precision: 4, suffix: '元', order: 10 },
  { key: 'taxIncludedUnitPrice', get label() { return t('common.entity_fields.taxincludedunitprice.label_b1c9b1474367'); }, type: 'decimal', group: '价格与商务', get groupLabel() { return GROUP_LABELS.pricing; }, precision: 4, suffix: '元', order: 11 },
  { key: 'settlementMethod', get label() { return t('common.entity_fields.settlementmethod.label_f9566f7ae4b4'); }, type: 'select', group: '价格与商务', get groupLabel() { return GROUP_LABELS.pricing; }, order: 12,
    options: [
      { get label() { return t('common.entity_fields.settlementmethod.option_monthly.label_a9c723716612'); }, value: 'MONTHLY' },
      { get label() { return t('common.entity_fields.settlementmethod.option_cash.label_53bb7e4df73d'); }, value: 'CASH' },
      { get label() { return t('common.entity_fields.settlementmethod.option_prepaid.label_7d408814c09e'); }, value: 'PREPAID' },
      { get label() { return t('common.entity_fields.settlementmethod.option_cod.label_925546bc0127'); }, value: 'COD' },
    ] },
  { key: 'boxConversionCoefficient', get label() { return t('common.entity_fields.boxconversioncoefficient.label_67af5a94a4eb'); }, type: 'decimal', group: '价格与商务', get groupLabel() { return GROUP_LABELS.pricing; }, precision: 4, order: 13,
    placeholder: '如 10kg/箱 填 10' },

  // --- 库存/采购 ---
  { key: 'inventoryWarningThreshold', get label() { return t('common.entity_fields.inventorywarningthreshold.label_b44a71e9d544'); }, type: 'decimal', group: '库存与采购', get groupLabel() { return GROUP_LABELS.inventory; }, precision: 2, order: 20 },
  { key: 'minimumOrderQuantity', get label() { return t('common.entity_fields.minimumorderquantity.label_6b4e43fc0d0e'); }, type: 'decimal', group: '库存与采购', get groupLabel() { return GROUP_LABELS.inventory; }, precision: 2, order: 21 },
  { key: 'shelfLifeDays', get label() { return t('common.entity_fields.shelflifedays.label_c8af4ec1e344'); }, type: 'number', group: '库存与采购', get groupLabel() { return GROUP_LABELS.inventory; }, order: 22 },
  { key: 'temperatureZone', get label() { return t('common.entity_fields.temperaturezone.label_a33dd2f91503'); }, type: 'select', group: '库存与采购', get groupLabel() { return GROUP_LABELS.inventory; }, order: 23,
    options: [
      { get label() { return t('common.entity_fields.temperaturezone.option_ambient.label_9f66215f4022'); }, value: '常温' },
      { get label() { return t('common.entity_fields.temperaturezone.option_chilled.label_94cb8480bd78'); }, value: '冷藏' },
      { get label() { return t('common.entity_fields.temperaturezone.option_frozen.label_3d79ec370a92'); }, value: '冷冻' },
    ] },

  // --- 生产 ---
  { key: 'productionTimeMinutes', get label() { return t('common.entity_fields.productiontimeminutes.label_0e86f67e6cae'); }, type: 'number', group: '生产', get groupLabel() { return GROUP_LABELS.production; }, order: 30 },
  { key: 'relatedCustomer', get label() { return t('common.entity_fields.relatedcustomer.label_911d6bb9fd90'); }, type: 'text', group: '生产', get groupLabel() { return GROUP_LABELS.production; }, order: 31 },

  // --- 备注 ---
  { key: 'notes', get label() { return t('common.entity_fields.notes.label_daede9881787'); }, type: 'textarea', group: '其他', get groupLabel() { return GROUP_LABELS.other; }, span: 24, order: 99 },
]

// ======================== 客户信息表 ========================

export const customerFields: FieldConfig[] = [
  // --- 基本信息 ---
  { key: 'customerCode', get label() { return t('common.entity_fields.customercode.label_99a48cba26c1'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, required: true, order: 1 },
  { key: 'name', get label() { return t('common.entity_fields.name.label_a033e980f96a'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, required: true, order: 2 },
  { key: 'customerType', get label() { return t('common.entity_fields.customertype.label_a0df6659b742'); }, type: 'select', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 3,
    options: [
      { get label() { return t('common.entity_fields.customertype.option_restaurant.label_32a8464bf521'); }, value: 'RESTAURANT' },
      { get label() { return t('common.entity_fields.customertype.option_distributor.label_1f4c419f1236'); }, value: 'DISTRIBUTOR' },
      { get label() { return t('common.entity_fields.customertype.option_retail.label_eab6fb197949'); }, value: 'RETAIL' },
      { get label() { return t('common.entity_fields.customertype.option_ecommerce.label_84e22744e400'); }, value: 'ECOMMERCE' },
      { get label() { return t('common.entity_fields.customertype.option_processor.label_c55c5b03e585'); }, value: 'PROCESSOR' },
    ] },
  { key: 'rating', get label() { return t('common.entity_fields.rating.label_bbdc5b42c68c'); }, type: 'select', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 4,
    options: [
      { get label() { return t('common.entity_fields.rating.option_1.label_dccba2cba257'); }, value: '1' },
      { get label() { return t('common.entity_fields.rating.option_2.label_a1bce5436437'); }, value: '2' },
      { get label() { return t('common.entity_fields.rating.option_3.label_e361be204690'); }, value: '3' },
    ] },
  { key: 'paymentTerms', get label() { return t('common.entity_fields.paymentterms.label_7f5aeeddec63'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 5, get placeholder() { return t('common.entity_fields.paymentterms.placeholder_f09b5c3d167e'); } },

  // --- 联系方式 ---
  { key: 'contactName', get label() { return t('common.entity_fields.contactname.label_3303b56982a0'); }, type: 'text', group: '联系方式', get groupLabel() { return GROUP_LABELS.contact; }, order: 10 },
  { key: 'contactPhone', get label() { return t('common.entity_fields.contactphone.label_d6981829142a'); }, type: 'text', group: '联系方式', get groupLabel() { return GROUP_LABELS.contact; }, order: 11 },
  { key: 'contactEmail', get label() { return t('common.entity_fields.contactemail.label_73075237fd0f'); }, type: 'text', group: '联系方式', get groupLabel() { return GROUP_LABELS.contact; }, order: 12 },
  { key: 'shippingAddress', get label() { return t('common.entity_fields.shippingaddress.label_ef1a4f608fe8'); }, type: 'textarea', group: '联系方式', get groupLabel() { return GROUP_LABELS.contact; }, span: 24, order: 13 },

  // --- 开票信息 ---
  { key: 'taxNumber', get label() { return t('common.entity_fields.taxnumber.label_d83963e77003'); }, type: 'text', group: '开票信息', get groupLabel() { return GROUP_LABELS.billing; }, order: 20 },
  { key: 'billingAddress', get label() { return t('common.entity_fields.billingaddress.label_75bd433efe79'); }, type: 'text', group: '开票信息', get groupLabel() { return GROUP_LABELS.billing; }, order: 21 },
  { key: 'bankName', get label() { return t('common.entity_fields.bankname.label_c74687bbb415'); }, type: 'text', group: '开票信息', get groupLabel() { return GROUP_LABELS.billing; }, order: 22 },
  { key: 'bankAccount', get label() { return t('common.entity_fields.bankaccount.label_0cc3f24453f3'); }, type: 'text', group: '开票信息', get groupLabel() { return GROUP_LABELS.billing; }, order: 23 },

  // --- 信用 ---
  { key: 'creditLimit', get label() { return t('common.entity_fields.creditlimit.label_fbf10f214232'); }, type: 'decimal', group: '信用管理', get groupLabel() { return GROUP_LABELS.credit; }, precision: 2, suffix: '元', order: 30 },
  { key: 'currentBalance', get label() { return t('common.entity_fields.currentbalance.label_32cdac4f29d7'); }, type: 'decimal', group: '信用管理', get groupLabel() { return GROUP_LABELS.credit; }, precision: 2, suffix: '元', readonly: true, order: 31 },

  // --- 备注 ---
  { key: 'notes', get label() { return t('common.entity_fields.notes.label_daede9881787'); }, type: 'textarea', group: '其他', get groupLabel() { return GROUP_LABELS.other; }, span: 24, order: 99 },
]

// ======================== 销售订单 ========================

export const salesOrderFields: FieldConfig[] = [
  // --- 基本信息 ---
  { key: 'orderNumber', get label() { return t('common.entity_fields.ordernumber.label_fbcefbb4c11a'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, readonly: true, order: 1 },
  { key: 'salesperson', get label() { return t('common.entity_fields.salesperson.label_5403222964c4'); }, type: 'text', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 2 },
  { key: 'orderDate', get label() { return t('common.entity_fields.orderdate.label_d3f55cc948aa'); }, type: 'date', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 3 },
  { key: 'requiredDeliveryDate', get label() { return t('common.entity_fields.requireddeliverydate.label_baa39a8e6fc5'); }, type: 'date', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 4 },
  { key: 'deliveryReminderDate', get label() { return t('common.entity_fields.deliveryreminderdate.label_6263b76c4470'); }, type: 'date', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, order: 5 },
  { key: 'deliveryAddress', get label() { return t('common.entity_fields.deliveryaddress.label_ef1a4f608fe8'); }, type: 'textarea', group: '基本信息', get groupLabel() { return GROUP_LABELS.basic; }, span: 24, order: 6 },

  // --- 金额 ---
  { key: 'totalAmount', get label() { return t('common.entity_fields.totalamount.label_50cf0df188ac'); }, type: 'decimal', group: '金额信息', get groupLabel() { return GROUP_LABELS.amounts; }, precision: 2, suffix: '元', order: 10 },
  { key: 'estimatedCost', get label() { return t('common.entity_fields.estimatedcost.label_4b5192b2730b'); }, type: 'decimal', group: '金额信息', get groupLabel() { return GROUP_LABELS.amounts; }, precision: 2, suffix: '元', order: 11 },
  { key: 'estimatedProfit', get label() { return t('common.entity_fields.estimatedprofit.label_52d5e795df50'); }, type: 'decimal', group: '金额信息', get groupLabel() { return GROUP_LABELS.amounts; }, precision: 2, suffix: '元', readonly: true, order: 12 },
  { key: 'boxQuantity', get label() { return t('common.entity_fields.boxquantity.label_909a64e47e2c'); }, type: 'decimal', group: '金额信息', get groupLabel() { return GROUP_LABELS.amounts; }, precision: 2, order: 13 },

  // --- 物流 ---
  { key: 'shippingIncluded', get label() { return t('common.entity_fields.shippingincluded.label_fbd0a71ef4db'); }, type: 'boolean', group: '物流', get groupLabel() { return GROUP_LABELS.logistics; }, order: 20 },
  { key: 'shippingFee', get label() { return t('common.entity_fields.shippingfee.label_03b328540b0c'); }, type: 'decimal', group: '物流', get groupLabel() { return GROUP_LABELS.logistics; }, precision: 2, suffix: '元', order: 21 },
  { key: 'transportPlanStatus', get label() { return t('common.entity_fields.transportplanstatus.label_f2c280b09fc0'); }, type: 'select', group: '物流', get groupLabel() { return GROUP_LABELS.logistics; }, order: 22,
    options: [
      { get label() { return t('common.entity_fields.transportplanstatus.option_not_planned.label_2ea2c7a49a5a'); }, value: 'NOT_PLANNED' },
      { get label() { return t('common.entity_fields.transportplanstatus.option_planned.label_2fcab8f67cee'); }, value: 'PLANNED' },
      { get label() { return t('common.entity_fields.transportplanstatus.option_in_transit.label_061df2301ab6'); }, value: 'IN_TRANSIT' },
      { get label() { return t('common.entity_fields.transportplanstatus.option_delivered.label_1fb12e48bde3'); }, value: 'DELIVERED' },
    ] },

  // --- 开票/回款 (readonly, Phase 3 填充) ---
  { key: 'invoiceStatus', get label() { return t('common.entity_fields.invoicestatus.label_568d56759cba'); }, type: 'select', group: '财务状态', get groupLabel() { return GROUP_LABELS.financial; }, readonly: true, order: 30,
    options: [
      { get label() { return t('common.entity_fields.invoicestatus.option_not_invoiced.label_199ce577ba63'); }, value: 'NOT_INVOICED' },
      { get label() { return t('common.entity_fields.invoicestatus.option_partial_invoiced.label_5e328cbfaf08'); }, value: 'PARTIAL_INVOICED' },
      { get label() { return t('common.entity_fields.invoicestatus.option_fully_invoiced.label_6dcfa5deeb48'); }, value: 'FULLY_INVOICED' },
    ] },
  { key: 'invoicedAmount', get label() { return t('common.entity_fields.invoicedamount.label_6a71dd6cbfa1'); }, type: 'decimal', group: '财务状态', get groupLabel() { return GROUP_LABELS.financial; }, precision: 2, suffix: '元', readonly: true, order: 31 },
  { key: 'paidAmount', get label() { return t('common.entity_fields.paidamount.label_fc4788f69b4d'); }, type: 'decimal', group: '财务状态', get groupLabel() { return GROUP_LABELS.financial; }, precision: 2, suffix: '元', readonly: true, order: 32 },
  { key: 'settlementFlag', get label() { return t('common.entity_fields.settlementflag.label_b020f32db829'); }, type: 'boolean', group: '财务状态', get groupLabel() { return GROUP_LABELS.financial; }, readonly: true, order: 33 },

  // --- 关联 ---
  { key: 'quoteId', get label() { return t('common.entity_fields.quoteid.label_8c99f5d447f0'); }, type: 'text', group: '关联', get groupLabel() { return GROUP_LABELS.links; }, readonly: true, order: 40 },

  // --- 备注 ---
  { key: 'remark', get label() { return t('common.entity_fields.remark.label_daede9881787'); }, type: 'textarea', group: '其他', get groupLabel() { return GROUP_LABELS.other; }, span: 24, order: 99 },
]

// ======================== 销售订单明细行 ========================

export const salesOrderItemFields: FieldConfig[] = [
  { key: 'productName', get label() { return t('common.entity_fields.productname.label_4198a6b3c066'); }, type: 'text', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, order: 1 },
  { key: 'quantity', get label() { return t('common.entity_fields.quantity.label_7404fd5c4fa8'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 2, order: 2 },
  { key: 'unit', get label() { return t('common.entity_fields.unit.label_80b19d68b149'); }, type: 'text', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, order: 3 },
  { key: 'unitPrice', get label() { return t('common.entity_fields.unitprice.label_47cc959db245'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 4, suffix: '元', order: 4 },
  { key: 'costUnitPrice', get label() { return t('common.entity_fields.costunitprice.label_450835f5dabd'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 4, suffix: '元', order: 5 },
  { key: 'taxRate', get label() { return t('common.entity_fields.taxrate.label_9401d14fdcb4'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 2, suffix: '%', order: 6 },
  { key: 'discountRate', get label() { return t('common.entity_fields.discountrate.label_217c9c3b224f'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 2, suffix: '%', order: 7 },
  { key: 'deliveredQuantity', get label() { return t('common.entity_fields.deliveredquantity.label_c73f9d55d25a'); }, type: 'decimal', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, precision: 2, readonly: true, order: 8 },
  { key: 'remark', get label() { return t('common.entity_fields.remark.label_daede9881787'); }, type: 'text', group: '明细', get groupLabel() { return GROUP_LABELS.items; }, order: 9 },
]
