<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { CompatTable, CompatTableColumn } from '@/components/compat';
import { CompatButton, CompatEmpty, CompatInput, CompatTag, CompatTooltip } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * PendingQueue.vue — 未完成生产计划队列 (Clerk View)
 *
 * 显示所有 PENDING 和 IN_PROGRESS 状态的生产计划，按计划日期升序（最紧迫的排最前）。
 * 设计原则：防呆 (fool-proof) — 文员只需看"还差什么"，不需要理解状态机。
 *
 * 数据来源：直接调用现有分页端点两次（PENDING + IN_PROGRESS），前端合并排序。
 * 后端无需任何修改。
 */
import { useWorkspaceListRefresh } from '@/composables/useWorkspaceListRefresh';
import { ref, computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { get } from '@/api/request';

import { Refresh, Search, WarningFilled } from '@element-plus/icons-vue';
import type { TableRow } from '@/types/api';

const router = useRouter();
const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);

// ==================== Data ====================
const loading = ref(false);
const planRows = ref<TableRow[]>([]);
const lastRefreshedAt = ref<string>('');

/**
 * 两路请求各自的「问到了没有」。
 *
 * ⛔ 不能用 `planRows.length` 反推 —— 请求失败时 planRows 也是空数组,
 * 那样「一条都没查到」会被印成「确实是 0 条」, 而 0 在筛选胶囊上恰好是
 * 「这一类没有」的样子。两件事含义相反, 界面上必须分得开。
 */
const pendingLoaded = ref(false);
const inProgressLoaded = ref(false);

// ==================== Filter ====================
const keyword = ref('');

/** 状态胶囊的选中项。OVERDUE 是「紧迫度」维度, 与前两个状态正交, 这里作为单选视图并列。 */
type QueueFilterKey = 'ALL' | 'PENDING' | 'IN_PROGRESS' | 'OVERDUE';
const statusFilter = ref<QueueFilterKey>('ALL');

/**
 * 只经过关键词过滤的行 —— **胶囊计数的口径基准**。
 *
 * 计数必须与「点下去之后会看到多少条」完全一致, 所以计数算在关键词过滤【之后】、
 * 状态过滤【之前】。否则搜索框一输入, 胶囊上的数就和表格里的行数对不上。
 */
const keywordRows = computed(() => {
  const kw = keyword.value.trim().toLowerCase();
  if (!kw) return planRows.value;
  return planRows.value.filter((row) => {
    return (
      String(row.planNumber || '').toLowerCase().includes(kw) ||
      String(row.productTypeName || row.productName || '').toLowerCase().includes(kw) ||
      String(row.sourceCustomerName || '').toLowerCase().includes(kw)
    );
  });
});

