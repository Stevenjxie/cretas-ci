<!--
  Sprint 4 W1 S-CUSTOMER-TAB-1: tab 14 收件地址 (current).
  显示 Customer.shippingAddress + billingAddress (current single field).
  History 暂未实现 (entity 没有 audit log fields for address changes), 见 spec drift list.
  编辑跳转客户主编辑页 (避免重复表单实现).
-->
<template>
  <div class="ship-addr-tab">
    <div class="toolbar">
      <span class="title">{{ t('sales.customers_detail_tabs_shippingaddresstab.text_e916ed880391') }}</span>
      <UButton color="primary" variant="outline" @click="goEdit">{{ t('sales.customers_detail_tabs_shippingaddresstab.action_b6247e815021') }}</UButton>
    </div>

    <CompatDescriptions :column="1" border size="default">
      <CompatDescriptionsItem :label="t('sales.customers_detail_tabs_shippingaddresstab.label_b84b2b30c3d1')">
        <span v-if="customer?.shippingAddress">{{ customer.shippingAddress }}</span>
        <UBadge variant="soft" v-else color="info" size="sm">{{ t('sales.customers_detail_tabs_shippingaddresstab.text_7f05190592e5') }}</UBadge>
      </CompatDescriptionsItem>
      <CompatDescriptionsItem :label="t('sales.customers_detail_tabs_shippingaddresstab.label_75bd433efe79')">
        <span v-if="customer?.billingAddress">{{ customer.billingAddress }}</span>
        <UBadge variant="soft" v-else color="info" size="sm">{{ t('sales.customers_detail_tabs_shippingaddresstab.text_7f05190592e5') }}</UBadge>
      </CompatDescriptionsItem>
      <CompatDescriptionsItem :label="t('sales.customers_detail_tabs_shippingaddresstab.label_c6b032ab46eb')">
        {{ customer?.contactPhone || customer?.phone || '—' }}
      </CompatDescriptionsItem>
      <CompatDescriptionsItem :label="t('sales.customers_detail_tabs_shippingaddresstab.label_b9e9412fb959')">
        {{ customer?.contactName || customer?.contactPerson || '—' }}
      </CompatDescriptionsItem>
    </CompatDescriptions>

    <CompatAlert
      type="info"
      :closable="false"
      style="margin-top: 16px"
      :title="t('sales.customers_detail_tabs_shippingaddresstab.title_47a38047268d')"
    />
  </div>
</template>

<script setup lang="ts">
import { CompatAlert, CompatDescriptions, CompatDescriptionsItem } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { useRouter } from 'vue-router';
import type { Customer } from '@/api/customer';

const props = defineProps<{
  customerId: string;
  customer: Customer | null;
}>();

const router = useRouter();

function goEdit() {
  router.push({
    path: '/sales/customers',
    query: { edit: props.customerId },
  });
}
</script>

<style scoped>
.ship-addr-tab { padding: 8px 0; }
.toolbar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; }
.toolbar .title { font-size: 14px; color: var(--el-text-color-secondary); }
</style>
