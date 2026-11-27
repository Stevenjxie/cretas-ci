<!--
  Sprint 5 F-1 (MVP stub): tab 17 邮件列表 (HJ R-HJ Round 13 §1 item 17).

  现状: stub UI 展示 mock 邮件清单结构 + R5 next-action (跳跟踪记录).
  Backend: Sprint 6 wire to /api/mobile/{factoryId}/sales/customer-emails + IMAP/Exchange 集成.

  防呆 R2: header 含 客户名 + 编号.
  防呆 R5: 不 dead-end — "去跟踪记录手工补录" button.
-->
<template>
  <div class="emails-tab">
    <div class="header">
      <span class="title">
        {{ t('sales.customers_detail_tabs_emailstab.text_39cbc5a75be0') }}
        <UBadge variant="soft" v-if="customer" color="info" size="sm" class="ctx">
          {{ customer.name }}{{ customer.customerCode ? ` (${customer.customerCode})` : '' }}
        </UBadge>
      </span>
      <CompatButton :icon="Message" type="primary" disabled @click="onSendAttempt">
        {{ t('sales.customers_detail_tabs_emailstab.action_be59ab18211b') }}
      </CompatButton>
    </div>

    <CompatAlert
      :title="t('sales.customers_detail_tabs_emailstab.title_0226957d0a41')"
      type="warning"
      :closable="false"
      show-icon
      class="banner"
    >
      <p>
        {{ t('sales.customers_detail_tabs_emailstab.text_ad34a7689a69') }}
      </p>
      <ul>
        <li>{{ t('sales.customers_detail_tabs_emailstab.text_98777bf97951') }}</li>
        <li>{{ t('sales.customers_detail_tabs_emailstab.text_e52ce7911584') }}</li>
        <li>{{ t('sales.customers_detail_tabs_emailstab.text_e5c281a92373') }}</li>
      </ul>
      <p class="hint">
        {{ t('sales.customers_detail_tabs_emailstab.text_a84c907e11bd') }}
      </p>
    </CompatAlert>

    <CompatEmpty :description="t('sales.customers_detail_tabs_emailstab.description_ffb6d4e820ce')" :image-size="80" class="empty">
      <UButton color="primary" @click="goTracking">{{ t('sales.customers_detail_tabs_emailstab.action_bec582e5fb2d') }}</UButton>
    </CompatEmpty>
  </div>
</template>

<script setup lang="ts">
import { CompatAlert, CompatButton, CompatEmpty } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { Message } from '@element-plus/icons-vue';

import { useRouter, useRoute } from 'vue-router';
import type { Customer } from '@/api/customer';

defineProps<{
  customerId: string;
  customer: Customer | null;
}>();

const router = useRouter();
const route = useRoute();

function onSendAttempt() {
  // 4 位一体: sticky + 后端 message 风格 + next action
  ElMessage({
    message: t('sales.customers_detail_tabs_emailstab.message_b27b5a6c8f6d'),
    type: 'warning',
    duration: 0,
    showClose: true,
  });
}

function goTracking() {
  router.replace({
    name: 'SalesCustomerDetail',
    params: { id: route.params.id },
    query: { ...route.query, tab: 'tracking' },
  });
}
</script>

<style scoped>
.emails-tab {
  padding: 8px 0;
}
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.title {
  font-size: 14px;
  color: var(--el-text-color-secondary);
}
.ctx {
  margin-left: 8px;
}
.banner {
  margin-bottom: 16px;
}
.banner ul {
  margin: 4px 0 8px 20px;
  font-size: 13px;
}
.banner .hint {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
.empty {
  padding: 24px 0;
}
</style>
