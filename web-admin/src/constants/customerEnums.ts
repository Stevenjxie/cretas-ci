import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/**
 * Customer CRM enums — Sprint 4 W2 S-CRM-FULL-1
 *
 * 与后端 CustomerStatus / CustomerImportance / CustomerSource 一一对应。
 * Single source of truth for el-select options + tag colors + Chinese labels.
 *
 * 防呆 R3 — 列表 filter + dialog edit 全部使用 dropdown, 不允许自由输入。
 */

export interface EnumOption<T extends string = string> {
  value: T;
  label: string;
  /** Element Plus tag type — visual cue for status/importance badges */
  tagType?: 'primary' | 'success' | 'warning' | 'danger' | 'info';
  description?: string;
}

// ==================== 客户生命周期 (11 阶段) ====================

export type CustomerStatusValue =
  | 'LEAD'
  | 'INITIAL_CONTACT'
  | 'SAMPLE_SENT'
  | 'QUOTING'
  | 'NEGOTIATING'
  | 'SIGNING'
  | 'RECURRING'
  | 'INACTIVE'
  | 'LOST'
  | 'BLACKLIST'
  | 'RECOVERED';

export const CUSTOMER_STATUS_OPTIONS: EnumOption<CustomerStatusValue>[] = [
  { value: 'LEAD',            get label() { return t('sales.customer_enum.customer_status.lead_label_87bc12fdb7fc'); },  tagType: 'info'    },
  { value: 'INITIAL_CONTACT', get label() { return t('sales.customer_enum.customer_status.initial_contact_label_c950517f6666'); },  tagType: 'info'    },
  { value: 'SAMPLE_SENT',     get label() { return t('sales.customer_enum.customer_status.sample_sent_label_731722383b1a'); },  tagType: 'warning' },
  { value: 'QUOTING',         get label() { return t('sales.customer_enum.customer_status.quoting_label_958046b10eef'); },    tagType: 'warning' },
  { value: 'NEGOTIATING',     get label() { return t('sales.customer_enum.customer_status.negotiating_label_e987a5986a7a'); },  tagType: 'warning' },
  { value: 'SIGNING',         get label() { return t('sales.customer_enum.customer_status.signing_label_94602bd2fc49'); },    tagType: 'primary' },
  { value: 'RECURRING',       get label() { return t('sales.customer_enum.customer_status.recurring_label_0fd2b29e5f62'); },  tagType: 'success' },
  { value: 'INACTIVE',        get label() { return t('sales.customer_enum.customer_status.inactive_label_b4963bf8edbc'); },  tagType: 'info'    },
  { value: 'LOST',            get label() { return t('sales.customer_enum.customer_status.lost_label_dd35a3e79dc8'); },    tagType: 'danger'  },
  { value: 'BLACKLIST',       get label() { return t('sales.customer_enum.customer_status.blacklist_label_174ec5a4ab6a'); },    tagType: 'danger'  },
  { value: 'RECOVERED',       get label() { return t('sales.customer_enum.customer_status.recovered_label_7c7ea5530fde'); },  tagType: 'success' },
];

// ==================== 客户重要程度 (4 级) ====================

export type CustomerImportanceValue = 'VIP' | 'IMPORTANT' | 'NORMAL' | 'LOW';

export const CUSTOMER_IMPORTANCE_OPTIONS: EnumOption<CustomerImportanceValue>[] = [
  { value: 'VIP',       label: 'VIP',  tagType: 'danger'  },
  { value: 'IMPORTANT', get label() { return t('sales.customer_enum.customer_importance.important_label_a8cd9642aa48'); }, tagType: 'warning' },
  { value: 'NORMAL',    get label() { return t('sales.customer_enum.customer_importance.normal_label_de907d10df98'); }, tagType: 'info'    },
  { value: 'LOW',       get label() { return t('sales.customer_enum.customer_importance.low_label_aa9e366f68d3'); },   tagType: 'info'    },
];

// ==================== 客户来源渠道 (11 渠道) ====================

export type CustomerSourceValue =
  | 'EXHIBITION'
  | 'REFERRAL'
  | 'WEBSITE'
  | 'SEARCH_ENGINE'
  | 'WECHAT'
  | 'PHONE'
  | 'COLD_VISIT'
  | 'PLATFORM'
  | 'PARTNER'
  | 'REPEAT_PURCHASE'
  | 'OTHER';

