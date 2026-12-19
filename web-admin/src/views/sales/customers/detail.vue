<!--
  Sprint 4 W1 S-CUSTOMER-TAB-1: 客户档案 360° detail view.
  Sprint 5 F-1: 17 HJ named tab 对齐 (R-HJ Round 13 §1) — 4 缺中 2 真组件 stub (audio/email)
                + 2 spec backlog (wechat/call, see docs/superpowers/specs/2026-05-19-customer-17tab-spec.md)

  21 tabs:
    - 14 真做 (lazy via defineAsyncComponent) — incl Sprint 5 F-1 audio/email stub
    - 1 integration: priceMemory (Chat B S-PRICE-1, internal fallback to PlaceholderTab)
    - 6 defer placeholder (R5 next-action button per fool-proof-design.md)

  Route: /sales/customers/:id?tab=N (flat, browser back to list, URL bookmarkable)
  Lazy load: defineAsyncComponent + KeepAlive (切回不重 fetch; per-tab refresh button manual)
  RBAC mask: canViewPrice (permission store) — applied per含价格 tab
  防呆: R2 (CustomerHeader sticky context) + R5 (8 defer + 1 integration next-action)
-->
<template>
  <div class="customer-detail">
    <div class="customer-detail-nav">
      <CompatButton :icon="ArrowLeft" @click="goBackCustomerList">{{ t('sales.customers_detail.action_90bf51f99f42') }}</CompatButton>
      <CompatBreadcrumb separator="/">
        <CompatBreadcrumbItem><button class="breadcrumb-link" @click="goBackCustomerList">{{ t('sales.customers_detail.text_38840bfead29') }}</button></CompatBreadcrumbItem>
        <CompatBreadcrumbItem>{{ customer?.name || t('sales.customers_detail.text_c1bfe0881fba') }}</CompatBreadcrumbItem>
      </CompatBreadcrumb>
    </div>
    <CustomerHeader
      :customer="customer"
      :loading="customerLoading"
      :assigned-sales-user-name="assignedSalesUserName"
      :latest-order-salesperson="latestOrderSalesperson"
    />

    <nav class="customer-tab-groups" :aria-label="t('sales.customer_detail_groups.label')">
      <button
        v-for="group in TAB_GROUPS"
        :key="group.key"
        type="button"
        class="customer-tab-group"
        :class="{ active: activeGroup === group.key }"
        :aria-current="activeGroup === group.key ? 'page' : undefined"
        @click="selectGroup(group.key)"
      >{{ group.label }}</button>
    </nav>
    <CompatTabs
      v-model="activeTab"
      class="business-tabs"
      @tab-change="onTabChange"
    >
      <CompatTabPane
        v-for="t in visibleTabDefs"
        :key="t.key"
        :name="t.key"
        :label="t.label"
      >
        <KeepAlive>
          <component
            v-if="t.component && customer"
            :is="t.component"
            :customer-id="customerId"
            :customer="customer"
            @changed="refreshCustomer"
          />
          <PlaceholderTab
            v-else-if="!t.component"
            :tab-name="t.label"
            :status="t.status || '功能开发中'"
            :workaround-hint="t.workaround"
            :action-text="t.actionText"
            :action-tab-key="t.actionTabKey"
          />
        </KeepAlive>
      </CompatTabPane>
    </CompatTabs>
  </div>
</template>

<script setup lang="ts">
import { CompatBreadcrumb, CompatBreadcrumbItem, CompatButton, CompatTabPane, CompatTabs } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, computed, onMounted, watch, defineAsyncComponent, type Component } from 'vue';
import { useRoute, useRouter } from 'vue-router';

import { ArrowLeft } from '@element-plus/icons-vue';
import { useAuthStore } from '@/store/modules/auth';
import { storeToRefs } from 'pinia';
import { getCustomer, type Customer } from '@/api/customer';
import CustomerHeader from './detail/CustomerHeader.vue';
import { get } from '@/api/request';
import { latestOrderSalesperson as pickLatestOrderSalesperson, type OrderSalespersonRow } from './detail/latestOrderSalesperson';
import PlaceholderTab from './detail/tabs/PlaceholderTab.vue';