// ==================== Load ====================
async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    // Fetch PENDING and IN_PROGRESS in parallel using the existing list endpoint
    // Each call uses sortBy=plannedDate ASC so results come pre-sorted per group
    //
    // ⛔ 这里【曾经】是 `Promise.all` —— 它在任一路 reject 时整体 reject,
    // 于是 catch 把**另一路已经读到的真实条数**一起抹成「没问到」。
    // 两路是两个独立读数, 一路挂了不该让另一路的有效读数陪葬 ⇒ allSettled。
    const [pendingSettled, inProgressSettled] = await Promise.allSettled([
      get(`/${factoryId.value}/production-plans`, {
        params: {
          page: 1,
          size: 200,
          status: 'PENDING',
          sortBy: 'plannedDate',
          sortDirection: 'ASC',
        },
      }),
      get(`/${factoryId.value}/production-plans`, {
        params: {
          page: 1,
          size: 200,
          status: 'IN_PROGRESS',
          sortBy: 'plannedDate',
          sortDirection: 'ASC',
        },
      }),
    ]);

    /**
     * 一路的结果 → `TableRow[] | null`。
     * `null` = 没问到(reject / success:false / 没有 data), ⛔ 与「问到了但是 0 条」严格分开。
     */
    function rowsOf(
      settled: PromiseSettledResult<{ success?: boolean; data?: { content?: TableRow[] } }>
    ): TableRow[] | null {
      if (settled.status !== 'fulfilled') {
        console.error('[未完成队列] 一路请求失败', settled.reason);
        return null;
      }
      const res = settled.value;
      if (res?.success !== true || !res.data) return null;
      return res.data.content || [];
    }

    const pendingList = rowsOf(pendingSettled);
    const inProgressList = rowsOf(inProgressSettled);
    pendingLoaded.value = pendingList !== null;
    inProgressLoaded.value = inProgressList !== null;

    // Merge then sort by plannedDate ascending (nulls last)
    const merged = [...(pendingList ?? []), ...(inProgressList ?? [])];
    merged.sort((a, b) => {
      const da = String(a.plannedDate || '');
      const db = String(b.plannedDate || '');
      if (!da && !db) return 0;
      if (!da) return 1; // null dates go last
      if (!db) return -1;
      return da < db ? -1 : da > db ? 1 : 0;
    });

    planRows.value = merged;
    lastRefreshedAt.value = new Date().toLocaleTimeString('zh-CN', {
      hour: '2-digit',
      minute: '2-digit',
    });

    if (pendingList === null || inProgressList === null) {
      ElMessage({ message: t('production.plans_pendingqueue.message_32ce6dacdc02'), type: 'error', duration: 0, showClose: true });
    }
  } catch (e) {
    console.error('[未完成队列] 加载失败', e);
    pendingLoaded.value = false;
    inProgressLoaded.value = false;
    planRows.value = [];
    ElMessage({ message: t('production.plans_pendingqueue.message_361127153943'), type: 'error', duration: 0, showClose: true });
  } finally {
    loading.value = false;
  }
}

useWorkspaceListRefresh(loadData);

// ==================== Status helpers ====================
function getStatusType(status: string): '' | 'success' | 'warning' | 'info' | 'danger' {
  const map: Record<string, '' | 'success' | 'warning' | 'info' | 'danger'> = {
    PENDING: 'info',
    PLANNED: 'info',
    PREPARED: 'info',
    IN_PROGRESS: 'warning',
  };
  return map[String(status).toUpperCase()] ?? 'info';
}

function getStatusText(status: string): string {
  const map: Record<string, string> = {
    PENDING: t('production.plans_pendingqueue.display_637da5612300'),
    PLANNED: t('production.plans_pendingqueue.display_637da5612300'),
    PREPARED: t('production.plans_pendingqueue.display_2a2fd29bd27a'),
    IN_PROGRESS: t('production.plans_pendingqueue.display_dc9591e56d50'),
  };
  return map[String(status).toUpperCase()] ?? status;
}

// 防呆 Rule 1: 存货生产(SAFETY_STOCK)等无「计划数量」字段的计划落地为 0/null，
// 裸 "0" 紧邻状态标签会被文员误读成异常/漏填，明确降级为 "—"。
function formatPlannedQuantity(v: number | null | undefined): string {
  if (v == null || v === 0) return '—';
  return String(v);
}

// ==================== Urgency / Shortage ====================

/**
 * 返回日期紧迫性级别:
 *  'overdue'  — 计划日期已过期
 *  'urgent'   — 今日或明日到期
 *  'soon'     — 3天内到期
 *  'normal'   — 4天以上
 */
function getDateUrgency(
  plannedDate: unknown
): 'overdue' | 'urgent' | 'soon' | 'normal' | 'unknown' {
  if (!plannedDate) return 'unknown';
  const target = new Date(String(plannedDate));
  if (isNaN(target.getTime())) return 'unknown';
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  target.setHours(0, 0, 0, 0);
  const diffDays = Math.floor(
    (target.getTime() - today.getTime()) / (1000 * 60 * 60 * 24)
  );
  if (diffDays < 0) return 'overdue';
  if (diffDays <= 1) return 'urgent';
  if (diffDays <= 3) return 'soon';
  return 'normal';
}

