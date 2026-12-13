<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();

/**
 * 委外单 (生产管理 → 生产过程; DECISIONS 第十九节, 不新增委外菜单组)。
 * 一张委外单 = 一个委外厂, 下面若干任务行 (工序委外挂工单工序 / 整单委外可不挂工单)。
 * 列表的筛选全部走服务端 (状态 / 单号), 不在当前页里 includes。
 * 详情三个页签: 任务行 / 委外厂结存 (物权仍是我方) / 收发明细。
 * 组件全部是 Nuxt UI (UTable / USlideover / UTabs / UBadge / UInput / USelectMenu / UPagination) + --cs-*；
 * 详情整体用 USlideover，里面不放 Element 控件（Element 下拉放进 Nuxt UI 弹层点不了）。
 * 错误提示仍用 ElMessage（命令式服务，不是可视组件，不受弹层限制）。
 */
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';

import type { CsTableColumn as TableColumn, CsTabItem as TabsItem } from '@/types/csTable';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useT } from '@/i18n-pilot/useT';
import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
import CreateOutsourceDialog from './CreateOutsourceDialog.vue';
import {
  exportOutsourceOrders,
  getOutsourceOrder,
  listOutsourceOrders,

  isFeeCompensation,
  movementShowsQuantity,

  ORDER_STATUS_TAG,

  type OutsourceOrderDetail,
  type OutsourceOrderStatus,
  type OutsourceOrderSummary,
  type OutsourceListQuery,
} from '@/api/outsource';

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const { t } = useT();
const factoryId = computed(() => authStore.factoryId || '');
const canCreate = computed(() => permissionStore.hasFullAccess('production')
  && permissionStore.canWrite('production') && permissionStore.canAccess('production_plan'));
const createVisible = ref(false);
const exporting = ref(false);
watch([factoryId, () => authStore.user?.id, canCreate], () => { createVisible.value = false; });

const ORDER_STATUS_LABEL = {
  get DRAFT() { return t('production.outsource_index.text_2a2fd29bd27a'); },
  get RELEASED() { return t('production.outsource_index.text_26ad92b5ae57'); },
  get CLOSED() { return t('production.outsource_index.text_8c09bfd463a1'); },
  get CANCELLED() { return t('production.outsource_index.text_a37778f17c5f'); },
};
const LINE_STATUS_LABEL = {
  get OPEN() { return t('production.outsource_index.text_dc9591e56d50'); },
  get COMPLETED() { return t('production.outsource_index.text_f28461bb49c8'); },
  get CANCELLED() { return t('production.outsource_index.text_a37778f17c5f'); },
};
const OUTSOURCE_TYPE_LABEL = {
  get PROCESS() { return t('production.outsource_index.text_6bafd42c6e5a'); },
  get WHOLE() { return t('production.outsource_index.text_7191dbeb9d56'); },
};
const MOVEMENT_LABEL = {
  get ISSUE() { return t('production.outsource_index.text_57f08e934760'); },
  get MATERIAL_RETURN() { return t('production.outsource_index.text_63dfcb81abf4'); },
  get RECEIVE() { return t('production.outsource_index.text_f4c5c6e23dd4'); },
  get CONSUME() { return t('production.outsource_index.text_0745d94e813e'); },
  get GOODS_RETURN() { return t('production.outsource_index.text_28ea9851fa65'); },
  get LOSS() { return t('production.outsource_index.text_efb295278025'); },
};
const STATUS_OPTIONS: OutsourceOrderStatus[] = ['DRAFT', 'RELEASED', 'CLOSED', 'CANCELLED'];

const statusFilter = ref<OutsourceOrderStatus[]>(['DRAFT', 'RELEASED']);
const keyword = ref('');
const appliedFilters = ref<OutsourceListQuery>({ status: [...statusFilter.value] });
const page = ref(1);
const size = ref(20);
const total = ref(0);
const rows = ref<OutsourceOrderSummary[]>([]);
const loading = ref(false);
const loadFailed = ref(false);
const loadError = ref('');
const hasFilter = computed(() => !!appliedFilters.value.keyword || !!appliedFilters.value.status?.length);

const detailVisible = ref(false);
const detail = ref<OutsourceOrderDetail | null>(null);
const detailLoading = ref(false);
const detailError = ref('');
const activeTab = ref<'lines' | 'balances' | 'movements'>('lines');