interface TabDef {
  key: string;
  label: string;
  component?: Component;
  // R5 fields (defer/integration tabs)
  status?: string;
  workaround?: string;
  actionText?: string;
  actionTabKey?: string;
}

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const { factoryId } = storeToRefs(authStore);

const customerId = computed(() => route.params.id as string);
const activeTab = ref<string>((route.query.tab as string) || 'tracking');
const customerListTarget = computed(() => {
  const from = String(route.query.from || '');
  return /^\/sales\/customers(?:\?|$)/.test(from) ? from : '/sales/customers';
});

type CustomerTabGroup = 'contact' | 'documents' | 'other';
const TAB_GROUPS: ReadonlyArray<{ key: CustomerTabGroup; label: string }> = [
  { key: 'contact', label: t('sales.customer_detail_groups.contact') },
  { key: 'documents', label: t('sales.customer_detail_groups.documents') },
  { key: 'other', label: t('sales.customer_detail_groups.other') },
];

function goBackCustomerList(): void {
  if (window.history.state?.back === customerListTarget.value) {
    router.back();
    return;
  }
  void router.replace(customerListTarget.value);
}

const customer = ref<Customer | null>(null);
const customerLoading = ref(false);
// 业务员姓名占位 — Phase D9 wire to user lookup or backend join
const assignedSalesUserName = ref<string>('');
// 档案未分配业务员时的回退: 最近订单上的业务员 (另一套数据, 见 latestOrderSalesperson.ts)
const latestOrderSalesperson = ref<string | null>(null);

async function loadLatestOrderSalesperson() {
  if (!factoryId.value || customer.value?.assignedSalesUserId) return;
  try {
    const res = await get<{ content: OrderSalespersonRow[] }>(`/${factoryId.value}/sales/orders/by-customer`, {
      params: { customerId: customerId.value, page: 1, size: 20 },
    });
    latestOrderSalesperson.value = res.success && res.data ? pickLatestOrderSalesperson(res.data.content) : null;
  } catch {
    latestOrderSalesperson.value = null; // 读不到就保持「未分配」, 不凑数
  }
}