function getDateUrgencyTag(row: TableRow): {
  text: string;
  type: '' | 'success' | 'warning' | 'info' | 'danger';
  tooltip: string;
} {
  const urgency = getDateUrgency(row.plannedDate);
  switch (urgency) {
    case 'overdue':
      return {
        get text() { return t('production.plans_pendingqueue.display_203fd19b314a'); },
        type: 'danger',
        tooltip: t('production.plans_pendingqueue.display_9f49304f1cda', { date: row.plannedDate }),
      };
    case 'urgent':
      return {
        get text() { return t('production.plans_pendingqueue.display_a96c6eca66e0'); },
        type: 'danger',
        tooltip: t('production.plans_pendingqueue.display_8a0065beed9d', { date: row.plannedDate }),
      };
    case 'soon':
      return {
        get text() { return t('production.plans_pendingqueue.display_e2d0c532dc4a'); },
        type: 'warning',
        tooltip: t('production.plans_pendingqueue.display_669ac8a39333', { date: row.plannedDate }),
      };
    case 'normal':
      return { text: '', type: 'info', tooltip: '' };
    default:
      return { text: '', type: 'info', tooltip: '' };
  }
}

/**
 * 是否有开工阻断风险 (N1 后端已放行警告，但前端仍提示文员关注)
 * 使用 isUrgent 字段（CR < 1）作为代理指标; 真实缺料需看 transfer 记录
 */
function hasMaterialRisk(row: TableRow): boolean {
  // isUrgent: CR < 1 = 期望完工时间 < 工期，通常伴随资源压力
  return row.isUrgent === true;
}

// ==================== Counts ====================
/**
 * 计数三态: 问到了就印(**含 0**), 没问到印 `—`。
 *
 * `null` 专门表示「这一路没问到」, ⛔ 不许 `?? 0` 兜底 —— 那会把
 * 「接口挂了」翻译成「这一类一条都没有」, 而后者正是用户点进去之前想知道的事。
 */
function rowIsPending(r: TableRow): boolean {
  return String(r.status).toUpperCase() === 'PENDING';
}
function rowIsInProgress(r: TableRow): boolean {
  return String(r.status).toUpperCase() === 'IN_PROGRESS';
}

/** 待执行只由 PENDING 那一路供给 ⇒ 只看它问到没有。 */
const pendingCount = computed<number | null>(() =>
  pendingLoaded.value ? keywordRows.value.filter(rowIsPending).length : null
);
const inProgressCount = computed<number | null>(() =>
  inProgressLoaded.value ? keywordRows.value.filter(rowIsInProgress).length : null
);
/** 「全部」和「已超期」横跨两路 ⇒ 任一路没问到就都不算数。 */
const bothLoaded = computed(() => pendingLoaded.value && inProgressLoaded.value);
const allCount = computed<number | null>(() =>
  bothLoaded.value ? keywordRows.value.length : null
);
const overdueCount = computed<number | null>(() =>
  bothLoaded.value
    ? keywordRows.value.filter((r) => getDateUrgency(r.plannedDate) === 'overdue').length
    : null
);

/** 读到就印(含 0), 读不到印 `—`。 */
function formatCount(n: number | null): string {
  return n === null ? '—' : String(n);
}

// ==================== Status filter ====================
/**
 * 表格实际渲染的行 = 关键词过滤 ∩ 状态胶囊。
 * 胶囊的计数正是在 `keywordRows` 上算的, 所以「点之前看到的数」==「点之后的行数」。
 */
const filteredRows = computed(() => {
  const rows = keywordRows.value;
  switch (statusFilter.value) {
    case 'PENDING':
      return rows.filter(rowIsPending);
    case 'IN_PROGRESS':
      return rows.filter(rowIsInProgress);
    case 'OVERDUE':
      return rows.filter((r) => getDateUrgency(r.plannedDate) === 'overdue');
    default:
      return rows;
  }
});

/** 再点一次已选中的胶囊 = 取消筛选, 回到「全部」。 */
function selectStatus(key: QueueFilterKey): void {
  statusFilter.value = statusFilter.value === key && key !== 'ALL' ? 'ALL' : key;
}

