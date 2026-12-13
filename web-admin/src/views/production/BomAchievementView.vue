<script setup lang="ts">
import { CompatButton, CompatDatePicker, CompatEmpty, CompatPagination, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, computed, onMounted, watch } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { get } from '@/api/request';

import { Search, Refresh } from '@element-plus/icons-vue';
import { formatDateTimeCell } from '@/utils/tableFormatters';
import {
  summarizeBatch, toMaterialDetail, fetchAllPages, mapWithConcurrency, KPI_BATCH_CAP, type MaterialDetail,
} from './bomAchievementSummary';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { buildBomAchievementAiContexts } from './bomAchievementAiContexts';

// ---------- auth ----------
const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);

// ---------- state ----------
const loading = ref(false);
// B6: KPI 基于「全部批次」, 表格只是对全量结果做前端分页 (之前 KPI 只算当前页那 10 条)
const allRows = ref<BatchRow[]>([]);
const truncated = ref(false);
const serverTotal = ref(0);
const pagination = ref({ page: 1, size: 10, total: 0 });
const tableData = computed(() => {
  const start = (pagination.value.page - 1) * pagination.value.size;
  return allRows.value.slice(start, start + pagination.value.size);
});
const dateRange = ref<[string, string] | null>(null);
// 「问 AI」上下文要分清「没加载 / 加载失败 / 真的没有批次」
const bomLoaded = ref(false);
const bomLoadError = ref('');

// Per-batch expanded detail (materialConsumptions)
const expandedDetails = ref<Record<number, MaterialDetail[]>>({});
const expandLoading = ref<Record<number, boolean>>({});

// ---------- types ----------
interface BatchRow {
  id: number;
  batchNumber: string;
  productTypeName?: string;
  productName?: string;
  plannedQuantity: number;
  actualQuantity: number | null;
  status: string;
  createdAt: string;
  // computed from consumption summary
  plannedTotal?: number;
  /** null: 含工艺保密隐藏的物料, 合计不给 */
  actualTotal?: number | null;
  achievementRate?: number;
  secretHidden?: boolean;
}

interface ConsumptionSummary {
  materialName?: string;
  materialTypeName?: string;
  plannedQuantity?: number;
  actualQuantity?: number;
  unit?: string;
}

// ---------- KPI ----------
const kpi = computed(() => {
  const rows = allRows.value;
  const total = rows.length;
  if (total === 0) return { total: 0, avgRate: null as number | null, overConsumptionCount: 0, minRate: null as number | null };

  // Only include rows that have a real achievementRate (not null/undefined)
  const rowsWithRate = rows.filter(r => r.achievementRate != null);
  const rates = rowsWithRate.map(r => r.achievementRate as number);

  const avg = rates.length > 0 ? rates.reduce((a, b) => a + b, 0) / rates.length : null;
  // ⚠️ 2026-08-28 订正: 这个计数原来写的是 `< 95`, 而卡片标签是「超耗批次数」。
  //   `< 95` 在**成本偏差得分**口径下(后端那个 `1 - |dev|`)确实等于「偏离 >5%」,
  //   两个方向都算 —— 标签和阈值是照那个口径设计的。
  //   但这一列渲染的是**数量比** `actual / planned`, 在这个口径下
  //   `< 95%` 是**用得比计划少**(欠耗), 超耗是 `> 105%` ⇒ **标签的方向是反的**。
  //
  // ⇒ 把设计意图(「偏离计划超过 5% 的批次」)如实译到数量比口径: 两个方向都数,
  //   卡片标签同步改成「用量偏差批次数 (偏离计划 >5%)」——**说清数的是什么**。
  const overCount = rows.filter(
    r => r.achievementRate != null && (r.achievementRate < 95 || r.achievementRate > 105),
  ).length;
  const minRate = rates.length > 0 ? Math.min(...rates) : null;

  return {
    total,
    // 🔴 2026-08-28 部署后**逐屏视觉验收**抓到的: 上一轮只修了「不再编 100%」,
    //   而卡片上「总批次数 8」紧挨着「平均达成率 100%」——那个 100% **只来自 1 个批次**
    //   (另外 7 个没有计划数据, 达成率是「—」)。用户读到的是「8 个批次平均 100%」。
    //
    // ▎不编数字只是第一步; **不说分母仍然会误导**。
    // ⇒ 把「这几个数是基于几个批次算的」一起报出来(本仓「报数时同时报口径」)。
    ratedCount: rowsWithRate.length,
    avgRate: avg != null ? Math.round(avg * 10) / 10 : null,
    overConsumptionCount: overCount,
    minRate: minRate != null ? Math.round(minRate * 10) / 10 : null,
  };
});

