<script setup lang="ts">
import { ref, onMounted, computed } from 'vue';
import { money, reportErrorText } from './reportFormat';
import { i18n } from '@/i18n';
import { fetchMonthlyReport, type MonthlyReport } from '@/api/salesPreset';

const { t } = i18n.global;

const data = ref<(MonthlyReport & { amountsHidden?: boolean }) | null>(null);
/** 后端按价格权限去掉了金额: 金额不显示, 计数照常 */
const amountsHidden = computed(() => data.value?.amountsHidden === true);
const loading = ref(false);
const error = ref<string | null>(null);
const now = new Date();
const selectedMonth = ref<string>(`${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`);

async function load(): Promise<void> {
  loading.value = true;
  error.value = null;
  try {
    const res = await fetchMonthlyReport(selectedMonth.value);
    data.value = res?.data;
  } catch (e) {
    error.value = reportErrorText(e);
    data.value = null;
  } finally {
    loading.value = false;
  }
}

const dailyTable = computed(() => data.value?.daily ?? []);

onMounted(load);
</script>

<template>
  <div class="monthly-report">
    <div class="header">
      <h2>销售额月报</h2>
      <el-date-picker
        v-model="selectedMonth"
        type="month"
        value-format="YYYY-MM"
        @change="load"
      />
    </div>

    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon style="margin-bottom: 16px" />

    <el-alert
      v-if="amountsHidden"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
      data-testid="amounts-hidden-note"
      :title="t('common.dashboard.amountsHidden')"
    />

    <div v-loading="loading" class="kpi-grid" v-if="data">
      <el-card>
        <div class="label">月份</div><div class="value">{{ data.yearMonth }}</div>
      </el-card>
      <el-card>
        <div class="label">订单数</div><div class="value">{{ data.orderCount }}</div>
      </el-card>
      <template v-if="!amountsHidden">
      <el-card>
        <div class="label">含税销售额</div><div class="value primary">{{ money(data.totalAmountWithTax) }}</div>
      </el-card>
      <el-card>
        <div class="label">未税金额</div><div class="value">{{ money(data.taxableAmount) }}</div>
      </el-card>
      <el-card>
        <div class="label">税额</div><div class="value">{{ money(data.taxAmount) }}</div>
      </el-card>
      <el-card>
        <div class="label">已收款</div><div class="value success">{{ money(data.paid) }}</div>
      </el-card>
      <el-card>
        <div class="label">未收款</div><div class="value warning">{{ money(data.unpaid) }}</div>
      </el-card>
      </template>
    </div>

    <el-card v-if="dailyTable.length" class="daily-table">
      <h4>按日明细</h4>
      <el-table :data="dailyTable" stripe size="small">
        <el-table-column prop="date" label="日期" width="120" />
        <el-table-column prop="orderCount" label="订单数" width="90" />
        <template v-if="!amountsHidden">
        <el-table-column label="未税金额" width="140">
          <template #default="{ row }">{{ money(row.taxableAmount) }}</template>
        </el-table-column>
        <el-table-column label="含税销售额" width="140">
          <template #default="{ row }">{{ money(row.totalAmountWithTax) }}</template>
        </el-table-column>
        <el-table-column label="税额" width="120">
          <template #default="{ row }">{{ money(row.taxAmount) }}</template>
        </el-table-column>
        </template>
      </el-table>
    </el-card>
  </div>
</template>

<style lang="scss" scoped>
.monthly-report {
  padding: 16px;
  .header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 24px; h2 { margin: 0; } }
  .kpi-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
    gap: 16px;
    margin-bottom: 24px;
    .label { color: #909399; font-size: 13px; margin-bottom: 6px; }
    .value { font-size: 20px; font-weight: 600; }
    .primary { color: var(--cs-primary); }
    .success { color: #67c23a; }
    .warning { color: #e6a23c; }
  }
  .daily-table h4 { margin: 0 0 12px 0; }
}
</style>
