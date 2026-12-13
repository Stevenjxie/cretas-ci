<script setup lang="ts">
import { CompatButton, CompatDatePicker, CompatOption, CompatSelect, CompatTabPane, CompatTable, CompatTableColumn, CompatTabs, CompatTag } from '@/components/compat';

import { ref, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { isRoleAllowedForRoute } from '@/router/guards';
import { isRouteReachable } from '@/views/workflow/approvalDocReach';
import { get } from '@/api/request';
import { useT } from '@/i18n-pilot/useT';
import { Search, Refresh } from '@element-plus/icons-vue';
import { balanceProcessLabel } from './balanceProcessLabel';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import {
  averageScopeNote,
  calculationNote,
  canCalculate,
  formatQuantity,
  summaryKpi,
  type ProcessYieldAgg,
} from './processIoSummary';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { buildProcessIoAiContexts } from './processIoAiContexts';

// ---------- auth ----------
const authStore = useAuthStore();
const { t } = useT();
const factoryId = computed(() => authStore.factoryId);

// 抽检记录的链接只在点得进去时给出, 判定与路由守卫同源 (角色路径白名单 + 模块 + meta.roles)
const router = useRouter();
const permissionStore = usePermissionStore();
const processChecksPath = '/quality/process-checks';
const canOpenProcessChecks = computed(() =>
  isRouteReachable(router, authStore.currentRole, processChecksPath, permissionStore.canAccess)
  && isRoleAllowedForRoute(authStore.currentRole, router.resolve(processChecksPath).meta));

// ---------- state ----------
const loading = ref(false);
const tableData = ref<ProcessYieldAgg[]>([]);
const dateRange = ref<[string, string] | null>(null);
const selectedProduct = ref('');
const productTypes = ref<ProductType[]>([]);
// 「问 AI」上下文要分清「没加载 / 加载失败 / 真的没有记录」
const ioLoaded = ref(false);
const ioLoadError = ref('');
const balanceLoaded = ref(false);
const balanceError = ref('');

// ---------- types ----------
interface ProductType {
  id: string;
  name: string;
}

// ---------- KPI ----------
// 平均只用能比的工序 (同单位 / 可靠换算); 一道都没有时显示「—」, 不显示成 0%
const kpi = computed(() => summaryKpi(tableData.value));
const kpiScopeNote = computed(() => averageScopeNote(kpi.value));

// ---------- 物料平衡表 (缺口 #07) ----------
interface BalanceRow {
  processName: string;
  processOrder: number | null;
  level: 'BALANCED' | 'WARN' | 'RED' | 'UNIT_INCOMPARABLE' | 'NO_INPUT';
  unit: string | null;
  input: number | null;
  output: number | null;
  byproducts: number | null;
  confirmedLoss: number | null;
  unexplained: number | null;
  unexplainedPct: number | null;
  taskCount: number;
  note: string | null;
}
interface BalancePlan {
  planId: string | null;
  planNumber: string | null;
  productName: string | null;
  batchNumbers: string[];
  rows: BalanceRow[];
  /** 抽样消耗净额, 不进平衡公式; 没有时后端不返回 */
  sampleConsumption?: { stockType: string; unit: string; quantity: number }[];
}
interface BalanceTable {
  warnPct: number;
  redPct: number;
  plans: BalancePlan[];
}

function localToday(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

const activeTab = ref<'summary' | 'balance'>('summary');
const balanceLoading = ref(false);
const balanceDate = ref<string>(localToday());
const balance = ref<BalanceTable>({ warnPct: 5, redPct: 15, plans: [] });

async function loadBalance() {
  if (!factoryId.value || !balanceDate.value) return;
  balanceLoading.value = true;
  balanceError.value = '';
  try {
    const response = await get<BalanceTable>(
      `/${factoryId.value}/production/yield/material-balance`,
      { params: { startDate: balanceDate.value, endDate: balanceDate.value } }
    );
    balance.value = response.success && response.data ? response.data : { warnPct: 5, redPct: 15, plans: [] };
    if (!response.success) balanceError.value = response.message || t('production.production_processiocomparison.text_0a7f22b7b521');
  } catch (error: unknown) {
    // request.ts 拦截器已弹 sticky 错误; 这里不吞成"没数据"的假象, 清空并保留控制台
    console.error('加载物料平衡表失败:', error);
    balance.value = { warnPct: 5, redPct: 15, plans: [] };
    balanceError.value = error instanceof Error && error.message ? error.message : t('production.production_processiocomparison.text_0a7f22b7b521');
  } finally {
    balanceLoading.value = false;
    balanceLoaded.value = true;
  }
}

function balanceTagType(level: BalanceRow['level']): string {
  if (level === 'BALANCED') return 'success';
  if (level === 'WARN') return 'warning';
  if (level === 'RED') return 'danger';
  return 'info';
}

function balanceLabel(row: BalanceRow): string {
  if (row.level === 'BALANCED') return t('production.processiocomparison.text_f86ebc42649d');
  if (row.level === 'WARN') return t('production.processiocomparison.text_100218b43ad5');
  if (row.level === 'RED') return t('production.processiocomparison.text_115ff907accf');
  if (row.level === 'UNIT_INCOMPARABLE') return t('production.processiocomparison.text_aa19a3ff75a0');
  return t('production.processiocomparison.text_1f071845c0a2');
}

function fmtQty(v: number | null, unit: string | null): string {
  return v == null ? '—' : formatQuantity(v, unit);
}

function onTabChange(name: string | number) {
  if (name === 'balance') loadBalance();
}

// ---------- load ----------
onMounted(() => {
  loadProductTypes();
  loadData();
});

async function loadProductTypes() {
  if (!factoryId.value) return;
  try {
    const response = await get<{ content: ProductType[] } | ProductType[]>(
      `/${factoryId.value}/product-types`
    );
    if (response.success && response.data) {
      const data = response.data;
      productTypes.value = Array.isArray(data) ? data : (data.content || []);
    }
  } catch (error: any) {
    console.error('加载产品类型失败:', error);
  }
}

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  ioLoadError.value = '';
  try {
    const params: Record<string, unknown> = {};
    if (dateRange.value && dateRange.value[0]) {
      params.startDate = dateRange.value[0];
      params.endDate = dateRange.value[1];
    }
    if (selectedProduct.value) {
      params.productTypeId = selectedProduct.value;
    }
    // 单元4: 使用 /production/yield/by-process 后端聚合结果直接渲染
    const response = await get<ProcessYieldAgg[]>(
      `/${factoryId.value}/production/yield/by-process`, { params }
    );
    if (response.success && response.data) {
      tableData.value = response.data.map((r) => ({
        ...r,
        conversionRate: r.conversionRate ?? null,
        wastageRate: r.wastageRate ?? null,
        // 旧后端只给 unit (=投入单位, 产出同单位); 新后端分开给, 没有单位为 null
        inputUnit: r.inputUnit !== undefined ? r.inputUnit : (r.unit ?? null),
        outputUnit: r.outputUnit !== undefined ? r.outputUnit : (r.unit ?? null),
      }));
    } else {
      tableData.value = [];
      if (!response.success) ioLoadError.value = response.message || t('production.production_processiocomparison.text_bcbb60b17114');
    }
  } catch (error: any) {
    // audit RULE-5: 不在 catch 弹 toast — request.ts 拦截器已对 success=false 弹 sticky+actionHint
    console.error('加载工序出成率失败:', error);
    tableData.value = [];
    ioLoadError.value = error?.message || t('production.production_processiocomparison.text_bcbb60b17114');
  } finally {
    loading.value = false;
    ioLoaded.value = true;
  }
}

// ---------- helpers ----------
usePageAiContexts(
  () => t('production.processiocomparison.text_fd19bc2a7f6f'),
  computed(() => buildProcessIoAiContexts({
    activeTab: activeTab.value,
    titles: {
      summary: t('production.processiocomparison.label_336886e4ab8a'),
      balance: t('production.processiocomparison.label_0bccefd7cf1f'),
    },
    rows: tableData.value,
    kpi: kpi.value,
    dateRange: dateRange.value,
    productName: productTypes.value.find((p) => p.id === selectedProduct.value)?.name ?? '',
    loaded: ioLoaded.value,
    loadError: ioLoadError.value,
    balance: balance.value,
    balanceDate: balanceDate.value,
    balanceLoaded: balanceLoaded.value,
    balanceError: balanceError.value,
  })),
);

function getConversionTagType(rate: number): string {
  if (rate >= 90) return 'success';
  if (rate >= 80) return 'warning';
  return 'danger';
}

function getConversionColor(rate: number): string {
  if (rate >= 90) return '#67C23A';
  if (rate >= 80) return '#E6A23C';
  return '#F56C6C';
}

function getWastageTagType(rate: number): string {
  if (rate <= 5) return 'success';
  if (rate <= 15) return 'warning';
  return 'danger';
}

function handleSearch() {
  loadData();
}

function handleReset() {
  dateRange.value = null;
  selectedProduct.value = '';
  loadData();
}
</script>

<template>
  <div class="page-wrapper">
    <UCard class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('production.processiocomparison.text_fd19bc2a7f6f') }}</span>
            <span class="data-count">{{ t('production.processiocomparison.step_count_4d0ee9179aa7', { count: tableData.length }) }}</span>
          </div>
          <div class="header-right">
            <CompatDatePicker
              v-model="dateRange"
              type="daterange"
              :range-separator="t('production.processiocomparison.range_separator_65edbf9f1c67')"
              :start-placeholder="t('production.processiocomparison.start_placeholder_e83fe56f47b1')"
              :end-placeholder="t('production.processiocomparison.end_placeholder_100ee69cd9ca')"
              value-format="YYYY-MM-DD"
              style="width: 280px"
              :title="t('production.processiocomparison.title_3e145543d8a2')"
              @change="handleSearch"
            />
          </div>
        </div>
      </template>

      <CompatTabs v-model="activeTab" @tab-change="onTabChange">
      <CompatTabPane :label="t('production.processiocomparison.label_336886e4ab8a')" name="summary">
      <!-- KPI Row -->
      <div class="kpi-row">
        <UCard  class="kpi-card">
          <div class="kpi-value" data-testid="kpi-process-count">
            {{ kpi.processCount }} {{ t('production.processiocomparison.text_00a9d5bd97c2') }}<span class="kpi-count-detail">（{{ kpi.comparableCount }} {{ t('production.processiocomparison.text_fa5a3e37c963') }}</span>
          </div>
          <div class="kpi-label">{{ t('production.processiocomparison.text_b92c9313fbcb') }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" data-testid="kpi-avg-conversion"
            :style="{ color: kpi.avgConversion == null ? 'var(--cs-muted)' : getConversionColor(kpi.avgConversion) }">
            {{ kpi.avgConversion == null ? '—' : `${kpi.avgConversion}%` }}
          </div>
          <div class="kpi-label">{{ t('production.processiocomparison.text_bb0c2309fe67') }}</div>
          <div class="kpi-note" data-testid="kpi-scope-note">{{ kpiScopeNote }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" :style="{ color: kpi.avgWastage == null ? 'var(--cs-muted)' : 'var(--cs-warning)' }">
            {{ kpi.avgWastage == null ? '—' : `${kpi.avgWastage}%` }}
          </div>
          <div class="kpi-label">{{ t('production.processiocomparison.text_89939dd36217') }}</div>
          <div class="kpi-note">{{ kpiScopeNote }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" style="color: var(--cs-danger)">{{ kpi.lowEfficiencyCount }}</div>
          <div class="kpi-label">{{ t('production.processiocomparison.text_eed4bf667a9c') }}</div>
        </UCard>
      </div>

      <!-- Filter Bar -->
      <div class="search-bar">
        <CompatSelect
          v-model="selectedProduct"
          :placeholder="t('production.processiocomparison.placeholder_62a325c97f14')"
          clearable
          style="width: 220px"
          @change="handleSearch"
        >
          <CompatOption
            v-for="item in productTypes"
            :key="item.id"
            :label="item.name"
            :value="item.id"
          />
        </CompatSelect>
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('production.processiocomparison.text_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="handleReset">{{ t('production.processiocomparison.text_cb5d682bac3d') }}</CompatButton>
      </div>

      <!-- Main Table -->
      <CompatTable
        :data="tableData"
        v-loading="loading"
        :empty-text="t('production.processiocomparison.empty_text_8fad63e27afb')"
        stripe
        border
        style="width: 100%"
      >
        <CompatTableColumn :label="t('production.processiocomparison.label_b2d4837fbf2c')" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ row.processName }}</span>
            <UBadge variant="soft" v-if="(row.stageRecordCount ?? 0) > 0" size="sm" color="info" class="ml-1" data-testid="stage-record-source">
              {{ t('production.processiocomparison.stage_count_535180795be0', { count: row.stageRecordCount }) }}
            </UBadge>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.processiocomparison.label_fda1fc944c20')" width="150" align="right">
          <template #default="{ row }">
            {{ row.inputRecordCount === 0 ? '—' : formatQuantity(row.inputQuantity, displayProcessUnit(row.inputUnit)) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.processiocomparison.label_4d19b5c73a0f')" width="150" align="right">
          <template #default="{ row }">
            {{ row.outputRecordCount === 0 ? '—' : formatQuantity(row.outputQuantity, displayProcessUnit(row.outputUnit)) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.processiocomparison.label_2acef1aa3345')" min-width="210" align="center">
          <template #default="{ row }">
            <div v-if="!canCalculate(row)" class="incomparable">
              <span>{{ t('production.processiocomparison.text_aa524057ccca') }}</span>
              <div>{{ calculationNote(row) }}</div>
            </div>
            <CompatTag v-else :type="getConversionTagType(row.conversionRate)" size="small" effect="light">
              {{ row.conversionRate }}%
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.processiocomparison.label_95c52b9d8ede')" width="160" align="center">
          <template #default="{ row }">
            <span v-if="!canCalculate(row) || row.wastageRate == null">—</span>
            <CompatTag v-else :type="getWastageTagType(row.wastageRate)" size="small" effect="light">
              {{ row.wastageRate }}%
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.processiocomparison.label_f5b843d4c9cf')" min-width="180">
          <template #default="{ row }">
            <span v-if="!canCalculate(row)">—</span>
            <el-progress v-else :percentage="Math.min(row.conversionRate, 100)"
              :color="getConversionColor(row.conversionRate)" :stroke-width="10" :show-text="false" />
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="batchCount" :label="t('production.processiocomparison.label_3a4078aa4cc1')" width="90" align="center" />
      </CompatTable>

      <!-- Legend -->
      <div class="rate-legend">
        <span class="legend-item">
          <span class="legend-dot success" />
          {{ t('production.processiocomparison.text_d878ab2ad4b7') }}
        </span>
        <span class="legend-item">
          <span class="legend-dot warning" />
          {{ t('production.processiocomparison.text_7ce9b2e631dc') }}
        </span>
        <span class="legend-item">
          <span class="legend-dot danger" />
          {{ t('production.processiocomparison.text_193f95daf158') }}
        </span>
        <span class="legend-item">
          {{ t('production.processiocomparison.text_9c7862cb5f04') }}
        </span>
        <span class="legend-item">
          {{ t('quality.processChecks.redirectLead') }}
          <RouterLink v-if="canOpenProcessChecks" :to="processChecksPath" class="text-primary underline">
            {{ t('quality.processChecks.redirectLink') }}
          </RouterLink>
          <template v-else>{{ t('quality.processChecks.redirectLink') }}</template>{{ t('quality.processChecks.redirectEnd') }}
        </span>
      </div>
      </CompatTabPane>

      <CompatTabPane :label="t('production.processiocomparison.label_0bccefd7cf1f')" name="balance">
        <div class="search-bar">
          <CompatDatePicker
            v-model="balanceDate"
            type="date"
            value-format="YYYY-MM-DD"
            :placeholder="t('production.processiocomparison.placeholder_194f14b5bc2b')"
            :clearable="false"
            data-testid="balance-date"
            @change="loadBalance"
          />
          <CompatButton type="primary" :icon="Refresh" @click="loadBalance">{{ t('production.processiocomparison.text_aee887434131') }}</CompatButton>
          <span class="balance-hint">
            {{ t('production.processiocomparison.balance_formula_13a7b9fc72a3', { warn: balance.warnPct, red: balance.redPct }) }}
          </span>
        </div>
        <div v-loading="balanceLoading" data-testid="balance-tables">
          <UEmpty v-if="!balanceLoading && balance.plans.length === 0"
            :description="t('production.processiocomparison.description_f8c84eb51729')" />
          <div v-for="plan in balance.plans" :key="plan.planId ?? 'none'" class="balance-plan">
            <div class="balance-plan-title">
              {{ plan.productName ?? t('production.processiocomparison.text_2f97da57eb51') }}
              <span class="balance-plan-sub">{{ t('production.processiocomparison.plan_batches_6a522feb4abf', { plan: plan.planNumber ?? '—', batches: plan.batchNumbers.join('、') || '—' }) }}</span>
            </div>
            <CompatTable :data="plan.rows" border stripe style="width: 100%">
              <CompatTableColumn :label="t('production.processiocomparison.label_648cd106a0b7')" min-width="120">
                <template #default="{ row }">
                  <span data-testid="balance-process-name">{{ balanceProcessLabel(row.processName, row.processOrder) }}</span>
                </template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_21477bfd41fb')" width="120" align="right">
                <template #default="{ row }">{{ fmtQty(row.input, row.unit) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_bf158972cca2')" width="120" align="right">
                <template #default="{ row }">{{ fmtQty(row.output, row.unit) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_45102696658e')" width="110" align="right">
                <template #default="{ row }">{{ fmtQty(row.byproducts, row.unit) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_f8b10d1c5c61')" width="120" align="right">
                <template #default="{ row }">{{ fmtQty(row.confirmedLoss, row.unit) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_fff54dd956a5')" width="130" align="right">
                <template #default="{ row }">{{ fmtQty(row.unexplained, row.unit) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_cefa1f74e646')" width="90" align="center">
                <template #default="{ row }">{{ row.unexplainedPct == null ? '—' : row.unexplainedPct + '%' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.processiocomparison.label_6320b4a8722a')" min-width="150" align="center">
                <template #default="{ row }">
                  <CompatTag :type="balanceTagType(row.level)" size="small" effect="light"
                    :data-testid="'balance-level-' + row.level">{{ balanceLabel(row) }}</CompatTag>
                  <div v-if="row.note" class="balance-note">{{ row.note }}</div>
                </template>
              </CompatTableColumn>
            </CompatTable>
            <p v-if="plan.sampleConsumption?.length" class="balance-plan-sub" data-testid="balance-sample-consumption">
              {{ t('production.materialBalance.sampleConsumption') }}
              <span v-for="item in plan.sampleConsumption" :key="item.stockType + item.unit" class="ml-2">
                {{ t('production.materialBalance.' + item.stockType) }} {{ fmtQty(item.quantity, item.unit) }}
              </span>
            </p>
          </div>
        </div>
      </CompatTabPane>
      </CompatTabs>
    </UCard>
  </div>
</template>

<style lang="scss" scoped>
.page-wrapper {
  height: 100%;
  width: 100%;
  display: flex;
  flex-direction: column;
}

.page-card {
  flex: 1;
  display: flex;
  flex-direction: column;

  :deep(.el-card__header) {
    padding: 16px 20px;
    border-bottom: 1px solid var(--border-color-lighter, var(--cs-border));
  }

  :deep(.el-card__body) {
    flex: 1;
    display: flex;
    flex-direction: column;
    padding: 20px;
  }
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;

  .header-left {
    display: flex;
    align-items: baseline;
    gap: 12px;

    .page-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--text-color-primary, var(--cs-text));
    }

    .data-count {
      font-size: 13px;
      color: var(--text-color-secondary, var(--cs-muted));
    }
  }
}

.kpi-row {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 16px;
  margin-bottom: 20px;
}

.kpi-card {
  text-align: center;

  :deep(.el-card__body) {
    padding: 16px;
    display: flex;
    flex-direction: column;
    align-items: center;
  }

  .kpi-value {
    font-size: 28px;
    font-weight: 700;
    line-height: 1.2;
    margin-bottom: 4px;
  }

  .kpi-label {
    font-size: 13px;
    color: var(--text-color-secondary, var(--cs-muted));
  }

  .kpi-count-detail {
    display: inline-block;
    font-size: 13px;
    font-weight: 400;
  }

  .kpi-note {
    margin-top: 4px;
    font-size: 12px;
    color: var(--text-color-secondary, var(--cs-muted));
  }
}

.incomparable {
  font-size: 12px;
  color: var(--text-color-secondary, var(--cs-muted));
}

.search-bar {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.el-table {
  flex: 1;
}

.rate-legend {
  display: flex;
  gap: 20px;
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--border-color-lighter, var(--cs-border));
  font-size: 12px;
  color: var(--cs-muted);

  .legend-item {
    display: flex;
    align-items: center;
    gap: 6px;
  }

  .legend-dot {
    width: 10px;
    height: 10px;
    border-radius: 50%;

    &.success { background-color: var(--cs-success); }
    &.warning { background-color: var(--cs-warning); }
    &.danger { background-color: var(--cs-danger); }
  }
}

.balance-hint {
  font-size: 12px;
  color: var(--cs-muted);
  align-self: center;
}

.balance-plan {
  margin-bottom: 20px;

  .balance-plan-title {
    font-weight: 600;
    margin-bottom: 8px;
  }

  .balance-plan-sub {
    margin-left: 12px;
    font-weight: 400;
    font-size: 12px;
    color: var(--cs-muted);
  }
}

.balance-note {
  font-size: 12px;
  color: var(--cs-muted);
}

@media (max-width: 768px) {
  .kpi-row {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