// ---------- load ----------
onMounted(() => {
  loadData();
});

async function loadData() {
  if (!factoryId.value) return;

  loading.value = true;
  bomLoadError.value = '';
  try {
    const all = await fetchAllPages<BatchRow>(async (page, size) => {
      const params: Record<string, unknown> = { page, size, status: 'COMPLETED' };
      if (dateRange.value && dateRange.value[0]) {
        params.startDate = dateRange.value[0];
        params.endDate = dateRange.value[1];
      }
      const response = await get<{
        content: BatchRow[];
        totalElements: number;
      }>(`/${factoryId.value}/processing/batches`, { params });
      if (!response.success || !response.data) {
        // 读不到就报错, 不拿已读到的前几页冒充全部
        throw new Error(t('production.production_bomachievementview.text_dc12730005d8'));
      }
      return { content: response.data.content || [], totalElements: response.data.totalElements || 0 };
    });
    // 每个批次的物料汇总都要读 (KPI 要算全部), 限并发
    allRows.value = await mapWithConcurrency(all.items, 8, enrichBatch);
    truncated.value = all.truncated;
    serverTotal.value = all.totalElements;
    pagination.value.total = allRows.value.length;
    const lastPage = Math.max(1, Math.ceil(allRows.value.length / pagination.value.size));
    if (pagination.value.page > lastPage) pagination.value.page = lastPage;
  } catch (error: any) {
    console.error('Failed to load batches:', error);
    bomLoadError.value = error?.message || t('production.production_bomachievementview.text_dc12730005d8');
    if (!error?.actionHint) ElMessage.error(t('production.bomachievementview.message_dc12730005d8'));
  } finally {
    loading.value = false;
    bomLoaded.value = true;
  }
}

async function enrichBatch(batch: BatchRow): Promise<BatchRow> {
  try {
    const res = await get<Record<string, unknown>>(
      `/${factoryId.value}/processing/material-consumptions/batch/${batch.id}/summary`
    );
    if (res.success && res.data) {
      // 后端返回 { items: [...], overallAchievementRate, totalPlannedCost, totalActualCost }
      const items = (res.data.items as Record<string, unknown>[] | undefined) || (Array.isArray(res.data) ? res.data as Record<string, unknown>[] : []);
      if (items.length > 0) {
        // 🔴 2026-08-28: 上面这句「Never fall back to 100 — null means no data」原本就写在
        //   把 100 放进去的那两行**正上方**:
        //
        //     const computedRate = planned > 0 ? … : null;      ← 守卫算出 null
        //     achievementRate: computedRate ?? backendRate …    ← 下一行把守卫扔了
        //
        //   `planned === 0` 时 computedRate 是 null, `?? backendRate` 立刻用后端那个数,
        //   而后端在 totalPlannedCost == 0 时**固定返回 100**。
        //   实拍(f006): 8 个批次里 7 个「计划总量 0」显示成「达成率 100%」。
        //
        // ⚠️ 而且两侧是**两个口径**: 这里是数量比 `actual/planned`, 后端是成本偏差
        //   `1 - |actualCost - plannedCost| / plannedCost`。`??` 把两个语义不同的数
        //   混进同一列, 列名都叫「达成率」—— 一行是比值(超耗 >100%), 另一行是
        //   偏差得分(超耗和欠耗都往下掉)。
        //
        // ⇒ 后端已改为在没有计划成本时下发 null; 这里只留**一个口径**(数量比),
        //   算不出来就是 undefined → 表格与 KPI 都渲染「—」。
        //   计算在 bomAchievementSummary: 工艺保密隐藏的实际量不按 0 计 (独立审查 V2.1 M4)。
        return { ...batch, ...summarizeBatch(items) };
      }
    }
  } catch {
    // Silently fall back — API may not exist yet for some batches
  }
  return {
    ...batch,
    plannedTotal: batch.plannedQuantity ?? 0,
    actualTotal: batch.actualQuantity ?? 0,
    // Never use 100 as a fake default — null means no consumption data available
    achievementRate: batch.plannedQuantity && batch.actualQuantity != null
      ? Math.round((batch.actualQuantity / batch.plannedQuantity) * 1000) / 10
      : undefined,
  };
}

