<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { translateUnitLabel } from '@/i18n/unitLabels'
/**
 * Sprint 2 Track I — U-FOOTER-1 TableFooter.
 * Web-admin counterpart to RN frontend/CretasFoodTrace/src/components/list/StickyFooterSummary.tsx.
 * El-pagination + summary stats + 📊 AI / 📤 export same row.
 */
import { computed } from 'vue'
import { ElPagination, ElButton, ElIcon } from 'element-plus'
import { DataAnalysis, Download } from '@element-plus/icons-vue'
import { usePermissionStore } from '@/store/modules/permission'
import { factoryViewContext } from '@/store/modules/platformFactoryContext'
import type { SummaryStat, ListSummaryPagination } from '@/types/listSummary'

const { t: localize } = useT();

interface Props {
  stats: SummaryStat[]
  pagination?: ListSummaryPagination
  loading?: boolean
  emptyText?: string
  showAi?: boolean
  showExport?: boolean
  /**
   * 金额统计按哪种价格权限显示 (S5-12): default = 原价格权限; purchase = 配置的采购读;
   * both = 两者都要 (退货合计不分采购 / 销售退货)。
   */
  priceGate?: 'default' | 'purchase' | 'both'
}

const props = withDefaults(defineProps<Props>(), {
  loading: false,
  showAi: true,
  showExport: true,
  priceGate: 'default',
})

const emit = defineEmits<{
  'page-change': [page: number]
  'page-size-change': [size: number]
  'ai-analyze': []
  export: []
}>()

const permissionStore = usePermissionStore()
const canViewPrice = computed(() => {
  if (props.priceGate === 'purchase') return permissionStore.canViewPurchasePrice
  if (props.priceGate === 'both') return permissionStore.canViewPrice && permissionStore.canViewPurchasePrice
  return permissionStore.canViewPrice
})

const visibleStats = computed(() =>
  props.stats.filter((s) => !s.canViewPrice || canViewPrice.value),
)

// The group unit lives in the label even when the value itself is a percentage.
function formatLabel(stat: SummaryStat): string {
  return (stat.localizedLabel ?? stat.label).replace(/ \(([^()]+)\)$/, (_, unit: string) =>
    ` (${translateUnitLabel(unit)})`)
}

function formatValue(stat: SummaryStat): string {
  const { value, format } = stat
  const rawUnit = stat.localizedUnit ?? stat.unit
  const translated = rawUnit && translateUnitLabel(rawUnit)
  const unit = translated === rawUnit ? rawUnit : ` ${translated}`
  if (value == null || value === '') return '—'
  const isNum = typeof value === 'number' || (typeof value === 'string' && !Number.isNaN(Number(value)))
  if (!isNum && format !== 'currency' && format !== 'percent' && format !== 'number') {
    return String(value) + (unit ?? '')
  }
  const num = typeof value === 'number' ? value : Number(value)
  switch (format) {
    case 'currency':
      return `${unit ?? '¥'}${num.toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
    case 'percent':
      return `${num.toFixed(1)}${unit ?? '%'}`
    case 'number':
      return `${num.toLocaleString()}${unit ?? ''}`
    default:
      return `${num}${unit ?? ''}`
  }
}
</script>

<template>
  <div class="table-footer">
    <div class="stats">
      <template v-if="factoryViewContext">
        <span class="empty">{{ localize('common.tablefooter.text_08e3beb3c2ec') }}</span>
      </template>
      <template v-else-if="loading">
        <span class="loading">{{ localize('common.tablefooter.text_4927a53bcc88') }}</span>
      </template>
      <template v-else-if="visibleStats.length === 0">
        <span class="empty">{{ emptyText ?? localize('common.tablefooter.text_497c85690c4c') }}</span>
      </template>
      <template v-else>
        <span v-for="(stat, i) in visibleStats" :key="`${stat.label}-${i}`" class="stat-item">
          <span class="stat-label">{{ formatLabel(stat) }}</span>
          <span class="stat-value">
            {{ formatValue(stat) }}
            <span v-if="stat.trend" :class="['trend', stat.trend]">
              {{ stat.trend === 'up' ? '↑' : stat.trend === 'down' ? '↓' : '·' }}{{ stat.trendDelta != null ? Math.abs(stat.trendDelta).toFixed(1) : '' }}
            </span>
          </span>
        </span>
      </template>
    </div>

    <ElPagination
      v-if="pagination"
      :current-page="pagination.currentPage"
      :total="pagination.totalItems"
      :page-size="pagination.pageSize"
      layout="prev, pager, next, jumper"
      class="pagination"
      @current-change="(p: number) => emit('page-change', p)"
      @size-change="(s: number) => emit('page-size-change', s)"
    />

    <div v-if="!factoryViewContext" class="actions">
      <ElButton v-if="showAi" link size="small" @click="emit('ai-analyze')" :title="localize('common.tablefooter.title_bb9b1e6e7712')">
        <ElIcon><DataAnalysis /></ElIcon>
        <span class="action-text">{{ localize('common.tablefooter.text_bb9b1e6e7712') }}</span>
      </ElButton>
      <ElButton v-if="showExport" link size="small" @click="emit('export')" :title="localize('common.tablefooter.title_76420433f22d')">
        <ElIcon><Download /></ElIcon>
        <span class="action-text">{{ localize('common.tablefooter.text_76420433f22d') }}</span>
      </ElButton>
    </div>
  </div>
</template>

<style scoped>
.table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 16px;
  background-color: #f8f9fa;
  border-top: 1px solid #e0e0e0;
  min-height: 50px;
  flex-wrap: wrap;
}

.stats {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 16px;
  flex: 1 1 auto;
  min-width: 0;
}

.stat-item {
  display: inline-flex;
  align-items: baseline;
  gap: 4px;
  white-space: nowrap;
}

.stat-label {
  font-size: 12px;
  color: #666;
}

.stat-value {
  font-size: 14px;
  font-weight: 600;
  color: #222;
}

.trend {
  font-size: 12px;
  margin-left: 4px;
}

.trend.up {
  color: #2e7d32;
}

.trend.down {
  color: #c62828;
}

.trend.flat {
  color: #999;
}

.loading,
.empty {
  font-size: 13px;
  color: #999;
  font-style: italic;
}

.pagination {
  flex-shrink: 0;
}

.actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.action-text {
  margin-left: 4px;
}
</style>