const STATUS_ITEMS = computed(() => STATUS_OPTIONS.map((s) => ({ label: ORDER_STATUS_LABEL[s], value: s })));
const BADGE_COLOR = { info: 'neutral', primary: 'primary', success: 'success', warning: 'warning' } as const;
const R = { class: { th: 'text-right', td: 'text-right' } };
const listColumns = computed<TableColumn<OutsourceOrderSummary>[]>(() => [
  { accessorKey: 'orderNo', header: t('production.outsource_index.text_41d243804344') },
  { id: 'supplier', header: t('production.outsource_index.text_92e7302ff837') },
  { id: 'status', header: t('production.outsource_index.text_6320b4a8722a') },
  { accessorKey: 'lineCount', header: t('production.outsource_index.text_c1b144ad3f74'), meta: R },
  { id: 'received', header: t('production.outsource_index.text_d7d1050a43dd'), meta: R },
  { id: 'balance', header: t('production.outsource_index.text_a843bc4b8cbf'), meta: R },
  { id: 'fee', header: t('production.outsource_index.text_9e0f2e9c406f'), meta: R },
  { id: 'expected', header: t('production.outsource_index.text_c0c70afecf76') },
  { id: 'created', header: t('production.outsource_index.text_07ec86e0f1d4') },
]);
const lineColumns = computed<TableColumn<OutsourceOrderDetail['lines'][number]>[]>(() => [
  { accessorKey: 'lineNo', header: t('production.outsource_index.text_4cc7b00050cb') },
  { id: 'type', header: t('production.outsource_index.text_ba40014ff496') },
  { id: 'plan', header: t('production.outsource_index.text_0f8429f0b1bc') },
  { id: 'output', header: t('production.outsource_index.text_4c97f9db086d') },
  { id: 'planned', header: t('production.outsource_index.text_0f6b1949b093'), meta: R },
  { id: 'goodDefect', header: t('production.outsource_index.text_2e881c8a18d2'), meta: R },
  { id: 'returned', header: t('production.outsource_index.text_117f333ce089'), meta: R },
  { id: 'remaining', header: t('production.outsource_index.text_5b07802f1f5a'), meta: R },
  { id: 'unitFee', header: t('production.outsource_index.text_af05b87cf68d'), meta: R },
  { id: 'lineFee', header: t('production.outsource_index.text_9e0f2e9c406f'), meta: R },
  { id: 'lineStatus', header: t('production.outsource_index.text_6320b4a8722a') },
]);
const balanceColumns = computed<TableColumn<OutsourceOrderDetail['balances'][number]>[]>(() => [
  { id: 'line', header: t('production.outsource_index.text_4cc7b00050cb') },
  { accessorKey: 'batchNumber', header: t('production.outsource_index.text_5f5ce7e0418c') },
  { id: 'material', header: t('production.outsource_index.text_6446454e8e36') },
  { id: 'issued', header: t('production.outsource_index.text_0271678492b8'), meta: R },
  { id: 'current', header: t('production.outsource_index.text_25f897ec4f96'), meta: R },
  { id: 'price', header: t('production.outsource_index.text_af05b87cf68d'), meta: R },
]);
const movementColumns = computed<TableColumn<OutsourceOrderDetail['movements'][number]>[]>(() => [
  { id: 'date', header: t('production.outsource_index.text_70d0c1b33626') },
  { id: 'mtype', header: t('production.outsource_index.text_ba40014ff496') },
  { id: 'mline', header: t('production.outsource_index.text_4cc7b00050cb') },
  { id: 'source', header: t('production.outsource_index.text_a4152d73d258') },
  { id: 'target', header: t('production.outsource_index.text_dd362bffc170') },
  { id: 'qty', header: t('production.outsource_index.text_5e29d121dda0'), meta: R },
  { id: 'amount', header: t('production.outsource_index.text_ffc624300de8'), meta: R },
  { id: 'reason', header: t('production.outsource_index.text_f029d9cb4a76') },
  { id: 'created', header: t('production.outsource_index.text_10d8d95351a8') },
]);
const DETAIL_TABS: TabsItem[] = [
  { get label() { return t('production.outsource_index.label_c1b144ad3f74'); }, value: 'lines', slot: 'lines' },
  { get label() { return t('production.outsource_index.label_a843bc4b8cbf'); }, value: 'balances', slot: 'balances' },
  { get label() { return t('production.outsource_index.label_03eef2582d40'); }, value: 'movements', slot: 'movements' },
];
function clearFilters() {
  keyword.value = '';
  statusFilter.value = [];
  search();
}
function clearKeyword() {
  keyword.value = '';
  search();
}
function onRowSelect(_: Event, row: { original: OutsourceOrderSummary }) {
  openDetail(row.original.id);
}