// 21 tab matrix (spec §3) — Phase B wires 12 real tab components as null (lazy in Phase D).
// 8 defer + 1 integration (priceMemory) have R5 next-action to tracking/quotes/returns.
const TAB_DEFS: TabDef[] = [
  // 1 — real
  { key: 'tracking', label: t('sales.customers_detail.label_507a7692b9dc'),
    component: defineAsyncComponent(() => import('./detail/tabs/TrackingTab.vue')) },
  // 2 — real (Sprint 6 W2-C-1: 微信手工补录 backend + UI)
  { key: 'wechat', label: t('sales.customers_detail.label_f50f1b1297a2'),
    component: defineAsyncComponent(() => import('./detail/tabs/WechatRecordsTab.vue')) },
  // 3-6 — defer (R5 → tracking)
  { key: 'call', label: t('sales.customers_detail.label_58a32667af6d'),
    status: '暂未对接呼叫中心', workaround: '当前请用「跟踪记录」tab 手工补录',
    actionText: '去跟踪记录', actionTabKey: 'tracking' },
  { key: 'sms', label: t('sales.customers_detail.label_1dfb27ddb1b5'),
    status: '尚未开放', workaround: '当前请用「跟踪记录」tab 手工补录',
    actionText: '去跟踪记录', actionTabKey: 'tracking' },
  // Sprint 6 W2-C-2 (2026-05-20): 通话记录 + 录音 backend wired (CallRecord entity + OSS + Whisper async).
  { key: 'audio', label: t('sales.customers_detail.label_87870334f933'),
    component: defineAsyncComponent(() => import('./detail/tabs/AudioRecordingsTab.vue')) },
  { key: 'email', label: t('sales.customers_detail.label_39cbc5a75be0'),
    component: defineAsyncComponent(() => import('./detail/tabs/EmailsTab.vue')) },
  // 7-10 — real
  { key: 'orders', label: t('sales.customers_detail.label_1fa1f762cd49'),
    component: defineAsyncComponent(() => import('./detail/tabs/OrdersTab.vue')) },
  { key: 'samples', label: t('sales.customers_detail.label_9b82d5542c17'),
    component: defineAsyncComponent(() => import('./detail/tabs/SamplesTab.vue')) },
  { key: 'quotes', label: t('sales.customers_detail.label_9b563ffc4827'),
    component: defineAsyncComponent(() => import('./detail/tabs/QuotesTab.vue')) },
  { key: 'products', label: t('sales.customers_detail.label_aea82737cc01'),
    component: defineAsyncComponent(() => import('./detail/tabs/ProductsTab.vue')) },
  // 11-12 — defer (R5 → tracking, CRM modules pending)
  { key: 'campaign', label: t('sales.customers_detail.label_b07b3c02ac95'),
    status: 'CRM 模块尚未开放', workaround: '当前请在「跟踪记录」记录活动',
    actionText: '去跟踪记录', actionTabKey: 'tracking' },
  { key: 'opportunity', label: t('sales.customers_detail.label_09247af659ed'),
    status: '尚未开放', workaround: '当前请在「跟踪记录」记录商机',
    actionText: '去跟踪记录', actionTabKey: 'tracking' },
  // 13-14 — real
  { key: 'itemStats', label: t('sales.customers_detail.label_ebd6d40fcbdf'),
    component: defineAsyncComponent(() => import('./detail/tabs/ItemStatsTab.vue')) },
  { key: 'shipAddr', label: t('sales.customers_detail.label_b84b2b30c3d1'),
    component: defineAsyncComponent(() => import('./detail/tabs/ShippingAddressTab.vue')) },
  // 15-17 — real
  { key: 'invoices', label: t('sales.customers_detail.label_fb1c448c5346'),
    component: defineAsyncComponent(() => import('./detail/tabs/InvoicesTab.vue')) },
  { key: 'payments', label: t('sales.customers_detail.label_f24d697e58cc'),
    component: defineAsyncComponent(() => import('./detail/tabs/PaymentsTab.vue')) },
  { key: 'returns', label: t('sales.customers_detail.label_28ea9851fa65'),
    component: defineAsyncComponent(() => import('./detail/tabs/ReturnsTab.vue')) },
  // 18 — defer (R5 → returns)
  { key: 'aftersales', label: t('sales.customers_detail.label_0787a8b9c281'),
    status: '尚未开放', workaround: '当前请用「退货」tab 处理售后退货',
    actionText: '去退货', actionTabKey: 'returns' },
  // 19 — integration fallback (Chat B S-PRICE-1 pending; internal placeholder)
  { key: 'priceMemory', label: t('sales.customers_detail.label_0f4371a7a9cf'),
    component: defineAsyncComponent(() => import('./detail/tabs/PriceMemoryTab.vue')) },
  // 20-21 — real (Phase D7, D5)
  { key: 'salesUserHist', label: t('sales.customers_detail.label_3e16054f2269'),
    component: defineAsyncComponent(() => import('./detail/tabs/SalesUserHistoryTab.vue')) },
  { key: 'attachments', label: t('sales.customers_detail.label_41e9fdbcc044'),
    component: defineAsyncComponent(() => import('./detail/tabs/AttachmentsTab.vue')) },
];

const TAB_GROUP_BY_KEY: Record<string, CustomerTabGroup> = {
  tracking: 'contact', wechat: 'contact', call: 'contact', sms: 'contact', audio: 'contact', email: 'contact',
  orders: 'documents', samples: 'documents', quotes: 'documents', products: 'documents', invoices: 'documents', payments: 'documents', returns: 'documents',
  campaign: 'other', opportunity: 'other', itemStats: 'other', shipAddr: 'other', aftersales: 'other', priceMemory: 'other', salesUserHist: 'other', attachments: 'other',
};
const activeGroup = computed<CustomerTabGroup>(() => TAB_GROUP_BY_KEY[activeTab.value] || 'contact');
const visibleTabDefs = computed(() => TAB_DEFS.filter((tab) => TAB_GROUP_BY_KEY[tab.key] === activeGroup.value));

