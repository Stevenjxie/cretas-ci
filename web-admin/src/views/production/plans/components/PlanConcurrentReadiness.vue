<template>
  <section class="readiness-card" data-testid="plan-concurrent-readiness">
    <div class="readiness-header">
      <div>
        <p class="eyebrow">{{ t('production.plan_concurrent_readiness.text_24fefd819ee2') }}</p>
        <h3>{{ t('production.plan_concurrent_readiness.text_6ac71efe0d03') }}</h3>
        <p class="subtitle">{{ t('production.plan_concurrent_readiness.text_b2f1129c8282') }}</p>
      </div>
      <button
        class="primary-button"
        type="button"
        :disabled="loading || !hasScope"
        data-testid="plan-concurrent-readiness-refresh"
        @click="refresh"
      >
        {{ loading ? t('production.plan_concurrent_readiness.text_16647d227ff7') : t('production.plan_concurrent_readiness.text_1fa52c85cc3e') }}
      </button>
    </div>

    <p v-if="!hasScope" class="state-message warning" data-testid="readiness-no-scope">
      {{ t('production.plan_concurrent_readiness.text_b56e6323c9af') }}
    </p>
    <div v-else-if="error" class="state-message error" data-testid="readiness-error">
      <span>{{ error }}</span>
      <button class="link-button" type="button" data-testid="readiness-retry" @click="refresh">{{ t('production.plan_concurrent_readiness.text_b8784c8dd563') }}</button>
    </div>
    <p v-else-if="!result && !loading" class="state-message" data-testid="readiness-idle">
      {{ t('production.plan_concurrent_readiness.text_d4d172e22fb5') }}
    </p>
    <p v-else-if="loading" class="state-message" data-testid="readiness-loading">{{ t('production.plan_concurrent_readiness.text_8156aca6ea44') }}</p>

    <template v-if="result">
      <div class="summary-grid">
        <div><span>{{ t('production.plan_concurrent_readiness.text_d8393f4287a5') }}</span><strong>{{ result.planNumber }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_e555907c3189') }}</span><strong>{{ planStatusText(result.planStatus) }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_291ac1289402') }}</span><strong>{{ result.consideredPlanCount }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_1a584157bf99') }}</span><strong>{{ result.demandThroughDate || t('production.plan_concurrent_readiness.text_a19fcc35fc65') }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_b75848754858') }}</span><strong>{{ result.observedAt }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_69afe65b6b22') }}</span><strong>{{ t('production.plan_concurrent_readiness.text_14d85d4a68d9') }}</strong></div>
      </div>

      <div v-if="result.notes.length" class="notes" data-testid="readiness-notes">
        <strong>{{ t('production.plan_concurrent_readiness.text_4262c45dc797') }}</strong>
        <ul><li v-for="note in result.notes" :key="note">{{ note }}</li></ul>
      </div>

      <div class="section-heading">
        <div>
          <h4>{{ t('production.plan_concurrent_readiness.text_45ae590a290c') }}</h4>
          <p>{{ materialSummary(result.material.reason) }}</p>
        </div>
        <span class="status-pill" :class="statusClass(result.material.status)">{{ statusText(result.material.status) }}</span>
      </div>
      <div class="range-line">
        {{ rangeText(result.material.lowerPercent, result.material.upperPercent) }}
      </div>
      <div v-if="result.material.items.length" class="material-table-wrap">
        <table class="material-table">
          <thead>
            <tr>
              <th>{{ t('production.plan_concurrent_readiness.text_6446454e8e36') }}</th><th>{{ t('production.plan_concurrent_readiness.text_80b19d68b149') }}</th><th>{{ t('production.plan_concurrent_readiness.text_128a7a03668b') }}</th><th>{{ t('production.plan_concurrent_readiness.text_6e682e7162d9') }}</th>
              <th>{{ t('production.plan_concurrent_readiness.text_e54261c4c17f') }}</th><th>{{ t('production.plan_concurrent_readiness.text_9eca9642672c') }}</th><th>{{ t('production.plan_concurrent_readiness.text_d6d4e70cf5cf') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in result.material.items" :key="item.materialTypeId">
              <td>{{ item.materialName }}</td>
              <td>{{ item.unit }}</td>
              <td>{{ quantityText(item.required) }}</td>
              <td>{{ quantityText(item.consumed) }}</td>
              <td>{{ quantityText(item.ownHeldReserved) }}</td>
              <td>{{ quantityText(item.otherUnoccupied) }}</td>
              <td>{{ quantityText(item.stockFree) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="empty-line">{{ t('production.plan_concurrent_readiness.text_77093e85b104') }}</p>

      <div class="section-heading progress-heading">
        <div>
          <h4>{{ t('production.plan_concurrent_readiness.text_1b862a877f0c') }}</h4>
          <p>{{ t('production.plan_concurrent_readiness.text_0905319d4b55') }}</p>
        </div>
        <span class="status-pill" :class="statusClass(result.progress.status)">{{ statusText(result.progress.status) }}</span>
      </div>
      <div class="progress-grid">
        <div><span>{{ t('production.plan_concurrent_readiness.text_19a908ffd1ae') }}</span><strong>{{ quantityText(result.progress.plannedQuantity, result.progress.unit) }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_2bfa8a13150e') }}</span><strong>{{ quantityText(result.progress.receivedQuantity, result.progress.unit) }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_d6822b04178d') }}</span><strong>{{ quantityText(result.progress.remainingQuantity, result.progress.unit) }}</strong></div>
        <div><span>{{ t('production.plan_concurrent_readiness.text_87f4ca20271c') }}</span><strong>{{ percentText(result.progress.completionPercent) }}</strong></div>
      </div>
      <p v-if="result.progress.reason" class="progress-reason">{{ progressReasonText(result.progress.reason) }}</p>
    </template>
  </section>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  getPlanConcurrentReadiness,
  parsePlanConcurrentReadiness,
  type PlanConcurrentReadiness,
} from '@/api/planConcurrentReadiness'

const props = defineProps<{ factoryId: string; planId: string }>()

const loading = ref(false)
const error = ref<string | null>(null)
const result = ref<PlanConcurrentReadiness | null>(null)
let requestSequence = 0
let disposed = false

const hasScope = computed(() => Boolean(props.factoryId.trim() && props.planId.trim()))

watch(() => [props.factoryId, props.planId], () => {
  requestSequence += 1
  loading.value = false
  result.value = null
  error.value = null
})

function errorText(value: unknown): string {
  if (value instanceof Error && value.message) return value.message
  return t('production.plan_concurrent_readiness.text_09128a034ca0')
}

async function refresh(): Promise<void> {
  if (!hasScope.value || loading.value) return
  const requestPlanId = props.planId.trim()
  const sequence = ++requestSequence
  loading.value = true
  error.value = null
  try {
    const response = await getPlanConcurrentReadiness(props.factoryId, props.planId)
    if (response?.success !== true) throw new Error(t('production.plan_concurrent_readiness.text_0feb8ce5889d'))
    const parsed = parsePlanConcurrentReadiness(response?.data)
    if (parsed.planId !== requestPlanId) throw new Error(t('production.plan_concurrent_readiness.text_3f5a6449dd17'))
    if (disposed || sequence !== requestSequence) return
    result.value = parsed
  } catch (cause) {
    if (disposed || sequence !== requestSequence) return
    result.value = null
    error.value = errorText(cause)
  } finally {
    if (!disposed && sequence === requestSequence) loading.value = false
  }
}

function quantityText(value: number | null, unit?: string | null): string {
  if (value === null) return t('production.plan_concurrent_readiness.text_a19fcc35fc65')
  return `${value}${unit ? ` ${unit}` : ''}`
}

function percentText(value: number | null): string {
  return value === null ? t('production.plan_concurrent_readiness.text_a19fcc35fc65') : `${value}%`
}

function rangeText(lower: number | null, upper: number | null): string {
  if (lower === null || upper === null) return t('production.plan_concurrent_readiness.text_4558e85e54a0')
  return t('production.plan_concurrent_readiness.text_54957193826a', { value1: String(lower), value2: String(upper) })
}

function planStatusText(status: string): string {
  const labels: Record<string, string> = {
    PLANNED: t('production.plan_concurrent_readiness.text_c543d8e1dd10'),
    PREPARED: t('production.plan_concurrent_readiness.text_2a2fd29bd27a'),
    PENDING: t('production.plan_concurrent_readiness.text_f7b1916947e7'),
    IN_PROGRESS: t('production.plan_concurrent_readiness.text_dc9591e56d50'),
    PAUSED: t('production.plan_concurrent_readiness.text_8d12fc0d4eb2'),
    PENDING_APPROVAL: t('production.plan_concurrent_readiness.text_e20fafecb51e'),
    COMPLETED: t('production.plan_concurrent_readiness.text_f28461bb49c8'),
    CANCELLED: t('production.plan_concurrent_readiness.text_a37778f17c5f'),
  }
  return labels[status] || t('production.plan_concurrent_readiness.text_b5b981626a27')
}

function statusText(status: string): string {
  return status === 'VERIFIED' ? t('production.plan_concurrent_readiness.text_79a4615321a0') : t('production.plan_concurrent_readiness.text_33df16b4afab')
}

function materialReasonText(reason: string): string {
  const labels: Record<string, string> = {
    OK: t('production.plan_concurrent_readiness.text_18a01cb8c5a8'),
    NO_REMAINING_STANDARD_DEMAND: t('production.plan_concurrent_readiness.text_94b0b30b3cde'),
    NO_TARGET_DEMAND: t('production.plan_concurrent_readiness.text_1323629a88ab'),
    UNKNOWN_COVERAGE: t('production.plan_concurrent_readiness.text_85edb058a5fe'),
    INVALID_FACT: t('production.plan_concurrent_readiness.text_8897f38f8baf'),
    MISSING_STOCK: t('production.plan_concurrent_readiness.text_0afa281901dc'),
    UNIT_CONFLICT: t('production.plan_concurrent_readiness.text_89ad8f96af23'),
  }
  return labels[reason] || t('production.plan_concurrent_readiness.text_fc4653ae706a')
}

function materialSummary(reason: string): string {
  return materialReasonText(reason)
}

function progressReasonText(reason: string): string {
  const labels: Record<string, string> = {
    '实际成品入库口径，排除退货和已冲销入库；不代表尚未入库的报工量，终态不自动等于100%。':
      t('production.plan_concurrent_readiness.text_80d0be42cbe8'),
    OK: t('production.plan_concurrent_readiness.text_410b5ec6d58a'),
    UNKNOWN_COVERAGE: t('production.plan_concurrent_readiness.text_ef028ee1b901'),
    INVALID_FACT: t('production.plan_concurrent_readiness.text_9cbb2f0d949b'),
    MISSING_FINISHED_GOODS: t('production.plan_concurrent_readiness.text_c3bfa386552c'),
  }
  return labels[reason] || t('production.plan_concurrent_readiness.text_21840dd68a0e')
}

function statusClass(status: string): string {
  return status === 'VERIFIED' ? 'success' : status === 'UNVERIFIED' ? 'warning' : 'neutral'
}

defineExpose({ refresh })
onBeforeUnmount(() => {
  disposed = true
  requestSequence += 1
})
</script>

<style lang="scss" scoped>
.readiness-card {
  padding: 20px;
  background: #fff;
  border: 1px solid #edf2f7;
  border-radius: 10px;
  box-shadow: 0 2px 12px rgba(27, 101, 168, 0.06);
  color: #1a2332;
}

.readiness-header, .section-heading, .progress-grid, .summary-grid {
  display: flex;
  gap: 16px;
}

.readiness-header, .section-heading { align-items: flex-start; justify-content: space-between; }
.readiness-header { margin-bottom: 20px; }
.eyebrow { margin: 0 0 4px; color: var(--cs-primary); font-size: 12px; font-weight: 600; }
h3, h4 { margin: 0; }
h3 { font-size: 18px; }
h4 { font-size: 15px; }
.subtitle, .section-heading p, .progress-reason { margin: 6px 0 0; color: var(--cs-muted); font-size: 13px; }
.primary-button, .link-button { cursor: pointer; border: 0; font: inherit; }
.primary-button { padding: 9px 14px; border-radius: 6px; background: var(--cs-primary); color: #fff; }
.primary-button:disabled { cursor: not-allowed; opacity: .55; }
.link-button { margin-left: 12px; background: transparent; color: var(--cs-primary); }
.state-message { padding: 16px; color: var(--cs-muted); background: var(--cs-bg); border-radius: 6px; }
.state-message.warning { color: #8a5a00; background: #fff8e6; }
.state-message.error { color: #b42318; background: var(--cs-danger-soft); }
.summary-grid { margin-bottom: 20px; flex-wrap: wrap; }
.summary-grid > div, .progress-grid > div { min-width: 150px; padding: 12px; background: var(--cs-bg); border-radius: 6px; }
.summary-grid span, .progress-grid span { display: block; color: var(--cs-muted); font-size: 12px; }
.summary-grid strong, .progress-grid strong { display: block; margin-top: 4px; font-size: 15px; }
.notes { margin-bottom: 20px; padding: 12px 16px; border-left: 3px solid var(--cs-warning); background: #fffaf0; }
.notes ul { margin: 6px 0 0; padding-left: 18px; }
.section-heading { margin-top: 20px; }
.status-pill { padding: 3px 9px; border-radius: 12px; background: var(--cs-bg); color: var(--cs-muted); font-size: 12px; }
.status-pill.success { background: var(--cs-success-soft); color: #529b2e; }
.status-pill.warning { background: var(--cs-warning-soft); color: #b88230; }
.range-line, .empty-line { margin: 12px 0; color: var(--cs-muted); font-size: 13px; }
.material-table-wrap { overflow-x: auto; }
.material-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.material-table th, .material-table td { padding: 10px 8px; border-bottom: 1px solid #edf2f7; text-align: left; white-space: nowrap; }
.material-table th { color: var(--cs-muted); font-weight: 600; }
.progress-heading { margin-top: 24px; }
.progress-grid { flex-wrap: wrap; margin-top: 12px; }
.progress-reason { padding: 10px 12px; background: var(--cs-bg); }
</style>