function num(v: number | null | undefined, unit?: string | null) {
  if (v == null) return '—';
  return unit ? `${v} ${unit}` : String(v);
}
function money(v: number | null | undefined) {
  if (v == null) return '—';
  return v < 0 ? `-¥${(-v).toFixed(2)}` : `¥${v.toFixed(2)}`;
}
function time(v: string | null | undefined) {
  return v ? v.replace('T', ' ').slice(0, 16) : '—';
}
function errorText(e: unknown, fallback: string) {
  return e instanceof Error && e.message ? e.message : fallback;
}

async function load() {
  if (!factoryId.value) return;
  loading.value = true;
  loadFailed.value = false;
  loadError.value = '';
  try {
    const res = await listOutsourceOrders(factoryId.value, {
      ...appliedFilters.value, page: page.value, size: size.value,
    });
    if (res.success && res.data) {
      rows.value = res.data.content ?? [];
      total.value = res.data.totalElements ?? 0;
    } else {
      loadFailed.value = true;
      loadError.value = res.message || t('production.outsource_index.text_b0fdc160b135');
      ElMessage.error(loadError.value);
    }
  } catch (e) {
    loadFailed.value = true;
    loadError.value = errorText(e, t('production.outsource_index.text_04a2f1428e4b'));
    ElMessage.error(loadError.value);
  } finally {
    loading.value = false;
  }
}

function search() {
  appliedFilters.value = { status: [...statusFilter.value], keyword: keyword.value.trim() };
  page.value = 1;
  return load();
}

async function downloadOrders() {
  if (!factoryId.value || exporting.value) return;
  const sourceFactory = factoryId.value;
  const sourceUser = authStore.user?.id;
  exporting.value = true;
  try {
    const file = await exportOutsourceOrders(sourceFactory, appliedFilters.value);
    if (sourceFactory !== factoryId.value || sourceUser !== authStore.user?.id) return;
    const url = URL.createObjectURL(file);
    const link = document.createElement('a');
    link.href = url;
    link.download = 'outsource-orders.xlsx';
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 0);
  } catch {
    ElMessage.error(t('production.outsource.exportError'));
  } finally {
    exporting.value = false;
  }
}

function onCreated(order: OutsourceOrderDetail) {
  if (!createVisible.value) return;
  createVisible.value = false;
  detail.value = order;
  detailLoading.value = false;
  detailError.value = '';
  activeTab.value = 'lines';
  detailVisible.value = true;
  void load();
}

async function openDetail(orderId: string) {
  detailVisible.value = true;
  activeTab.value = 'lines';
  if (detail.value?.id !== orderId) detail.value = null;
  detailLoading.value = true;
  detailError.value = '';
  try {
    const res = await getOutsourceOrder(factoryId.value, orderId);
    if (res.success) detail.value = res.data;
    else detailError.value = res.message || t('production.outsource_index.text_938249518e8e');
  } catch (e) {
    detailError.value = errorText(e, t('production.outsource_index.text_938249518e8e'));
  } finally {
    detailLoading.value = false;
  }
}

function onDrawerChange(open: boolean) {
  detailVisible.value = open;
  if (!open && route.query.orderId) router.replace({ query: { ...route.query, orderId: undefined } });
}

const lineNoById = computed(() => {
  const m: Record<string, number> = {};
  for (const l of detail.value?.lines ?? []) m[l.id] = l.lineNo;
  return m;
});
const balanceTotal = computed(() => (detail.value?.balances ?? []).filter((b) => (b.currentQuantity ?? 0) > 0).length);

onMounted(async () => {
  await load();
  const q = route.query.orderId;
  if (typeof q === 'string' && q) openDetail(q);
});
watch(() => route.query.orderId, (q) => {
  if (typeof q === 'string' && q && detail.value?.id !== q) openDetail(q);
});
</script>

