<script setup lang="ts">
import { CompatAlert, CompatDatePicker } from '@/components/compat';

import { ref, onMounted, computed } from 'vue';
import { missingAmount, money, reportErrorText } from './reportFormat';
import { i18n } from '@/i18n';
import { fetchDailyReport, type DailyReport } from '@/api/salesPreset';
import { toDateString } from '@/utils/dateFormat';

const { t } = i18n.global;

const data = ref<DailyReport | null>(null);
/** 后端按价格权限去掉了金额: 金额不显示, 计数照常 */
const amountsHidden = computed(() => {
  const report = data.value;
  return !!report && (report.amountsHidden === true || missingAmount(report));
});
const loading = ref(false);
const error = ref<string | null>(null);
const selectedDate = ref<string>(toDateString(new Date()));

async function load(): Promise<void> {
  loading.value = true;
  error.value = null;
  try {
    const res = await fetchDailyReport(selectedDate.value);
    data.value = res?.data;
  } catch (e) {
    error.value = reportErrorText(e);
    data.value = null;
  } finally {
    loading.value = false;
  }
}

onMounted(load);
</script>

<template>
  <div class="daily-report">
    <div class="header">
      <h2>销售额日报</h2>
      <div class="filter">
        <CompatDatePicker
          v-model="selectedDate"
          type="date"
          value-format="YYYY-MM-DD"
          @change="load"
        />
      </div>
    </div>

    <CompatAlert v-if="error" :title="error" type="error" :closable="false" show-icon style="margin-bottom: 16px" />

    <CompatAlert
      v-if="amountsHidden"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
      data-testid="amounts-hidden-note"
      :title="t('common.dashboard.amountsHidden')"
    />

    <div v-loading="loading" class="kpi-grid" v-if="data">
      <UCard class="kpi">
        <div class="label">日期</div>
        <div class="value">{{ data.date }}</div>
      </UCard>
      <UCard class="kpi">
        <div class="label">订单数</div>
        <div class="value">{{ data.orderCount }}</div>
      </UCard>
      <UCard v-if="amountsHidden" class="kpi">
        <div class="label">{{ t('common.dashboard.procurement.amountsHidden') }}</div>
        <div class="value">—</div>
      </UCard>
      <template v-else>
      <UCard class="kpi primary">
        <div class="label">含税销售额</div>
        <div class="value">{{ money(data.totalAmountWithTax) }}</div>
      </UCard>
      <UCard class="kpi">
        <div class="label">未税金额</div>
        <div class="value">{{ money(data.taxableAmount) }}</div>
      </UCard>
      <UCard class="kpi">
        <div class="label">税额</div>
        <div class="value">{{ money(data.taxAmount) }}</div>
      </UCard>
      <UCard class="kpi success">
        <div class="label">已收款</div>
        <div class="value">{{ money(data.paid) }}</div>
      </UCard>
      <UCard class="kpi warning">
        <div class="label">未收款</div>
        <div class="value">{{ money(data.unpaid) }}</div>
      </UCard>
      </template>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.daily-report {
  padding: 16px;
  .header {
    display: flex;
    justify-content: space-between;
    align-items: center;
    margin-bottom: 24px;
    h2 { margin: 0; }
  }
  .kpi-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
    gap: 16px;
  }
  .kpi {
    .label { color: #909399; font-size: 13px; margin-bottom: 8px; }
    .value { font-size: 22px; font-weight: 600; }
    &.primary .value { color: var(--cs-primary); }
    &.success .value { color: #67c23a; }
    &.warning .value { color: #e6a23c; }
  }
}
</style>