/**
 * 三张派生 KPI 的口径说明 —— 「这几个数是基于几个批次算的」。
 *
 * 🔴 2026-08-28 部署后逐屏验收抓到: 只把「没有计划 ⇒ 达成率 —」修掉还不够。
 * 屏上「总批次数 8」和「平均达成率 100%」并排, 而那个 100% 只来自 **1** 个批次
 * (另外 7 个没有计划数据)。⇒ 报数时同时报口径。
 */
const kpiCaliber = computed(() => {
  const k = kpi.value;
  if (k.total === 0) return '';
  if (truncated.value) return t('production.production_bomachievementview.text_c2cdac11fe5f', [KPI_BATCH_CAP, serverTotal.value]);
  if (k.ratedCount === 0) return t('production.production_bomachievementview.text_a749a72b4b21');
  if (k.ratedCount === k.total) return t('production.production_bomachievementview.text_7cd385045cc8', [k.total]);
  return t('production.production_bomachievementview.text_f1160eb685d3', [k.ratedCount, k.total]);
});

usePageAiContexts(t('production.production_bomachievementview.text_ef6863c692a7'), computed(() => buildBomAchievementAiContexts({
  rows: allRows.value,
  kpi: kpi.value,
  caliber: kpiCaliber.value,
  dateRange: dateRange.value,
  loaded: bomLoaded.value,
  loadError: bomLoadError.value,
})));

// ---------- expand row ----------
async function handleExpandChange(row: BatchRow, expandedRows: BatchRow[]) {
  const isExpanded = expandedRows.some(r => r.id === row.id);
  if (!isExpanded || expandedDetails.value[row.id]) return;

  expandLoading.value[row.id] = true;
  try {
    const res = await get<Record<string, unknown>>(
      `/${factoryId.value}/processing/material-consumptions/batch/${row.id}/summary`
    );
    if (res.success && res.data) {
      // 后端返回 { items: [...] } 或直接数组
      const items = (res.data.items as Record<string, unknown>[] | undefined) || (Array.isArray(res.data) ? res.data as Record<string, unknown>[] : []);
      expandedDetails.value[row.id] = items.map(toMaterialDetail);
    } else {
      expandedDetails.value[row.id] = [];
    }
  } catch {
    expandedDetails.value[row.id] = [];
  } finally {
    expandLoading.value[row.id] = false;
  }
}

// ---------- helpers ----------
function getRateTagType(rate: number | undefined): string {
  if (rate == null) return 'info';
  if (rate >= 95) return 'success';
  if (rate >= 85) return 'warning';
  return 'danger';
}

function getRateColor(rate: number | undefined): string {
  if (rate == null) return '#909399';
  if (rate >= 95) return '#67C23A';
  if (rate >= 85) return '#E6A23C';
  return '#F56C6C';
}

function getStatusType(status: string): string {
  const map: Record<string, string> = {
    PLANNED: 'info', PENDING: 'info',
    IN_PROGRESS: 'warning',
    COMPLETED: 'success',
    CANCELLED: 'danger',
  };
  return map[status?.toUpperCase()] || 'info';
}

function getStatusText(status: string): string {
  const map: Record<string, string> = {
    PLANNED: t('production.production_bomachievementview.text_a8ea49009cbf'), PENDING: t('production.production_bomachievementview.text_a8ea49009cbf'),
    IN_PROGRESS: t('production.production_bomachievementview.text_efc42eb363bc'),
    COMPLETED: t('production.production_bomachievementview.text_f28461bb49c8'),
    CANCELLED: t('production.production_bomachievementview.text_a37778f17c5f'),
  };
  return map[status?.toUpperCase()] || status;
}

