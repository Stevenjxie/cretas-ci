<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * SP9 人效对比页 — LaborEfficiencyCompare
 *
 * 后端: GET /api/mobile/{factoryId}/labor-efficiency/compare
 * 参数: startDate (REQUIRED), endDate (REQUIRED), productTypeId? (optional)
 *
 * @PriceSensitive: 所有成本/金额字段对非财务角色为 null，严禁 JS 端重算，一律显示 "—"。
 * 注意: 本页为 M3 双口径对比表。M4 达成率汇总 + step-breakdown 端点见人效看板 (dashboard.vue)。
 */
import { ref, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';

import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { badgeColor } from '@/utils/csBadge';
import { get } from '@/api/request';
import {
  getLaborEfficiencyCompare,
  type LaborEfficiencyCompareDTO,
  type LaborVarianceItemDTO,
} from '@/api/laborEfficiency';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { buildLaborEfficiencyAiContexts } from './laborEfficiencyAiContexts';

const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);
const router = useRouter();

// ============================================================================
// 产品类型选项
// ============================================================================

interface ProductTypeOption {
  id: string;
  name: string;
}
const productTypes = ref<ProductTypeOption[]>([]);

async function loadProductTypes() {
  try {
    const res = await get<ProductTypeOption[]>(`/${factoryId.value}/product-types/active`);
    if (res.success && res.data) productTypes.value = res.data;
  } catch {
    // 非阻塞
  }
}

// ============================================================================
// 查询条件
// ============================================================================

// 默认近30天 — 用 sv-SE locale 得到本地时区的 YYYY-MM-DD，避免 UTC 偏移在 UTC+8 凌晨给出昨天的日期
function defaultDateRange(): [string, string] {
  const end = new Date();
  const start = new Date();
  start.setDate(start.getDate() - 30);
  const fmt = (d: Date) => d.toLocaleDateString('sv-SE'); // YYYY-MM-DD in local timezone
  return [fmt(start), fmt(end)];
}

const [defaultStart, defaultEnd] = defaultDateRange();
const startDate = ref(defaultStart);
const endDate = ref(defaultEnd);
const dateRange = computed<[string, string]>(() => [startDate.value, endDate.value]);
const selectedProductTypeId = ref<string | null>(null);

// ============================================================================
// 数据
// ============================================================================

const columns = computed<TableColumn<LaborEfficiencyCompareDTO>[]>(() => [
  { accessorKey: 'batchNumber', header: t('production.labor_efficiency_index.text_cb5386f1a98a') },
  { accessorKey: 'productName', header: t('production.labor_efficiency_index.text_aea82737cc01') },
  { id: 'quotedKg', header: t('production.labor_efficiency_index.text_e619a30cbb6c') },
  { id: 'actualKg', header: t('production.labor_efficiency_index.text_4e9907de649d') },
  { id: 'quotedBox', header: t('production.labor_efficiency_index.text_654efe184fa7') },
  { id: 'actualBox', header: t('production.labor_efficiency_index.text_10bde8c2be43') },
  { id: 'variance', header: t('production.labor_efficiency_index.text_f28678b638a5') },
  { id: 'status', header: t('production.labor_efficiency_index.text_6320b4a8722a') },
  { id: 'steps', header: t('production.labor_efficiency_index.text_648cd106a0b7') },
]);
const stepColumns = computed<TableColumn<LaborVarianceItemDTO>[]>(() => [
  { accessorKey: 'processName', header: t('production.labor_efficiency_index.text_648cd106a0b7') },
  { id: 'workMinutes', header: t('production.labor_efficiency_index.text_b24c8b905cb4') },
  { id: 'workers', header: t('production.labor_efficiency_index.text_389485a87c70') },
  { id: 'laborCost', header: t('production.labor_efficiency_index.text_99e3cc8f800c') },
  { id: 'perBox', header: t('production.labor_efficiency_index.text_97d24a4af43f') },
  { id: 'rate', header: t('production.labor_efficiency_index.text_49e919c691e4') },
  { id: 'alert', header: t('production.labor_efficiency_index.text_79726cb252da') },
]);
const compareRows = ref<LaborEfficiencyCompareDTO[]>([]);
const loading = ref(false);
// 「问 AI」上下文：分清没加载 / 加载失败 / 真的没有批次；区间与产品按上次查询记录
const compareLoaded = ref(false);
const compareError = ref('');
const queriedScope = ref({ startDate: '', endDate: '', productTypeId: null as string | null });

