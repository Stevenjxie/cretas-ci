<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { ref, computed, onMounted } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { get } from '@/api/request';
import { useCompatMessages } from '@/components/compat/messages';
import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { badgeColor } from '@/utils/csBadge';
import type { TableRow } from '@/types/api';

/**
 * 生产计划交货预警 dashboard — Sprint 4 Wave 2 M-DELIVERY-WARN-1.
 *
 * 调用 GET /api/mobile/{factoryId}/production-plans/delivery-warnings?windowDays=7
 * 返回 4 个预警等级 (OVERDUE / URGENT / WARN / NORMAL) 的 list, 按到期日期升序。
 */
const authStore = useAuthStore();
const { ElMessage } = useCompatMessages();
const factoryId = computed(() => authStore.factoryId);

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const windowDays = ref(7);

/**
 * 这一窗口的数据「问到了没有」。
 *
 * ⛔ 不能用 `tableData.length` 反推 —— 请求失败时它同样是空数组, 于是
 * 「一条都没查到」会被四张卡印成整齐的 0/0/0/0, 而那正好是「窗口内无预警」
 * 的样子。⚠️ 这两件事的含义完全相反: 一个是好消息, 一个是我们什么都不知道。
 */
const loaded = ref(false);

/** 预警等级 = 筛选维度。ALL 是不筛。 */
type WarnFilterKey = 'ALL' | 'OVERDUE' | 'URGENT' | 'WARN' | 'NORMAL';
const activeLevel = ref<WarnFilterKey>('ALL');

/** 计数三态: 问到了就印(含 0), 没问到印 `—`。⛔ 不许 `?? 0`。 */
function countOf(level: WarnFilterKey): number | null {
  if (!loaded.value) return null;
  if (level === 'ALL') return tableData.value.length;
  return tableData.value.filter(r => r.warnLevel === level).length;
}
function formatCount(n: number | null): string {
  return n === null ? '—' : String(n);
}

const overdueCount = computed(() => countOf('OVERDUE'));
const urgentCount = computed(() => countOf('URGENT'));
const warnCount = computed(() => countOf('WARN'));
const normalCount = computed(() => countOf('NORMAL'));
const allCount = computed(() => countOf('ALL'));

/**
 * 卡片就是筛选入口, 所以卡上的数必须等于点下去之后表格里的行数 ——
 * 两者都从同一个 `tableData` 上算, 不存在第二个口径。
 */
const displayRows = computed(() =>
  activeLevel.value === 'ALL'
    ? tableData.value
    : tableData.value.filter(r => r.warnLevel === activeLevel.value)
);

/** 再点一次已选中的卡 = 取消筛选。 */
function selectLevel(level: WarnFilterKey): void {
  activeLevel.value = activeLevel.value === level && level !== 'ALL' ? 'ALL' : level;
}

onMounted(() => {
  loadData();
});

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const response = await get(`/${factoryId.value}/production-plans/delivery-warnings`, {
      params: { windowDays: windowDays.value }
    });
    if (response.success && Array.isArray(response.data)) {
      tableData.value = response.data;
      loaded.value = true;
    } else {
      // ⛔ 失败时不留着上一窗口的数据 —— 那会把过期读数冒充成当前窗口的。
      tableData.value = [];
      loaded.value = false;
      ElMessage.error(response.message || t('production.delivery_warnings_list.display_b929ae5d7cbb'));
    }
  } catch (error) {
    console.error('加载交货预警失败:', error);
    tableData.value = [];
    loaded.value = false;
    ElMessage.error(t('production.delivery_warnings_list.display_b929ae5d7cbb'));
  } finally {
    loading.value = false;
  }
}

function getWarnTagType(level: string): 'danger' | 'warning' | 'success' | 'info' {
  switch (level) {
    case 'OVERDUE': return 'danger';
    case 'URGENT': return 'danger';
    case 'WARN': return 'warning';
    case 'NORMAL': return 'success';
    default: return 'info';
  }
}