const CAPSULE_LABEL: Record<QueueFilterKey, string> = {
  ALL: t('production.plans_pendingqueue.display_5c55a67935af'),
  PENDING: t('production.plans_pendingqueue.display_637da5612300'),
  IN_PROGRESS: t('production.plans_pendingqueue.display_dc9591e56d50'),
  OVERDUE: t('production.plans_pendingqueue.display_203fd19b314a'),
};

/**
 * 空表的说法必须跟着**为什么空**走 —— 三种「空」含义完全不同:
 *   ① 没问到          → 我们什么都不知道
 *   ② 筛掉了          → 队列里有计划, 只是这一类没有(⚠️「已超期 0」是好消息)
 *   ③ 队列真的是空的  → 没有未完成计划
 * ⛔ 一律说「暂无未完成计划」会把 ② 说成 ③: 用户筛「已超期」看到「暂无未完成计划」,
 * 会以为整个队列空了。
 */
const emptyDescription = computed(() => {
  if (!bothLoaded.value) return t('production.plans_pendingqueue.display_7750cb39c81e');
  if (statusFilter.value !== 'ALL') {
    return t('production.plans_pendingqueue.display_d5943de53cfd', { filter: CAPSULE_LABEL[statusFilter.value] });
  }
  return keyword.value.trim() ? t('production.plans_pendingqueue.display_bef1cb97197b') : t('production.plans_pendingqueue.display_4c0cec3e6296');
});

// ==================== Navigation ====================
function goToPlanList() {
  router.push('/production/plans');
}

const tableDisplay = useBusinessTableColumns({
  storageKey: 'production-plans-pendingqueue-0-columns',
  columns: () => [
    { key: 'product', get label() { return t('production.plans_pendingqueue.label_aea82737cc01'); } },
    { key: 'plannedQuantity', get label() { return t('production.plans_pendingqueue.label_ad4af312dbc2'); } },
    { key: 'reportedQuantity', get label() { return t('production.plans_pendingqueue.label_43aa5510d168'); } },
    { key: 'plannedDate', get label() { return t('production.plans_pendingqueue.label_011247215d19'); } },
    { key: 'status', get label() { return t('production.plans_pendingqueue.label_6320b4a8722a'); } },
    { key: 'reportingMode', get label() { return t('production.plans_pendingqueue.label_32ac10e7e9ae'); } },
    { key: 'materials', get label() { return t('production.plans_pendingqueue.label_6446454e8e36'); } },
    { key: 'progress', get label() { return t('production.plans_pendingqueue.label_0e9a450f5823'); } },
    { key: 'source', get label() { return t('production.plans_pendingqueue.label_a488e93d69cc'); } },
  ],
  defaults: ['product', 'plannedQuantity', 'reportedQuantity', 'plannedDate', 'status', 'reportingMode', 'materials', 'progress', 'source'],
  max: 9,
});
const { visibleKeys: tableDisplayKeys, columns: tableDisplayColumns } = tableDisplay;
</script>

