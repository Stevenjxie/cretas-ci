<!--
  Sprint 4 W1 S-CUSTOMER-TAB-1: tab 8 样品单 (customer 维度).

  Spec drift #6: ProductSample 实体没有 customerId 字段 (链 rd_request_id → RDRequest),
  Phase C 跳过未提供 /by-customer endpoint. 本 tab 暂渲染 placeholder 提示用户.

  防呆 R5: 给 next-action 跳到通用 samples 页 (web-admin/src/views/sales/customer-tracking 没有
  全样品页, 给 next-action 到 /sales/customers list 退路).
-->
<template>
  <div class="samples-tab">
    <CompatEmpty :image-size="120">
      <template #description>
        <p class="title">{{ t('sales.customers_detail_tabs_samplestab.text_4194ec821648') }}</p>
        <p class="hint">
          {{ t('sales.customers_detail_tabs_samplestab.text_0d6cb12d8718') }}
        </p>
        <p class="hint">{{ t('sales.customers_detail_tabs_samplestab.text_d27fd13ec07d') }}</p>
      </template>
      <UButton color="primary" variant="outline" disabled>{{ t('sales.customers_detail_tabs_samplestab.action_483dc2130bcc') }}</UButton>
    </CompatEmpty>
  </div>
</template>

<script setup lang="ts">
import { CompatEmpty } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

defineProps<{
  customerId: string;
}>();
</script>

<style scoped>
.samples-tab {
  padding: 48px 16px;
}
.title {
  font-size: 16px;
  margin-bottom: 8px;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin: 4px 0;
  max-width: 480px;
}
</style>