function getVarianceClass(variance: number | null): string {
  if (variance == null) return '';
  if (variance > 0) return 'variance-over';
  if (variance < 0) return 'variance-under';
  return '';
}

// ---------- pagination ----------
function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleReset() {
  dateRange.value = null;
  handleSearch();
}

// 全量已在内存里, 翻页不重新请求 (KPI 不随页变)
function handlePageChange(page: number) {
  pagination.value.page = page;
}

function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
}
</script>

<template>
  <div class="page-wrapper">
    <UCard class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('production.bomachievementview.text_ef6863c692a7') }}</span>
            <span class="data-count">{{ t('production.bomachievementview.text_76e547a8fa54') }} {{ pagination.total }} {{ t('production.bomachievementview.text_6016bf63b0ff') }}</span>
          </div>
          <div class="header-right">
            <CompatDatePicker
              v-model="dateRange"
              type="daterange"
              :range-separator="t('production.production_bomachievementview.text_65edbf9f1c67')"
              :start-placeholder="t('production.bomachievementview.start_placeholder_760506491eef')"
              :end-placeholder="t('production.bomachievementview.end_placeholder_895cd52fbbb6')"
              value-format="YYYY-MM-DD"
              style="width: 280px"
              @change="handleSearch"
            />
          </div>
        </div>
      </template>

      <!-- KPI Row -->
      <div class="kpi-row">
        <UCard  class="kpi-card">
          <div class="kpi-value">{{ kpi.total }}</div>
          <div class="kpi-label">{{ t('production.bomachievementview.text_e9f6b75b481e') }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" :style="{ color: kpi.avgRate != null ? getRateColor(kpi.avgRate) : 'var(--cs-muted)' }">
            {{ kpi.avgRate != null ? kpi.avgRate + '%' : '—' }}
          </div>
          <div class="kpi-label">{{ t('production.bomachievementview.text_1ac331b6308b') }}</div>
          <!-- ⚠️ 分母必须写出来: 上一轮修完「不再编 100%」之后, 卡片上仍然是
               「总批次数 8」紧挨着「平均达成率 100%」, 而那个 100% 只来自 1 个批次。
               不编数字只是第一步, **不说分母仍然会误导**。 -->
          <div class="kpi-caliber">{{ kpiCaliber }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" style="color: var(--cs-danger)">{{ kpi.overConsumptionCount }}</div>
          <div class="kpi-label">{{ t('production.bomachievementview.text_987bfe8fe83f') }}</div>
          <div class="kpi-caliber">{{ kpiCaliber }}</div>
        </UCard>
        <UCard  class="kpi-card">
          <div class="kpi-value" :style="{ color: kpi.minRate != null ? getRateColor(kpi.minRate) : 'var(--cs-muted)' }">
            {{ kpi.minRate != null ? kpi.minRate + '%' : '—' }}
          </div>
          <div class="kpi-label">{{ t('production.bomachievementview.text_af1879aae559') }}</div>
          <div class="kpi-caliber">{{ kpiCaliber }}</div>
        </UCard>
      </div>

      <!-- Search bar -->
      <div class="search-bar">
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('production.bomachievementview.action_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="handleReset">{{ t('production.bomachievementview.action_cb5d682bac3d') }}</CompatButton>
      </div>

      <!-- Main Table -->
      <el-table
        :data="tableData"
        v-loading="loading"
        :empty-text="t('production.bomachievementview.empty_text_d4af3cc27d3b')"
        stripe
        border
        style="width: 100%"
        row-key="id"
        @expand-change="handleExpandChange"
      >
        <el-table-column type="expand">
          <template #default="{ row }">
            <div class="expand-content" v-loading="expandLoading[row.id]">
              <CompatTable
                v-if="expandedDetails[row.id] && expandedDetails[row.id].length > 0"
                :data="expandedDetails[row.id]"
                border
                size="small"
                style="margin: 12px 48px"
              >
                <CompatTableColumn prop="materialName" :label="t('production.bomachievementview.label_95ad52ead511')" min-width="150" />
                <CompatTableColumn prop="planned" :label="t('production.bomachievementview.label_bf55a5dff243')" width="120" align="right">
                  <template #default="{ row: r }">
                    {{ r.planned }} {{ r.unit || '' }}
                  </template>
                </CompatTableColumn>
                <CompatTableColumn prop="actual" :label="t('production.bomachievementview.label_0657f20ead41')" width="120" align="right">
                  <template #default="{ row: r }">
                    <span v-if="r.secretHidden" class="secret-hidden" :title="t('production.bomachievementview.title_5001c8c4c3de')">{{ t('production.bomachievementview.text_7b65cacacb2f') }}</span>
                    <span v-else-if="r.actual === null" class="secret-hidden">—</span>
                    <template v-else>{{ r.actual }} {{ r.unit || '' }}</template>
                  </template>
                </CompatTableColumn>
                <CompatTableColumn :label="t('production.bomachievementview.label_51bdd99d5f13')" width="120" align="right">
                  <template #default="{ row: r }">
                    <span v-if="r.variance === null" class="secret-hidden">—</span>
                    <span v-else :class="getVarianceClass(r.variance)">
                      {{ r.variance > 0 ? '+' : '' }}{{ r.variance }} {{ r.unit || '' }}
                    </span>
                  </template>
                </CompatTableColumn>
              </CompatTable>
              <CompatEmpty v-else-if="!expandLoading[row.id]" :description="t('production.bomachievementview.description_a438b9ebff44')" :image-size="60" />
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="batchNumber" :label="t('production.bomachievementview.label_cb5386f1a98a')" width="160" />
        <el-table-column :label="t('production.bomachievementview.label_4198a6b3c066')" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.productTypeName || row.productName || '-' }}
          </template>
        </el-table-column>
        <el-table-column prop="plannedTotal" :label="t('production.bomachievementview.label_6ea71a4b62bc')" width="110" align="right">
          <template #default="{ row }">
            {{ row.plannedTotal != null ? row.plannedTotal : '-' }}
          </template>
        </el-table-column>
        <el-table-column prop="actualTotal" :label="t('production.bomachievementview.label_dba93b4961ab')" width="110" align="right">
          <template #default="{ row }">
            <span v-if="row.secretHidden" class="secret-hidden" :title="t('production.bomachievementview.title_5001c8c4c3de')">{{ t('production.bomachievementview.text_7b65cacacb2f') }}</span>
            <template v-else>{{ row.actualTotal != null ? row.actualTotal : '-' }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.bomachievementview.label_2a3ef806700f')" width="170" align="center">
          <template #default="{ row }">
            <CompatTag
              :type="getRateTagType(row.achievementRate)"
              size="small"
              effect="light"
            >
              {{ row.achievementRate != null ? row.achievementRate + '%' : '-' }}
            </CompatTag>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.bomachievementview.label_6320b4a8722a')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="getStatusType(row.status)" size="small">
              {{ getStatusText(row.status) }}
            </CompatTag>
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('production.bomachievementview.label_07ec86e0f1d4')" width="180" :formatter="formatDateTimeCell" />
      </el-table>

      <!-- Pagination -->
      <div class="pagination-wrapper">
        <CompatPagination
          v-model:current-page="pagination.page"
          v-model:page-size="pagination.size"
          :page-sizes="[10, 20, 50, 100]"
          :total="pagination.total"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="handlePageChange"
          @size-change="handleSizeChange"
        />
      </div>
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

.pagination-wrapper {
  display: flex;
  justify-content: flex-end;
  padding-top: 16px;
  border-top: 1px solid var(--border-color-lighter, var(--cs-border));
  margin-top: 16px;
}

.expand-content {
  min-height: 40px;
}

.secret-hidden {
  color: var(--el-text-color-secondary);
}

.variance-over {
  color: var(--cs-danger);
  font-weight: 600;
}

.variance-under {
  color: var(--cs-success);
  font-weight: 600;
}

@media (max-width: 768px) {
  .kpi-row {
    grid-template-columns: repeat(2, 1fr);
  }
}

.kpi-caliber {
  margin-top: 2px;
  font-size: 11px;
  color: var(--cs-muted);
  line-height: 1.3;
}
</style>
