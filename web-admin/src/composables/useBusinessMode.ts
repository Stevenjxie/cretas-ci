import { useT } from '@/i18n-pilot/useT';
/**
 * 餐饮/工厂双模式 composable
 * 根据工厂类型自动切换术语
 */
import { computed } from 'vue';
import { useAuthStore } from '@/store/modules/auth';

const { t: localize } = useT();

export type BusinessMode = 'FACTORY' | 'RESTAURANT' | 'HEADQUARTERS';

const FACTORY_LABELS = {
  get rawMaterial() { return localize('common.usebusinessmode.factory_rawmaterial_95ad52ead511'); },
  get product() { return localize('common.usebusinessmode.factory_product_55bf161cae0a'); },
  get purchase() { return localize('common.usebusinessmode.factory_purchase_6e098153a586'); },
  get sales() { return localize('common.usebusinessmode.factory_sales_f04b061471b1'); },
  get transfer() { return localize('common.usebusinessmode.factory_transfer_aa967b319af6'); },
  get supplier() { return localize('common.usebusinessmode.factory_supplier_033ed5945254'); },
  get customer() { return localize('common.usebusinessmode.factory_customer_ad4af312dbc2'); },
  get warehouse() { return localize('common.usebusinessmode.factory_warehouse_89b2ecbe1f09'); },
  get production() { return localize('common.usebusinessmode.factory_production_76ab7d3b41f2'); },
  get batch() { return localize('common.usebusinessmode.factory_batch_c675b0572236'); },
  get delivery() { return localize('common.usebusinessmode.factory_delivery_798568c9035a'); },
  get receive() { return localize('common.usebusinessmode.factory_receive_f4c5c6e23dd4'); },
  get inventory() { return localize('common.usebusinessmode.factory_inventory_780c5fd5b105'); },
  get finishedGoods() { return localize('common.usebusinessmode.factory_finishedgoods_ddd5c23f7b9e'); },
  get purchaseOrder() { return localize('common.usebusinessmode.factory_purchaseorder_f000dd828332'); },
  get salesOrder() { return localize('common.usebusinessmode.factory_salesorder_68bd4b5a1bf2'); },
} as const;

const RESTAURANT_LABELS = {
  get rawMaterial() { return localize('common.usebusinessmode.restaurant_rawmaterial_1f492c077cd4'); },
  get product() { return localize('common.usebusinessmode.restaurant_product_5bf353d5daf8'); },
  get purchase() { return localize('common.usebusinessmode.restaurant_purchase_e28310e3ca25'); },
  get sales() { return localize('common.usebusinessmode.restaurant_sales_89edd91b63f0'); },
  get transfer() { return localize('common.usebusinessmode.restaurant_transfer_aa967b319af6'); },
  get supplier() { return localize('common.usebusinessmode.restaurant_supplier_13e43251e905'); },
  get customer() { return localize('common.usebusinessmode.restaurant_customer_d3e276c831bf'); },
  get warehouse() { return localize('common.usebusinessmode.restaurant_warehouse_cf828426cf3e'); },
  get production() { return localize('common.usebusinessmode.restaurant_production_e96be015e591'); },
  get batch() { return localize('common.usebusinessmode.restaurant_batch_78411f86a2ae'); },
  get delivery() { return localize('common.usebusinessmode.restaurant_delivery_a662b954e297'); },
  get receive() { return localize('common.usebusinessmode.restaurant_receive_7acb62b7d929'); },
  get inventory() { return localize('common.usebusinessmode.restaurant_inventory_780c5fd5b105'); },
  get finishedGoods() { return localize('common.usebusinessmode.restaurant_finishedgoods_9aa1d1ee9039'); },
  get purchaseOrder() { return localize('common.usebusinessmode.restaurant_purchaseorder_5afc608306b2'); },
  get salesOrder() { return localize('common.usebusinessmode.restaurant_salesorder_c5e3e0393aff'); },
} as const;

export type LabelKey = keyof typeof FACTORY_LABELS;

export function useBusinessMode() {
  const authStore = useAuthStore();

  const factoryType = computed(() => {
    const user = authStore.user;
    if (!user) return 'FACTORY';
    // factoryType stored in user.factoryUser after login
    return (user as Record<string, unknown>).factoryType as string || 'FACTORY';
  });

  const mode = computed<BusinessMode>(() => {
    const t = factoryType.value;
    if (t === 'RESTAURANT' || t === 'CENTRAL_KITCHEN') return 'RESTAURANT';
    if (t === 'HEADQUARTERS') return 'HEADQUARTERS';
    return 'FACTORY';
  });

  const isFactory = computed(() => mode.value === 'FACTORY');
  const isRestaurant = computed(() => mode.value === 'RESTAURANT');
  const isHeadquarters = computed(() => mode.value === 'HEADQUARTERS');

  const labels = computed(() => {
    return mode.value === 'RESTAURANT' ? RESTAURANT_LABELS : FACTORY_LABELS;
  });

  function label(key: LabelKey): string {
    return labels.value[key];
  }

  return {
    mode,
    isFactory,
    isRestaurant,
    isHeadquarters,
    labels,
    label,
  };
}