const warnColumns: TableColumn<TableRow>[] = [
  { id: 'level', get header() { return t('production.delivery_warnings_list.display_27b0f90d648f'); } },
  { accessorKey: 'planNumber', get header() { return t('production.delivery_warnings_list.display_c68a7f735afe'); } },
  { id: 'product', get header() { return t('production.delivery_warnings_list.display_0b3894ed2a38'); } },
  { id: 'customer', get header() { return t('production.delivery_warnings_list.display_ad4af312dbc2'); } },
  { accessorKey: 'plannedQuantity', get header() { return t('production.delivery_warnings_list.display_19a908ffd1ae'); } },
  { accessorKey: 'actualQuantity', get header() { return t('production.delivery_warnings_list.display_dbf1981b4fdb'); } },
  { accessorKey: 'expectedCompletionDate', get header() { return t('production.delivery_warnings_list.display_0ba484c8c64d'); } },
  { id: 'days', get header() { return t('production.delivery_warnings_list.display_d9ab6c1f1016'); } },
  { id: 'status', get header() { return t('production.delivery_warnings_list.display_6320b4a8722a'); } },
];
const warnColumnKey = (column: TableColumn<TableRow>) => column.id ?? ('accessorKey' in column ? String(column.accessorKey) : '');
const defaultWarningColumns = warnColumns.slice(1).map(warnColumnKey);
const warningDisplay = useBusinessTableColumns({
  storageKey: 'production-delivery-warning-columns',
  columns: () => warnColumns.slice(1).map(column => ({ key: warnColumnKey(column), label: String(column.header) })),
  defaults: defaultWarningColumns,
  max: defaultWarningColumns.length,
});
const { columns: warningChoices, visibleKeys: warningKeys } = warningDisplay;
const visibleWarningColumns = computed(() => warnColumns.filter((column, index) =>
  index === 0 || warningDisplay.isVisible(warnColumnKey(column)),
));
const windowOptions = [
  { value: 3, get label() { return t('production.delivery_warnings_list.display_cc566d87ec27'); } },
  { value: 7, get label() { return t('production.delivery_warnings_list.display_76c58c4d611e'); } },
  { value: 14, get label() { return t('production.delivery_warnings_list.display_66c2715394fb'); } },
  { value: 30, get label() { return t('production.delivery_warnings_list.display_ebdebf14d930'); } },
];
const emptyText = computed(() => (loaded.value ? t('production.delivery_warnings_list.display_02c26d54b96f') : t('production.delivery_warnings_list.display_93901b4b70de')));
const CARDS: { key: WarnFilterKey; label: string; cls: string }[] = [
  { key: 'ALL', get label() { return t('production.delivery_warnings_list.display_5c55a67935af'); }, cls: 'card-all' },
  { key: 'OVERDUE', get label() { return t('production.delivery_warnings_list.display_203fd19b314a'); }, cls: 'card-danger' },
  { key: 'URGENT', get label() { return t('production.delivery_warnings_list.display_e133c5028ad7'); }, cls: 'card-urgent' },
  { key: 'WARN', get label() { return t('production.delivery_warnings_list.display_a2d4a57e9f86'); }, cls: 'card-warn' },
  { key: 'NORMAL', get label() { return t('production.delivery_warnings_list.display_b385e9d7643c'); }, cls: 'card-normal' },
];

function getWarnLabel(level: string): string {
  const map: Record<string, string> = {
    OVERDUE: t('production.delivery_warnings_list.display_203fd19b314a'),
    URGENT: t('production.delivery_warnings_list.display_e133c5028ad7'),
    WARN: t('production.delivery_warnings_list.display_a2d4a57e9f86'),
    NORMAL: t('production.delivery_warnings_list.display_b385e9d7643c')
  };
  return map[level] || level;
}

function getStatusLabel(status: string): string {
  const map: Record<string, string> = {
    PLANNED: t('production.delivery_warnings_list.display_637da5612300'),
    PENDING: t('production.delivery_warnings_list.display_637da5612300'),
    PREPARED: t('production.delivery_warnings_list.display_2a2fd29bd27a'),
    IN_PROGRESS: t('production.delivery_warnings_list.display_dc9591e56d50'),
    PAUSED: t('production.delivery_warnings_list.display_8d12fc0d4eb2'),
    COMPLETED: t('production.delivery_warnings_list.display_f28461bb49c8'),
    CANCELLED: t('production.delivery_warnings_list.display_a37778f17c5f')
  };
  return map[status] || status;
}