<template>
  <div class="pending-queue-page">
    <!-- Header -->
    <div class="queue-header">
      <div class="queue-header-left">
        <h2 class="queue-title">{{ t('production.plans_pendingqueue.text_f6fccf8954b3') }}</h2>
        <span class="queue-subtitle">{{ t('production.plans_pendingqueue.text_125555adaf65') }}</span>
      </div>
      <div class="queue-header-right">
        <CompatButton :icon="Refresh" :loading="loading" @click="loadData">{{ t('production.plans_pendingqueue.action_aee887434131') }}</CompatButton>
        <UButton color="info" variant="link" @click="goToPlanList">{{ t('production.plans_pendingqueue.action_ec8f3ce6b076') }}</UButton>
      </div>
    </div>

    <!-- Summary badges — 同时是筛选入口: 数就是「点下去会看到多少条」 -->
    <div class="summary-row">
      <button
        type="button"
        class="status-capsule capsule-all"
        :class="{ 'capsule-active': statusFilter === 'ALL' }"
        data-capsule="ALL"
        :aria-pressed="statusFilter === 'ALL'"
        @click="selectStatus('ALL')"
      >
        {{ t('production.plans_pendingqueue.text_5c55a67935af') }} <strong class="capsule-count">{{ formatCount(allCount) }}</strong>
      </button>
      <button
        type="button"
        class="status-capsule capsule-pending"
        :class="{ 'capsule-active': statusFilter === 'PENDING' }"
        data-capsule="PENDING"
        :aria-pressed="statusFilter === 'PENDING'"
        @click="selectStatus('PENDING')"
      >
        {{ t('production.plans_pendingqueue.text_637da5612300') }} <strong class="capsule-count">{{ formatCount(pendingCount) }}</strong>
      </button>
      <button
        type="button"
        class="status-capsule capsule-progress"
        :class="{ 'capsule-active': statusFilter === 'IN_PROGRESS' }"
        data-capsule="IN_PROGRESS"
        :aria-pressed="statusFilter === 'IN_PROGRESS'"
        @click="selectStatus('IN_PROGRESS')"
      >
        {{ t('production.plans_pendingqueue.text_dc9591e56d50') }} <strong class="capsule-count">{{ formatCount(inProgressCount) }}</strong>
      </button>
      <!--
        ⛔ 不加 `v-if="overdueCount > 0"`: 胶囊消失时「0 条超期」和「没问到」
        长得一模一样, 而「今天一条都没超期」正是文员最想确认的好消息。
      -->
      <button
        type="button"
        class="status-capsule capsule-overdue"
        :class="{ 'capsule-active': statusFilter === 'OVERDUE' }"
        data-capsule="OVERDUE"
        :aria-pressed="statusFilter === 'OVERDUE'"
        @click="selectStatus('OVERDUE')"
      >
        {{ t('production.plans_pendingqueue.text_f5b4830f67f9') }} <strong class="capsule-count">{{ formatCount(overdueCount) }}</strong>
      </button>
      <span v-if="lastRefreshedAt" class="refresh-time">{{ t('production.plans_pendingqueue.text_2ae6c8b76cb6') }} {{ lastRefreshedAt }}</span>
    </div>

    <!-- Search filter -->
    <div class="filter-row">
      <CompatInput
        v-model="keyword"
        :placeholder="t('production.plans_pendingqueue.placeholder_3069b97f54bd')"
        :prefix-icon="Search"
        clearable
        style="width: 320px"
      />
      <span class="filter-count">
        {{ t('production.plans_pendingqueue.text_76e547a8fa54') }} <strong>{{ filteredRows.length }}</strong> {{ t('production.plans_pendingqueue.text_6faae6edbe50') }}
      </span>
    </div>

    <!-- Table -->
    <div class="mb-2 flex justify-end">
      <ListColumnSelector
        v-model="tableDisplayKeys"
        :columns="tableDisplayColumns"
        :max="9"
        @reset="tableDisplay.reset"
      />
    </div>
    <CompatTable class="business-list-table"
      :data="filteredRows"
      :loading="loading"
      :empty-text="emptyDescription"
      stripe
      border
      style="width: 100%"
      :row-class-name="
        ({ row }: { row: { plannedDate?: string } }) => {
          const u = getDateUrgency(row.plannedDate);
          if (u === 'overdue') return 'row-overdue';
          if (u === 'urgent') return 'row-urgent';
          return '';
        }
      "
    >
      <!-- 计划编号 -->
      <CompatTableColumn key="planNumber" prop="planNumber" :label="t('production.plans_pendingqueue.label_c68a7f735afe')" width="160" fixed="left" />

      <!-- 产品 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('product')" key="product" :label="t('production.plans_pendingqueue.label_aea82737cc01')" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">
          {{ row.productTypeName || row.productName || row.productTypeId || '-' }}
        </template>
      </CompatTableColumn>

      <!-- 客户 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('plannedQuantity')" key="plannedQuantity"
        prop="sourceCustomerName"
        :label="t('production.plans_pendingqueue.label_ad4af312dbc2')"
        min-width="120"
        show-overflow-tooltip
      />

      <!-- 计划数量 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('reportedQuantity')" key="reportedQuantity"
        :label="t('production.plans_pendingqueue.label_43aa5510d168')"
        width="100"
        align="right"
      >
        <template #default="{ row }">{{ formatPlannedQuantity(row.plannedQuantity) }}</template>
      </CompatTableColumn>

      <!-- 计划日期 + 紧迫度 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('plannedDate')" key="plannedDate" :label="t('production.plans_pendingqueue.label_011247215d19')" width="160" align="center">
        <template #default="{ row }">
          <div class="date-cell">
            <span>{{ row.plannedDate || '-' }}</span>
            <CompatTooltip
              v-if="getDateUrgencyTag(row).text"
              :content="getDateUrgencyTag(row).tooltip"
              placement="top"
            >
              <CompatTag
                :type="getDateUrgencyTag(row).type"
                size="small"
                style="margin-left: 4px"
              >{{ getDateUrgencyTag(row).text }}</CompatTag>
            </CompatTooltip>
          </div>
        </template>
      </CompatTableColumn>

      <!-- 状态 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('status')" key="status" :label="t('production.plans_pendingqueue.label_6320b4a8722a')" width="100" align="center">
        <template #default="{ row }">
          <CompatTag :type="getStatusType(row.status)" size="small">
            {{ getStatusText(row.status) }}
          </CompatTag>
        </template>
      </CompatTableColumn>

      <!-- 报工模式 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('reportingMode')" key="reportingMode" :label="t('production.plans_pendingqueue.label_32ac10e7e9ae')" width="90" align="center">
        <template #default="{ row }">
          <UBadge variant="soft"
            v-if="row.skipProcessReporting === false"
            color="warning"
            size="sm"
            :title="t('production.plans_pendingqueue.title_9c4db651846b')"
          >{{ t('production.plans_pendingqueue.text_0ccc3e54cd13') }}</UBadge>
          <UBadge variant="soft" v-else color="info" size="sm" :title="t('production.plans_pendingqueue.title_9ea97a63bf52')">
            {{ t('production.plans_pendingqueue.text_1287b1f994d8') }}
          </UBadge>
        </template>
      </CompatTableColumn>

      <!-- 物料风险 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('materials')" key="materials" :label="t('production.plans_pendingqueue.label_6446454e8e36')" width="90" align="center">
        <template #default="{ row }">
          <CompatTooltip
            v-if="hasMaterialRisk(row)"
            :content="t('production.plans_pendingqueue.content_3323b3cfed9e')"
            placement="top"
          >
            <UBadge color="error" size="sm" variant="outline">
              <span><WarningFilled /></span>
              {{ t('production.plans_pendingqueue.text_7a543bdcde25') }}
            </UBadge>
          </CompatTooltip>
          <span v-else class="material-ok">✓</span>
        </template>
      </CompatTableColumn>

      <!-- 指派主管 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('progress')" key="progress"
        prop="assignedSupervisorName"
        :label="t('production.plans_pendingqueue.label_0e9a450f5823')"
        width="90"
        show-overflow-tooltip
      />

      <!-- 来源 -->
      <CompatTableColumn v-if="tableDisplay.isVisible('source')" key="source" :label="t('production.plans_pendingqueue.label_a488e93d69cc')" width="90" align="center">
        <template #default="{ row }">
          <UBadge variant="soft"
            v-if="String(row.planNumber || '').startsWith('SEC-')"
            color="warning"
            size="sm"
          >{{ t('production.plans_pendingqueue.text_a9c95c3293fb') }}</UBadge>
          <UBadge variant="soft"
            v-else-if="row.sourceType === 'CUSTOMER_ORDER'"
            color="primary"
            size="sm"
          >{{ t('production.plans_pendingqueue.text_1fa1f762cd49') }}</UBadge>
          <UBadge variant="soft" v-else-if="row.sourceType === 'AI_FORECAST'" color="success" size="sm">
            {{ t('production.plans_pendingqueue.text_5bc21e98c136') }}
          </UBadge>
          <UBadge variant="soft" v-else size="sm">{{ t('production.plans_pendingqueue.text_962f41ef825b') }}</UBadge>
        </template>
      </CompatTableColumn>

      <!-- 操作 -->
      <CompatTableColumn key="actions" :label="t('production.plans_pendingqueue.label_ed31fbb483ee')" width="100" fixed="right" align="center">
        <template #default="{ row }">
          <UButton
            color="primary"
            variant="link"
            size="sm"
            @click="router.push(`/production/plans?highlight=${row.id}`)"
          >
            {{ t('production.plans_pendingqueue.action_aed5b2af529b') }}
          </UButton>
        </template>
      </CompatTableColumn>
    </CompatTable>

    <!-- Empty hint -->
    <div v-if="!loading && filteredRows.length === 0" class="empty-hint">
      <CompatEmpty :description="emptyDescription" :image-size="80">
        <UButton color="neutral" variant="outline" v-if="statusFilter !== 'ALL'" @click="selectStatus('ALL')">{{ t('production.plans_pendingqueue.action_657d9cbf45ec') }}</UButton>
        <UButton color="primary" @click="goToPlanList">{{ t('production.plans_pendingqueue.action_5d474ddb210b') }}</UButton>
      </CompatEmpty>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.pending-queue-page {
  padding: 16px 20px;
  min-height: 100%;
  background: var(--el-bg-color-page, #f2f3f5);
}

.queue-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 16px;
  flex-wrap: wrap;
  gap: 8px;

  .queue-header-right {
    display: flex;
    align-items: center;
    gap: 8px;
  }
}