function selectGroup(group: CustomerTabGroup): void {
  const firstTab = TAB_DEFS.find((tab) => TAB_GROUP_BY_KEY[tab.key] === group);
  if (!firstTab) return;
  activeTab.value = firstTab.key;
  void router.replace({ query: { ...route.query, tab: firstTab.key } });
}

function onTabChange(key: string | number) {
  router.replace({
    query: { ...route.query, tab: String(key) },
  });
}

// React to URL query change (back/forward button)
watch(
  () => route.query.tab,
  (newKey) => {
    if (newKey && typeof newKey === 'string' && newKey !== activeTab.value) {
      activeTab.value = newKey;
    }
  },
);

async function refreshCustomer() {
  if (!factoryId.value || !customerId.value) return;
  try {
    customer.value = await getCustomer(factoryId.value, customerId.value);
  } catch (e) {
    console.warn('[CustomerDetail] refresh failed:', e);
  }
}

onMounted(async () => {
  if (!customerId.value) {
    ElMessage.error(t('sales.customers_detail.message_787bc7b7becb'));
    router.replace(customerListTarget.value);
    return;
  }
  if (!factoryId.value) {
    ElMessage.error(t('sales.customers_detail.message_e2643a0594be'));
    return;
  }
  customerLoading.value = true;
  try {
    customer.value = await getCustomer(factoryId.value, customerId.value);
    // assignedSalesUserName resolved in Phase D9 via /users/{id} lookup or backend join
    void loadLatestOrderSalesperson();
  } catch (e: any) {
    const status = e?.code || e?.response?.status;
    const msg = e?.message || e?.response?.data?.message || '加载失败';
    if (status === 404) {
      ElMessage.error(t('sales.customers_detail.message_a3d9d46a3fe9'));
      router.replace(customerListTarget.value);
    } else if (status === 403) {
      ElMessage({
        message: t('sales.customers_detail.message_e609fed215c8'),
        type: 'error',
        duration: 0,
        showClose: true,
      });
      router.replace(customerListTarget.value);
    } else {
      // 4 位一体: backend message + sticky
      ElMessage({
        message: msg,
        type: 'error',
        duration: 0,
        showClose: true,
      });
    }
    console.error('[CustomerDetail] getCustomer failed:', e);
  } finally {
    customerLoading.value = false;
  }
});
</script>

<style scoped>
.customer-detail-nav {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 12px;
}
.breadcrumb-link {
  border: 0;
  padding: 0;
  color: var(--el-color-primary);
  background: transparent;
  cursor: pointer;
  font: inherit;
}
.breadcrumb-link:hover { text-decoration: underline; }
.customer-detail {
  padding: 16px;
}
.business-tabs {
  background: var(--el-bg-color);
  padding: 16px;
  border-radius: 4px;
}
/* Keep the customer tab names intact without changing tabs inside a panel. */
.business-tabs :deep(> [role="tablist"]) {
  flex-wrap: wrap;
  row-gap: 4px;
}
.business-tabs :deep(> [role="tablist"] > [role="tab"]) {
  flex: 0 0 auto;
  max-width: 100%;
}
.business-tabs :deep(> [role="tablist"] > [role="tab"] > [data-slot="label"]) {
  white-space: normal;
  overflow-wrap: anywhere;
  text-overflow: clip;
}
/* The shared sliding indicator only tracks horizontal movement. */
.business-tabs :deep(> [role="tablist"] > [data-slot="indicator"]) {
  display: none;
}
.business-tabs :deep(> [role="tablist"] > [aria-selected="true"]) {
  box-shadow: inset 0 -2px currentColor;
}
.customer-tab-groups {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 0 0 10px;
  padding: 4px;
  border-bottom: 1px solid var(--el-border-color-light);
}
.customer-tab-group {
  border: 0;
  border-radius: 6px;
  padding: 8px 16px;
  color: var(--el-text-color-secondary);
  background: transparent;
  cursor: pointer;
  font: inherit;
}
.customer-tab-group:hover,
.customer-tab-group.active {
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
</style>