function formatDaysCell(days: number | null | undefined): string {
  if (days === null || days === undefined) return '-';
  if (days < 0) return t('production.delivery_warnings_list.display_4d78bf6057c1', { days: Math.abs(days) });
  if (days === 0) return t('production.delivery_warnings_list.display_c25152615a02');
  return t('production.delivery_warnings_list.display_aa9435b82109', { days });
}
</script>

<template>
  <div class="delivery-warnings-page">
    <div class="cs-page-head">
      <h2>{{ t('production.delivery_warnings_list.display_c05d29dad85c') }}</h2>
      <div class="page-actions">
        <USelect v-model="windowDays" :items="windowOptions" class="w-40" @update:model-value="loadData" />
        <UButton icon="i-lucide-refresh-cw" color="neutral" variant="outline" :loading="loading" @click="loadData">{{ t('production.delivery_warnings_list.display_aee887434131') }}</UButton>
      </div>
    </div>

    <!--
      五张卡同时是筛选入口: 卡上的数 == 点下去之后表格里的行数。
      用 <button> 而不是纯 div —— 键盘可达, aria-pressed 表达选中态。
    -->
    <div class="summary-cards">
      <button
        v-for="c in CARDS"
        :key="c.key"
        type="button"
        class="summary-card"
        :class="[c.cls, { 'card-active': activeLevel === c.key }]"
        :data-warn-card="c.key"
        :aria-pressed="activeLevel === c.key"
        @click="selectLevel(c.key)"
      >
        <span class="card-label">{{ c.label }}</span>
        <span class="card-value">{{ formatCount(countOf(c.key)) }}</span>
      </button>
    </div>

    <section class="cs-card">
      <div class="mb-2 flex justify-end">
        <ListColumnSelector v-model="warningKeys" :columns="warningChoices"
          :max="defaultWarningColumns.length" @reset="warningDisplay.reset" />
      </div>
      <UTable :data="displayRows" :columns="visibleWarningColumns" :loading="loading" :data-empty-text="emptyText"
        class="cs-table business-list-table">
        <template #empty>{{ emptyText }}</template>
        <template #level-cell="{ row }">
          <UBadge :color="badgeColor(getWarnTagType(row.original.warnLevel))" variant="solid">{{ getWarnLabel(row.original.warnLevel) }}</UBadge>
        </template>
        <template #product-cell="{ row }">{{ row.original.productTypeName || row.original.productTypeId || '-' }}</template>
        <template #customer-cell="{ row }">{{ row.original.sourceCustomerName || '' }}</template>
        <template #days-cell="{ row }">
          <span :class="row.original.warnLevel === 'OVERDUE' ? 'days-overdue' : ''">{{ formatDaysCell(row.original.daysUntilDeadline) }}</span>
        </template>
        <template #status-cell="{ row }">{{ getStatusLabel(row.original.status) }}</template>
      </UTable>
    </section>
  </div>
</template>

<style scoped>
.delivery-warnings-page { padding: var(--cs-space-4); }
.page-actions { display: flex; gap: var(--cs-space-2); }
.summary-cards { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: var(--cs-space-3); margin-bottom: var(--cs-space-3); }

/* 卡片即筛选入口 —— <button> 自带键盘可达与按下语义 */
.summary-card {
  display: flex; flex-direction: column; align-items: flex-start; width: 100%;
  padding: var(--cs-space-4); text-align: left; cursor: pointer;
  border: 1px solid var(--cs-border); border-radius: var(--cs-radius); background: var(--cs-surface);
  transition: border-color 0.15s, background 0.15s;
}
.summary-card:hover { background: var(--cs-primary-soft); }
.summary-card:focus-visible { outline: 2px solid var(--cs-primary); outline-offset: 2px; }
.summary-card.card-active { border-color: var(--cs-primary); box-shadow: 0 0 0 1px var(--cs-primary) inset; }
.card-label { font-size: var(--cs-font); color: var(--cs-muted); margin-bottom: var(--cs-space-2); }
.card-value { font-size: 28px; font-weight: 600; line-height: 1.2; font-variant-numeric: tabular-nums; }
.card-all .card-value { color: var(--cs-text); }
.card-danger .card-value { color: var(--cs-danger); }
.card-urgent .card-value, .card-warn .card-value { color: var(--cs-warning); }
.card-normal .card-value { color: var(--cs-success); }
.days-overdue { color: var(--cs-danger); font-weight: 600; }
</style>