async function loadData() {
  if (!factoryId.value) return;
  if (!dateRange.value || !dateRange.value[0] || !dateRange.value[1]) {
    ElMessage({ message: t('production.labor_efficiency_index.message_4942666cbc6f'), type: 'warning', duration: 3000 });
    return;
  }
  loading.value = true;
  compareError.value = '';
  queriedScope.value = { startDate: dateRange.value[0], endDate: dateRange.value[1], productTypeId: selectedProductTypeId.value || null };
  try {
    const res = await getLaborEfficiencyCompare(
      factoryId.value,
      dateRange.value[0],
      dateRange.value[1],
      selectedProductTypeId.value || null,
    );
    if (res.success && res.data) {
      compareRows.value = res.data;
    } else {
      compareError.value = res.message || t('production.labor_efficiency_index.text_d1d044826a45');
      ElMessage({ message: res.message || t('production.labor_efficiency_index.text_d1d044826a45'), type: 'error', duration: 0, showClose: true });
    }
  } catch {
    compareError.value = t('production.labor_efficiency_index.text_88c035ff99b6');
    ElMessage({ message: t('production.labor_efficiency_index.message_fa8326d4a0e5'), type: 'error', duration: 0, showClose: true });
  } finally {
    loading.value = false;
    compareLoaded.value = true;
  }
}

usePageAiContexts(t('production.labor_efficiency_index.text_32dfbc049b12'), computed(() => buildLaborEfficiencyAiContexts({
  rows: compareRows.value,
  startDate: queriedScope.value.startDate,
  endDate: queriedScope.value.endDate,
  productName: productTypes.value.find((p) => p.id === queriedScope.value.productTypeId)?.name ?? '',
  loaded: compareLoaded.value,
  loadError: compareError.value,
})));

// ============================================================================
// 格式化工具
// ============================================================================

function fmt(v: number | null | undefined, prefix = '¥', decimals = 2): string {
  if (v == null) return '—';
  return `${prefix}${v.toLocaleString('zh-CN', {
    minimumFractionDigits: decimals,
    maximumFractionDigits: decimals,
  })}`;
}

function fmtPct(v: number | null | undefined): string {
  if (v == null) return '—';
  const sign = v > 0 ? '+' : '';
  return `${sign}${v.toFixed(2)}%`;
}

function fmtMin(minutes: number | null | undefined): string {
  if (minutes == null) return '—';
  if (minutes < 60) return t('production.labor_efficiency_index.text_90b42904a41d', [minutes]);
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return m > 0 ? `${h}h${m}m` : `${h}h`;
}

function varianceStatusType(status: string): 'success' | 'warning' | 'danger' | 'info' {
  switch (status) {
    case 'OK':
    case 'NORMAL': return 'success';
    case 'WARNING': return 'warning';
    case 'CRITICAL': return 'danger';
    default: return 'info';
  }
}

function varianceStatusLabel(status: string): string {
  switch (status) {
    case 'OK':
    case 'NORMAL': return t('production.labor_efficiency_index.text_296de0e31f8c');
    case 'WARNING': return t('production.labor_efficiency_index.text_75d5781e08db');
    case 'CRITICAL': return t('production.labor_efficiency_index.text_ba837262a52e');
    default: return status;
  }
}

function varianceRateClass(varianceRate: number | null, status: string): string {
  if (varianceRate == null) return '';
  if (status === 'CRITICAL') return 'text-critical';
  if (status === 'WARNING') return 'text-warning';
  return 'text-normal';
}

function achievementAlertLabel(alert: string | null): string {
  if (alert === 'BELOW_ALERT') return t('production.labor_efficiency_index.text_f4f84f7045e5');
  if (alert === 'ABOVE_ALERT') return t('production.labor_efficiency_index.text_112fb60c0db8');
  return '—';
}

// ============================================================================
// 展开行 — 工序明细
// ============================================================================

const expandedRows = ref<Set<string>>(new Set());

function toggleExpand(row: LaborEfficiencyCompareDTO) {
  if (expandedRows.value.has(row.batchNumber)) {
    expandedRows.value.delete(row.batchNumber);
  } else {
    expandedRows.value.add(row.batchNumber);
  }
}

// ============================================================================
// 初始化
// ============================================================================

onMounted(async () => {
  await loadProductTypes();
  await loadData();
});
</script>

