<script setup lang="ts">
import { CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { incompleteCost } from '@/views/production-analytics/costSummaryTotal'
import { ref, watch } from 'vue'

import { getProductionSummary } from '@/api/productionPlan'
import type { ProductionSummaryDTO } from '@/api/productionPlan'
import { handleCatchError } from '@/utils/errorToast'

const props = defineProps<{
  modelValue: boolean
  factoryId: string
  planId: string
  planNumber?: string
  productName?: string
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', val: boolean): void
}>()

const loading = ref(false)
const summary = ref<ProductionSummaryDTO | null>(null)

watch(
  () => props.modelValue,
  (open) => {
    if (open && props.planId) {
      void loadSummary()
    } else if (!open) {
      summary.value = null
    }
  },
)

async function loadSummary() {
  if (!props.factoryId || !props.planId) return
  loading.value = true
  summary.value = null
  try {
    const res = await getProductionSummary(props.factoryId, props.planId)
    if (res.success && res.data) {
      summary.value = res.data
    } else {
      ElMessage({ message: res.message || t('production.production_summary_dialog.text_281fac41cc29'), type: 'error', duration: 0, showClose: true })
    }
  } catch (e) {
    handleCatchError(e, t('production.production_summary_dialog.text_281fac41cc29'))
  } finally {
    loading.value = false
  }
}

function handleClose() {
  emit('update:modelValue', false)
}

// Fix 1: backend already returns value as percent (e.g. 88.89 means 88.89%) — drop the ×100
function formatYieldRate(rate: number | null | undefined): string {
  if (rate === null || rate === undefined) return '—'
  return `${Number(rate).toFixed(2)} %`
}

function formatCost(cost: number | null, masked: boolean): string {
  if (masked) return t('production.production_summary_dialog.text_2a392451ca61')
  if (cost === null || cost === undefined) return '—'
  return `¥ ${cost.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

// Fix 7: add real item statuses ACTIVE (在制) and DEPLETED (已耗尽)
function batchStatusLabel(status: string): string {
  const map: Record<string, string> = {
    PENDING: t('production.production_summary_dialog.text_999a459c3f3f'),
    IN_PROGRESS: t('production.production_summary_dialog.text_dc9591e56d50'),
    ACTIVE: t('production.production_summary_dialog.text_82c1678dfb76'),
    COMPLETED: t('production.production_summary_dialog.text_f28461bb49c8'),
    DEPLETED: t('production.production_summary_dialog.text_ab7e26edb099'),
    CANCELLED: t('production.production_summary_dialog.text_a37778f17c5f'),
  }
  return map[status] ?? status
}

function batchStatusType(status: string): 'success' | 'warning' | 'danger' | 'info' | '' {
  if (status === 'COMPLETED') return 'success'
  if (status === 'ACTIVE' || status === 'IN_PROGRESS') return 'warning'
  if (status === 'DEPLETED') return 'info'
  if (status === 'CANCELLED') return 'danger'
  return 'info'
}

// Fix 3: identity display prefers props (always populated from list row) over summary fields (may be null)
function resolvedPlanNumber(): string {
  return props.planNumber || summary.value?.planNumber || ''
}

function resolvedProductName(): string {
  return props.productName || summary.value?.productName || ''
}

// Fix 6: detect "no 逐道录入 data" — no batches and no raw input
function hasProcessData(): boolean {
  if (!summary.value) return false
  return (summary.value.batches?.length ?? 0) > 0 || (summary.value.totalRawInput ?? 0) > 0
}
</script>

<template>
  <CompatDialog
    :model-value="modelValue"
    :title="resolvedProductName() || resolvedPlanNumber()
      ? t('production.production_summary_dialog.text_699646983927', { value1: String(resolvedProductName()), value2: String(resolvedPlanNumber()) })
      : t('production.production_summary_dialog.text_4433b03104c1')"
    width="760px"
    top="4vh"
    destroy-on-close
    append-to-body
    @close="handleClose"
  >
    <div v-loading="loading" style="min-height: 120px;">
      <template v-if="!loading && summary">

        <!-- Fix 6: empty state when no 逐道录入 data (no batches + no raw input) -->
        <template v-if="!hasProcessData()">
          <UEmpty :description="t('production.production_summary_dialog.description_bf8b991508f5')" />
        </template>

        <!-- Normal data view -->
        <template v-else>
          <!-- 5 核心指标 -->
          <CompatDescriptions :column="2" border style="margin-bottom: 20px;">
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_167b0c9adcd9')" :span="1">
              <!-- Fix 3: prefer props, fall back to summary -->
              {{ resolvedPlanNumber() }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_4198a6b3c066')" :span="1">
              <!-- Fix 3: prefer props, fall back to summary -->
              {{ resolvedProductName() }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_357ac2ac6ca3')" :span="1">
              <span style="font-size: 15px; font-weight: 600;">
                {{ summary.totalRawInput.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 3 }) }} kg
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_6b4f5e657ca6')" :span="1">
              <span style="font-size: 15px; font-weight: 600;">
                {{ summary.totalFinishedOutput.toLocaleString('zh-CN', { minimumFractionDigits: 0, maximumFractionDigits: 0 }) }}
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_409c74e5954f')" :span="1">
              <span style="font-size: 15px; font-weight: 600;">
                {{ summary.totalFinishedWeight != null
                  ? summary.totalFinishedWeight.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 3 }) + ' kg'
                  : '—' }}
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_1824061e559b')" :span="1">
              {{ summary.remainingSemiFinished.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 3 }) }} kg
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_eca985ea298e')" :span="1">
              <span
                v-if="summary.realYieldRate != null"
                style="font-size: 16px; font-weight: 700;"
                :style="{
                  color: summary.realYieldRate >= 80 ? 'var(--cs-success)' : summary.realYieldRate >= 60 ? 'var(--cs-warning)' : 'var(--cs-danger)'
                }"
              >
                {{ formatYieldRate(summary.realYieldRate) }}
              </span>
              <span v-else style="color: var(--cs-muted); font-size: 13px;">
                {{ summary.yieldNote || '—' }}
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.production_summary_dialog.label_62a99c3d0282')" :span="2">
              <span
                :style="{ color: summary.priceMasked ? 'var(--cs-muted)' : 'inherit', fontStyle: summary.priceMasked ? 'italic' : 'normal' }"
                style="font-size: 15px; font-weight: 600;"
              >
                {{ formatCost(summary.totalCost, summary.priceMasked) }}
              </span>
              <UBadge variant="soft" v-if="summary.priceMasked" color="info" size="sm" style="margin-left: 8px;">{{ t('production.production_summary_dialog.text_d17e65093d0e') }}</UBadge>
              <!-- 2026-09-02: 后端不再把「成本未知」折成 ¥0, 这里把原因说出来, 别让「—」看起来像还没算 -->
              <span
                v-else-if="summary.costComplete === false || (summary.totalCost == null && (summary.costNote || summary.missingCostItems?.length))"
                data-testid="summary-cost-note"
                style="margin-left: 8px; font-size: 12px; font-weight: 400; color: var(--cs-warning);"
              >{{ incompleteCost(summary) }}</span>
            </CompatDescriptionsItem>
          </CompatDescriptions>

          <!-- 批次明细 -->
          <div style="margin-bottom: 8px; font-weight: 600; color: var(--cs-text);">{{ t('production.production_summary_dialog.batch_details_39d1b05d7ae8', { count: summary.batches.length }) }}</div>
          <CompatTable class="cs-table"
            :data="summary.batches"
            border
            size="small"
            style="width: 100%;"
            :max-height="320"
            :empty-text="t('production.production_summary_dialog.empty_text_fb6be2937a27')"
          >
            <CompatTableColumn prop="batchNumber" :label="t('production.production_summary_dialog.label_5cbff62177f5')" min-width="140" />
            <CompatTableColumn :label="t('production.production_summary_dialog.label_648cd106a0b7')" min-width="100">
              <template #default="{ row }">
                <span>{{ row.processName || t('production.production_summary_dialog.text_0125effe87d8', { value1: String(row.processOrder) }) }}</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.production_summary_dialog.label_7f1897134f1b')" min-width="110" align="right">
              <template #default="{ row }">
                {{ row.produced.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 3 }) }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.production_summary_dialog.label_cb92b6aa7903')" min-width="100" align="right">
              <template #default="{ row }">
                {{ row.remaining.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 3 }) }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.production_summary_dialog.label_a87227abddea')" min-width="110" align="center">
              <template #default="{ row }">
                <!-- Fix 1: cumulativeYieldRate also already a percent, no ×100 -->
                {{ formatYieldRate(row.cumulativeYieldRate) }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.production_summary_dialog.label_6320b4a8722a')" min-width="90" align="center">
              <template #default="{ row }">
                <!-- Fix 7: now handles ACTIVE / DEPLETED -->
                <CompatTag :type="batchStatusType(row.status)" size="small">
                  {{ batchStatusLabel(row.status) }}
                </CompatTag>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </template>

      </template>

      <UEmpty v-else-if="!loading && !summary" :description="t('production.production_summary_dialog.description_26eaef096424')" />
    </div>

    <template #footer>
      <UButton color="neutral" variant="outline" @click="handleClose">{{ t('production.production_summary_dialog.text_3fd47edce45b') }}</UButton>
    </template>
  </CompatDialog>
</template>