.queue-title {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--el-text-color-primary, var(--cs-text));
}

.queue-subtitle {
  display: block;
  font-size: 12px;
  color: var(--el-text-color-secondary, var(--cs-muted));
  margin-top: 2px;
}

.summary-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

// 状态胶囊 — 用 <button> 而不是 el-tag: 它本来就是一个筛选入口,
// 键盘可达 / aria-pressed 表达选中态, 都是 <button> 自带的。
.status-capsule {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 14px;
  font-size: 14px;
  line-height: 1.4;
  border-radius: 16px;
  border: 1px solid var(--el-border-color, var(--cs-border));
  background: var(--el-fill-color-blank, #fff);
  color: var(--el-text-color-regular, var(--cs-muted));
  cursor: pointer;
  transition: border-color 0.2s, background-color 0.2s, color 0.2s;
}

.status-capsule:hover {
  border-color: var(--el-color-primary, var(--cs-primary));
  color: var(--el-color-primary, var(--cs-primary));
}

.status-capsule:focus-visible {
  outline: 2px solid var(--el-color-primary, var(--cs-primary));
  outline-offset: 2px;
}

.status-capsule .capsule-count {
  font-weight: 600;
}

.status-capsule.capsule-active {
  border-color: var(--el-color-primary, var(--cs-primary));
  background: var(--el-color-primary, var(--cs-primary));
  color: #fff;
}

.status-capsule.capsule-overdue {
  color: var(--el-color-danger, var(--cs-danger));
  border-color: var(--el-color-danger-light-5, #fab6b6);
}

.status-capsule.capsule-overdue:hover {
  border-color: var(--el-color-danger, var(--cs-danger));
  color: var(--el-color-danger, var(--cs-danger));
}

.status-capsule.capsule-overdue.capsule-active {
  background: var(--el-color-danger, var(--cs-danger));
  border-color: var(--el-color-danger, var(--cs-danger));
  color: #fff;
}

.refresh-time {
  font-size: 12px;
  color: var(--el-text-color-placeholder, #c0c4cc);
}

.filter-row {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.filter-count {
  font-size: 13px;
  color: var(--el-text-color-secondary, var(--cs-muted));
}

// Row overdue / urgent highlighting
:deep(.row-overdue) {
  background-color: var(--el-color-danger-light-9, var(--cs-danger-soft)) !important;
}

:deep(.row-urgent) {
  background-color: var(--el-color-warning-light-9, var(--cs-warning-soft)) !important;
}

.date-cell {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 4px;
}

.material-ok {
  color: var(--el-color-success, var(--cs-success));
  font-size: 14px;
}

.empty-hint {
  margin-top: 32px;
  display: flex;
  justify-content: center;
}
</style>