<template>
  <div class="page" data-testid="outsource-orders">
    <UAlert v-if="loadFailed" color="error" variant="subtle" :title="t('production.outsource_index.title_9bcd7ceca753')" class="mb-3" />

    <section class="cs-card">
      <header class="cs-card-head">
        <h2>{{ t('production.outsource_index.text_ecf80ccae82d') }}</h2>
        <span class="count">{{ t('production.outsource_index.text_76e547a8fa54') }} {{ total }} {{ t('production.outsource_index.text_6016bf63b0ff') }}</span>
        <div class="ml-auto flex flex-wrap gap-2">
          <UButton color="neutral" variant="outline" icon="i-lucide-download" :loading="exporting"
            :disabled="loading || loadFailed || !factoryId" @click="downloadOrders">{{ t('production.outsource.export') }}</UButton>
          <UButton v-if="canCreate && factoryId" icon="i-lucide-plus" @click="createVisible = true">
            {{ t('production.outsource.create') }}
          </UButton>
        </div>
      </header>
      <div class="filters">
        <UInput v-model="keyword" icon="i-lucide-search" :placeholder="t('production.outsource_index.placeholder_58936cea7764')" class="w-70" data-testid="outsource-keyword" @keyup.enter="search">
          <template v-if="keyword" #trailing>
            <UButton color="neutral" variant="link" size="xs" icon="i-lucide-x" :aria-label="t('production.outsource_index.aria_label_1ef3de06b32e')" @click="clearKeyword" />
          </template>
        </UInput>
        <USelectMenu v-model="statusFilter" multiple value-key="value" :items="STATUS_ITEMS" :placeholder="t('production.outsource_index.placeholder_0a379c1e7398')" class="w-52" data-testid="outsource-status" @update:model-value="search" />
        <UButton color="neutral" variant="outline" icon="i-lucide-search" @click="search">{{ t('production.outsource_index.action_44ce7ae909bb') }}</UButton>
      </div>
      <UTable
        :data="rows"
        :columns="listColumns"
        :loading="loading"
        class="cs-table clickable"
        @select="onRowSelect"
      >
        <template #empty>
          <ListEmptyExplain
            :load-error="loadError"
            :filtered="hasFilter"
            :empty-title="t('production.outsource_index.text_7a37aaa38a49')"
            :empty-hint="t(canCreate ? 'production.outsource.emptyCreateHint' : 'production.outsource.emptyHint')"
            @retry="load"
            @clear-filter="clearFilters"
          />
        </template>
        <template #supplier-cell="{ row }">{{ row.original.supplierName ?? row.original.supplierId }}</template>
        <template #status-cell="{ row }">
          <UBadge :color="BADGE_COLOR[ORDER_STATUS_TAG[row.original.status as OutsourceOrderStatus]]" variant="soft">{{ ORDER_STATUS_LABEL[row.original.status as OutsourceOrderStatus] }}</UBadge>
        </template>
        <template #received-cell="{ row }"><span class="num">{{ num(row.original.receivedGoodQuantity) }} / {{ num(row.original.plannedQuantity) }}</span></template>
        <template #balance-cell="{ row }">
          <span class="num" :class="{ warn: (row.original.outsourceBalance ?? 0) > 0 && row.original.status === 'RELEASED' }">{{ num(row.original.outsourceBalance) }}</span>
        </template>
        <template #fee-cell="{ row }"><span class="num">{{ money(row.original.feeAmount) }}</span></template>
        <template #expected-cell="{ row }">{{ row.original.expectedReturnDate ?? '—' }}</template>
        <template #created-cell="{ row }">{{ time(row.original.createdAt) }}</template>
      </UTable>
      <div class="pager">
        <UPagination v-model:page="page" :items-per-page="size" :total="total" show-edges :sibling-count="1" @update:page="load" />
      </div>
    </section>

    <CreateOutsourceDialog v-if="createVisible && canCreate && factoryId" :factory-id="factoryId"
      @close="createVisible = false" @created="onCreated" />

    <USlideover
      :open="detailVisible"
      side="right"
      :title="detail ? t('production.outsource_index.text_4ba7c2716cec', [detail.orderNo, detail.supplierName ?? detail.supplierId]) : t('production.outsource_index.title_ecf80ccae82d')"
      :description="t('production.outsource_index.description_a9f414aff600')"
      :ui="{ content: 'cs-outsource-slide', description: 'sr-only' }"
      @update:open="onDrawerChange"
    >
      <template #body>
        <div v-if="detailError" class="state error" data-testid="outsource-detail-error">
          {{ detailError }} <UButton variant="link" size="xs" @click="detail ? openDetail(detail.id) : undefined">{{ t('production.outsource_index.action_b8784c8dd563') }}</UButton>
        </div>
        <div v-else-if="!detail" class="state" data-testid="outsource-detail-loading">{{ t('production.outsource_index.text_86b6d0d63062') }}</div>
        <template v-else>
          <dl class="summary" data-testid="outsource-detail-summary">
            <div><dt>{{ t('production.outsource_index.text_6320b4a8722a') }}</dt><dd><UBadge :color="BADGE_COLOR[ORDER_STATUS_TAG[detail.status]]" variant="soft">{{ ORDER_STATUS_LABEL[detail.status] }}</UBadge></dd></div>
            <div><dt>{{ t('production.outsource_index.text_c0c70afecf76') }}</dt><dd>{{ detail.expectedReturnDate ?? '—' }}</dd></div>
            <div><dt>{{ t('production.outsource_index.text_1e8712c6da39') }}</dt><dd class="num">{{ money(detail.feeAmount) }}</dd></div>
            <div><dt>{{ t('production.outsource_index.text_f8b9d0d6d2ed') }}</dt><dd>{{ time(detail.releasedAt) }}</dd></div>
            <div><dt>{{ t('production.outsource_index.text_99eae218558f') }}</dt><dd>{{ time(detail.closedAt) }}</dd></div>
            <div><dt>{{ t('production.outsource_index.text_a843bc4b8cbf') }}</dt><dd>{{ balanceTotal ? t('production.outsource_index.text_29e1c4c82e46', [balanceTotal]) : t('production.outsource_index.text_8e840f020156') }}</dd></div>
            <div v-if="detail.remark" class="wide"><dt>{{ t('production.outsource_index.text_daede9881787') }}</dt><dd>{{ detail.remark }}</dd></div>
          </dl>

          <UTabs v-model="activeTab" :items="DETAIL_TABS" variant="link" class="mt-3" :ui="{ content: 'pt-3' }">
            <template #lines>
              <UTable :data="detail.lines" :columns="lineColumns" class="cs-table" data-testid="outsource-lines">
                <template #type-cell="{ row }">{{ OUTSOURCE_TYPE_LABEL[row.original.outsourceType as 'PROCESS' | 'WHOLE'] }}</template>
                <template #plan-cell="{ row }">
                  <template v-if="row.original.productionPlanId">{{ row.original.productionPlanNumber ?? row.original.productionPlanId }}<span v-if="row.original.processName"> · {{ row.original.processName }}</span></template>
                  <span v-else class="muted">{{ t('production.outsource_index.text_4c2f758d99f5') }}</span>
                </template>
                <template #output-cell="{ row }">{{ row.original.outputName ?? row.original.productTypeId }}</template>
                <template #planned-cell="{ row }"><span class="num">{{ num(row.original.plannedQuantity, row.original.unit) }}</span></template>
                <template #goodDefect-cell="{ row }"><span class="num">{{ num(row.original.receivedGoodQuantity) }} / {{ num(row.original.receivedDefectQuantity) }}</span></template>
                <template #returned-cell="{ row }"><span class="num">{{ num(row.original.returnedGoodsQuantity) }} / {{ num(row.original.reworkPendingQuantity) }}</span></template>
                <template #remaining-cell="{ row }"><span class="num">{{ num(row.original.remainingToReceive) }}</span></template>
                <template #unitFee-cell="{ row }"><span class="num">{{ money(row.original.unitFee) }}</span></template>
                <template #lineFee-cell="{ row }"><span class="num">{{ money(row.original.feeAmount) }}</span></template>
                <template #lineStatus-cell="{ row }">{{ LINE_STATUS_LABEL[row.original.status as 'OPEN' | 'COMPLETED' | 'CANCELLED'] }}</template>
              </UTable>
            </template>

            <template #balances>
              <p class="hint">{{ t('production.outsource_index.text_cee6c657cfb2') }}</p>
              <UTable :data="detail.balances" :columns="balanceColumns" class="cs-table" data-testid="outsource-balances">
                <template #empty>{{ t('production.outsource_index.text_4332685248ee') }}</template>
                <template #line-cell="{ row }">{{ lineNoById[row.original.lineId] ?? '—' }}</template>
                <template #material-cell="{ row }">{{ row.original.name ?? row.original.materialTypeId ?? row.original.productTypeId }}</template>
                <template #issued-cell="{ row }"><span class="num">{{ num(row.original.issuedQuantity, row.original.unit) }}</span></template>
                <template #current-cell="{ row }"><span class="num" :class="{ warn: (row.original.currentQuantity ?? 0) > 0 }">{{ num(row.original.currentQuantity, row.original.unit) }}</span></template>
                <template #price-cell="{ row }"><span class="num">{{ money(row.original.unitPrice) }}</span></template>
              </UTable>
            </template>

            <template #movements>
              <UTable :data="detail.movements" :columns="movementColumns" class="cs-table" data-testid="outsource-movements">
                <template #empty>{{ t('production.outsource_index.text_00d73a8bfc7d') }}</template>
                <template #date-cell="{ row }">{{ row.original.bizDate ?? '—' }}</template>
                <template #mtype-cell="{ row }">{{ isFeeCompensation(row.original) ? t('production.outsource_index.text_7176cdb385b0') : MOVEMENT_LABEL[row.original.movementType as keyof typeof MOVEMENT_LABEL] ?? row.original.movementType }}</template>
                <template #mline-cell="{ row }">{{ lineNoById[row.original.lineId] ?? '—' }}</template>
                <template #source-cell="{ row }">{{ row.original.sourceBatchNumber ?? '—' }}</template>
                <template #target-cell="{ row }">{{ row.original.targetBatchNumber ?? '—' }}</template>
                <template #qty-cell="{ row }"><span class="num">{{ movementShowsQuantity(row.original) ? num(row.original.quantity, row.original.unit) : '—' }}</span><span v-if="row.original.defectQuantity" class="muted"> {{ t('production.outsource_index.text_cd201ae553f1') }} {{ row.original.defectQuantity }})</span></template>
                <template #amount-cell="{ row }"><span class="num">{{ money(row.original.amount) }}</span></template>
                <template #reason-cell="{ row }">{{ isFeeCompensation(row.original) ? t('production.outsource_index.text_87717454bd59') : row.original.reason }}</template>
                <template #created-cell="{ row }">{{ time(row.original.createdAt) }}</template>
              </UTable>
            </template>
          </UTabs>
        </template>
      </template>
    </USlideover>
  </div>