<template>
  <div class="labor-efficiency-page">
    <div class="cs-page-head">
      <h2>{{ t('production.labor_efficiency_index.text_32dfbc049b12') }}</h2>
      <UButton size="sm" variant="outline" @click="router.push({ name: 'LaborEfficiencyDashboard' })">{{ t('production.labor_efficiency_index.action_9b7346785bf5') }}</UButton>
    </div>

    <UAlert
      color="info"
      variant="subtle"
      icon="i-lucide-info"
      :title="t('production.labor_efficiency_index.title_518fdac481f6')"
      class="mb"
    />

    <!-- 查询条件 -->
    <section class="cs-card mb">
      <div class="cs-card-head filter">
        <UFormField :label="t('production.labor_efficiency_index.label_760506491eef')" orientation="horizontal">
          <UInput v-model="startDate" type="date" class="w-40" />
        </UFormField>
        <UFormField :label="t('production.labor_efficiency_index.label_895cd52fbbb6')" orientation="horizontal">
          <UInput v-model="endDate" type="date" class="w-40" />
        </UFormField>
        <UFormField :label="t('production.labor_efficiency_index.label_aea82737cc01')" orientation="horizontal">
          <USelectMenu v-model="selectedProductTypeId" :items="productTypes" value-key="id" label-key="name" :placeholder="t('production.labor_efficiency_index.placeholder_474fdad251a8')" clear class="w-52" />
        </UFormField>
        <UButton icon="i-lucide-search" :loading="loading" @click="loadData">{{ t('production.labor_efficiency_index.action_bcd6771e08ec') }}</UButton>
      </div>

      <!-- 对比表 -->
      <UTable :data="compareRows" :columns="columns" :loading="loading" class="cs-table">
        <template #empty>{{ t('production.labor_efficiency_index.text_752af77450f8') }}</template>
        <template #quotedKg-cell="{ row }"><span class="num">{{ fmt(row.original.quotedLaborCostPerKg) }}</span></template>
        <template #actualKg-cell="{ row }"><span class="num">{{ fmt(row.original.actualLaborCostPerKg) }}</span></template>
        <template #quotedBox-cell="{ row }"><span class="num">{{ fmt(row.original.quotedLaborCostPerBox) }}</span></template>
        <template #actualBox-cell="{ row }"><span class="num">{{ fmt(row.original.actualLaborCostPerBox) }}</span></template>
        <template #variance-header>
          <span>{{ t('production.labor_efficiency_index.text_f28678b638a5') }}</span>
          <span :title="t('production.labor_efficiency_index.title_b13c788f72e2')">
            <UButton size="xs" variant="link" @click="router.push('/rd/samples')">{{ t('production.labor_efficiency_index.action_c4791f28d54f') }}</UButton>
          </span>
        </template>
        <template #variance-cell="{ row }">
          <span v-if="row.original.varianceRate != null" class="num" :class="varianceRateClass(row.original.varianceRate, row.original.varianceStatus)">
            {{ fmtPct(row.original.varianceRate) }}
          </span>
          <!-- Rule 5: dead-end → 导航 -->
          <UButton v-else size="xs" variant="link" color="neutral" @click="router.push('/rd/samples')">{{ t('production.labor_efficiency_index.action_b0029f92b650') }}</UButton>
        </template>
        <template #status-cell="{ row }">
          <UBadge :color="badgeColor(varianceStatusType(row.original.varianceStatus))" variant="soft">{{ varianceStatusLabel(row.original.varianceStatus) }}</UBadge>
        </template>
        <template #steps-cell="{ row }">
          <UButton v-if="row.original.stepDetails && row.original.stepDetails.length > 0" size="xs" variant="link" color="neutral" @click="toggleExpand(row.original)">
            {{ expandedRows.has(row.original.batchNumber) ? t('production.labor_efficiency_index.text_afd4b783536b') : t('production.labor_efficiency_index.text_1234800ac457', [row.original.stepDetails.length]) }}
          </UButton>
          <span v-else class="text-muted">—</span>
        </template>
      </UTable>

      <!-- 展开区域: 工序级明细 -->
      <template v-for="row in compareRows" :key="row.batchNumber + '-steps'">
        <div v-if="expandedRows.has(row.batchNumber)" class="step-detail-block">
          <div class="step-detail-header">{{ t('production.labor_efficiency_index.text_1629b1dce771') }} {{ row.productName }}（{{ row.batchNumber }}）</div>
          <UTable :data="row.stepDetails" :columns="stepColumns" class="cs-table step-table">
            <template #workMinutes-cell="{ row: step }"><span class="num">{{ fmtMin(step.original.totalWorkMinutes) }}</span></template>
            <template #workers-cell="{ row: step }"><span class="num">{{ step.original.totalWorkers ?? '—' }}</span></template>
            <template #laborCost-cell="{ row: step }"><span class="num">{{ fmt(step.original.laborCost) }}</span></template>
            <template #perBox-cell="{ row: step }"><span class="num">{{ fmt(step.original.laborCostPerBox) }}</span></template>
            <template #rate-cell="{ row: step }">
              <span
                v-if="step.original.achievementRate != null"
                class="num"
                :class="step.original.achievementAlert === 'BELOW_ALERT' ? 'text-warning' : step.original.achievementAlert === 'ABOVE_ALERT' ? 'text-critical' : 'text-normal'"
              >{{ (step.original.achievementRate as number).toFixed(1) }}%</span>
              <span v-else class="text-muted">{{ t('production.labor_efficiency_index.text_07dc7b1e0cd4') }}</span>
            </template>
            <template #alert-cell="{ row: step }">{{ achievementAlertLabel(step.original.achievementAlert) }}</template>
          </UTable>
        </div>
      </template>
    </section>
  </div>
</template>

<style scoped>
.labor-efficiency-page { padding: var(--cs-space-4); }
.mb { margin-bottom: var(--cs-space-3); }
.filter { gap: var(--cs-space-4); }
.step-detail-block { padding: 0 var(--cs-space-4) var(--cs-space-3); background: var(--cs-surface-subtle); border-top: 1px solid var(--cs-border); }
.step-detail-header { padding: var(--cs-space-2) 0 var(--cs-space-1); font-size: 13px; font-weight: 600; color: var(--cs-muted); }
.step-table { background: var(--cs-surface); }
.text-critical { color: var(--cs-danger); font-weight: 600; }
.text-warning { color: var(--cs-warning); font-weight: 600; }
.text-normal { color: var(--cs-success); }
.text-muted { color: var(--cs-muted); }
</style>