export const CUSTOMER_SOURCE_OPTIONS: EnumOption<CustomerSourceValue>[] = [
  { value: 'EXHIBITION',      get label() { return t('sales.customer_enum.customer_source.exhibition_label_70ad91994620'); }           },
  { value: 'REFERRAL',        get label() { return t('sales.customer_enum.customer_source.referral_label_f3fe413cef0d'); }       },
  { value: 'WEBSITE',         get label() { return t('sales.customer_enum.customer_source.website_label_650738feecf7'); }           },
  { value: 'SEARCH_ENGINE',   get label() { return t('sales.customer_enum.customer_source.search_engine_label_82cbe72ab9d9'); }       },
  { value: 'WECHAT',          get label() { return t('sales.customer_enum.customer_source.wechat_label_81b430b69643'); }           },
  { value: 'PHONE',           get label() { return t('sales.customer_enum.customer_source.phone_label_bf8b5d378f01'); }           },
  { value: 'COLD_VISIT',      get label() { return t('sales.customer_enum.customer_source.cold_visit_label_1fb68098b248'); }           },
  { value: 'PLATFORM',        get label() { return t('sales.customer_enum.customer_source.platform_label_910887705c7a'); }           },
  { value: 'PARTNER',         get label() { return t('sales.customer_enum.customer_source.partner_label_b1a62b91bf0f'); }       },
  { value: 'REPEAT_PURCHASE', get label() { return t('sales.customer_enum.customer_source.repeat_purchase_label_61eed4fefcd9'); }     },
  { value: 'OTHER',           get label() { return t('sales.customer_enum.customer_source.other_label_d2909f1647e7'); }           },
];

// ==================== 开票类型 (Sprint 4 W2 S-INVOICE-CLIENT-1, 6 类) ====================

export type InvoiceTypeValue = 'NORMAL' | 'SPECIAL' | 'DIGITAL' | 'RECEIPT' | 'NONE' | 'OTHER';

export const INVOICE_TYPE_OPTIONS: EnumOption<InvoiceTypeValue>[] = [
  { value: 'NORMAL',  get label() { return t('sales.customer_enum.invoice_type.normal_label_55b8f1271a9e'); },   get description() { return t('sales.customer_enum.invoice_type.normal_description_853f7e0b0c00'); } },
  { value: 'SPECIAL', get label() { return t('sales.customer_enum.invoice_type.special_label_fa948e7f7c6e'); }, get description() { return t('sales.customer_enum.invoice_type.special_description_c9a9835d1447'); } },
  { value: 'DIGITAL', get label() { return t('sales.customer_enum.invoice_type.digital_label_27f6b5e6dbbb'); },     get description() { return t('sales.customer_enum.invoice_type.digital_description_7cee3a981801'); } },
  { value: 'RECEIPT', get label() { return t('sales.customer_enum.invoice_type.receipt_label_f1bd7f7711b0'); },       get description() { return t('sales.customer_enum.invoice_type.receipt_description_944eb51e4521'); } },
  { value: 'NONE',    get label() { return t('sales.customer_enum.invoice_type.none_label_b424784cb9bd'); },     get description() { return t('sales.customer_enum.invoice_type.none_description_e3936004f8b8'); } },
  { value: 'OTHER',   get label() { return t('sales.customer_enum.invoice_type.other_label_d2909f1647e7'); },       get description() { return t('sales.customer_enum.invoice_type.other_description_281a1c8822bd'); } },
];

// ==================== Helpers ====================

const STATUS_LABEL_MAP = new Map(CUSTOMER_STATUS_OPTIONS.map(o => [o.value, o]));
const IMPORTANCE_LABEL_MAP = new Map(CUSTOMER_IMPORTANCE_OPTIONS.map(o => [o.value, o]));
const SOURCE_LABEL_MAP = new Map(CUSTOMER_SOURCE_OPTIONS.map(o => [o.value, o]));
const INVOICE_TYPE_LABEL_MAP = new Map(INVOICE_TYPE_OPTIONS.map(o => [o.value, o]));

export function getCustomerStatusOption(value?: string | null): EnumOption<CustomerStatusValue> | undefined {
  return value ? STATUS_LABEL_MAP.get(value as CustomerStatusValue) : undefined;
}

export function getCustomerImportanceOption(value?: string | null): EnumOption<CustomerImportanceValue> | undefined {
  return value ? IMPORTANCE_LABEL_MAP.get(value as CustomerImportanceValue) : undefined;
}

export function getCustomerSourceOption(value?: string | null): EnumOption<CustomerSourceValue> | undefined {
  return value ? SOURCE_LABEL_MAP.get(value as CustomerSourceValue) : undefined;
}

export function getInvoiceTypeOption(value?: string | null): EnumOption<InvoiceTypeValue> | undefined {
  return value ? INVOICE_TYPE_LABEL_MAP.get(value as InvoiceTypeValue) : undefined;
}