</template>

<style scoped>
.page { padding: var(--cs-space-4); }
.cs-card { background: var(--cs-surface); border: 1px solid var(--cs-border); border-radius: var(--cs-radius); min-width: 0; }
.cs-card-head { display: flex; align-items: baseline; gap: var(--cs-space-3); padding: var(--cs-space-4) var(--cs-space-5); border-bottom: 1px solid var(--cs-border); }
.cs-card-head h2 { margin: 0; font-size: var(--cs-type-title); font-weight: 650; color: var(--cs-text); }
.count { color: var(--cs-muted); font-size: var(--cs-font-small); }
.filters { display: flex; gap: var(--cs-space-3); align-items: center; flex-wrap: wrap; padding: var(--cs-space-4) var(--cs-space-5); }
.pager { display: flex; justify-content: flex-end; padding: var(--cs-space-4) var(--cs-space-5); }
.hint { margin: 0 0 var(--cs-space-2); color: var(--cs-muted); font-size: var(--cs-font-small); }
.muted { color: var(--cs-muted); }
.warn { color: var(--cs-warning); font-weight: 600; }
.num { font-variant-numeric: tabular-nums; }
.state { padding: var(--cs-space-4); color: var(--cs-muted); }
.state.error { color: var(--cs-danger); }
.summary { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--cs-space-3); margin: 0; padding: var(--cs-space-3) var(--cs-space-4); background: var(--cs-surface-subtle); border: 1px solid var(--cs-border); border-radius: var(--cs-radius-sm); }
.summary dt { font-size: var(--cs-font-small); color: var(--cs-muted); }
.summary dd { margin: 2px 0 0; color: var(--cs-text); }
.summary .wide { grid-column: 1 / -1; }
:deep(.cs-table th) { height: 32px; padding-block: 4px; font-size: var(--cs-font-small); font-weight: 500; color: var(--cs-muted); background: var(--cs-surface-subtle); white-space: nowrap; }
:deep(.cs-table td) { font-size: 13px; padding-block: 0; height: var(--cs-row-height); color: var(--cs-text); border-color: var(--cs-border); }
:deep(.clickable tbody tr) { cursor: pointer; }
:deep(.clickable tbody tr:hover td) { background: var(--cs-primary-soft); }
</style>
<style>
/* USlideover 自带 sm:max-w-md，同名工具类合并不掉；宽度直接用一条全局规则 */
.cs-outsource-slide { width: 100%; max-width: min(1080px, 92vw) !important; }
</style>
