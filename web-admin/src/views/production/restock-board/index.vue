<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { CompatTable, CompatTableColumn } from '@/components/compat';
import { CompatAlert, CompatDatePicker, CompatTag, CompatTooltip } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { QuestionFilled } from '@element-plus/icons-vue'
import { getRestockHorizon, type RestockHorizonProductRow, type RestockHorizonDayCell } from '@/api/restockBoard'
import { post } from '@/api/request'
import { useAuthStore } from '@/store/modules/auth'
import { usePermissionStore } from '@/store/modules/permission'
import { toDateString } from '@/utils/dateFormat'
import { useT } from '@/i18n-pilot/useT'
import { PROCESS_SECRET_LABEL, isProcessSecretHidden } from '@/utils/processSecretField'

const { t } = useT()
const authStore = useAuthStore()
const permissionStore = usePermissionStore()
const router = useRouter()
const route = useRoute()
const factoryId = computed(() => authStore.factoryId)

// T136 — 产品字典跳转权限门控 (fool-proof Rule 5: dead-end → next-action navigation)
const canAccessProducts = computed(() => permissionStore.canAccess('system'))

function goConfigureProduct() {
  const returnTo = encodeURIComponent(route.fullPath)
  router.push(`/system/products?_returnTo=${returnTo}`)
}

const loading = ref(false)

// 动态默认日期: 今天 → 今天+4天 (避免硬编码日期过期后看板默认到过去)
function isoDate(d: Date) {
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${y}-${m}-${day}`
}
const today = new Date()
const DEFAULT_START_DATE = isoDate(today)
const DEFAULT_END_DATE = isoDate(new Date(today.getTime() + 4 * 24 * 60 * 60 * 1000))

function queryDate(name: 'startDate' | 'endDate', fallback: string) {
  const value = route.query[name]
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) ? value : fallback
}

const startDate = ref(queryDate('startDate', DEFAULT_START_DATE))
const endDate = ref(queryDate('endDate', DEFAULT_END_DATE))
const dates = ref<string[]>([])
const rows = ref<RestockHorizonProductRow[]>([])
const summary = ref({ totalProducts: 0, shortfallProducts: 0, fullyCoveredProducts: 0, days: 0 })

/**
 * T134: "计划覆盖充足但可发现货不足" banner 条件。
 * 当任意产品满足以下条件时显示 warning banner：
 *   - endingShortfallQty == 0（区间缺口为零，计划已覆盖）
 *   - fgShippableQty < totalDemandQty（可发现货不足以满足需求，无法立即发货）
 */
const hasCoveredButNotShippable = computed(() =>
  rows.value.some(
    (r) =>
      r.endingShortfallQty === 0 &&
      r.fgShippableQty < r.totalDemandQty,
  ),
)

async function load() {
  if (!factoryId.value) return
  loading.value = true
  try {
    const res = await getRestockHorizon(factoryId.value, startDate.value, endDate.value)
    if (res.success && res.data) {
      dates.value = res.data.dates
      rows.value = res.data.rows
      summary.value = res.data.summary
    } else if (res.success === false) {
      ElMessage({ message: res.message || t('production.restock_board_index.display_d1d044826a45'), type: 'error', duration: 0, showClose: true })
    }
  } catch {
    // request interceptor shows the business error
  } finally {
    loading.value = false
  }
}

function fmt(value: number | null | undefined, digits = 2) {
  if (value === null || value === undefined) return '-'
  if (!Number.isFinite(value)) return '-'
  return Number(value).toLocaleString('zh-CN', { maximumFractionDigits: digits })
}

/** 出成率: 保密产品无授权时后端置空并带标记, 显示「已保密」而不是「-」(否则看起来像没配置) */
function yieldText(row: RestockHorizonProductRow, field: 'rawToWipYield' | 'wipToFgYield' | 'rawToFgYield') {
  return isProcessSecretHidden(row, field) ? PROCESS_SECRET_LABEL : fmt(row[field], 4)
}

function dayCell(row: RestockHorizonProductRow, date: string): RestockHorizonDayCell | undefined {
  return row.days.find(item => item.deliveryDate === date)
}

function statusType(row: RestockHorizonProductRow) {
  return row.endingShortfallQty > 0 ? 'warning' : 'success'
}

function hasWipEstimate(row: RestockHorizonProductRow) {
  return row.wipEstimatedQty !== null && row.wipEstimatedQty !== undefined && row.wipEstimatedQty > 0
}

async function createPlan(row: RestockHorizonProductRow) {
  if (!row.endingShortfallQty || row.endingShortfallQty <= 0 || !factoryId.value) return
  const today = toDateString(new Date())
  try {
    await ElMessageBox.confirm(
      t('production.restock_board_index.display_25cd4bc5fb0e', { product: row.productName, qty: fmt(row.endingShortfallQty), unit: row.unit, start: startDate.value, end: endDate.value, today }),
      t('production.restock_board_index.message_cdaacaaefd78'),
      { confirmButtonText: t('production.restock_board_index.confirmbuttontext_b04ba5990f87'), cancelButtonText: t('production.restock_board_index.cancelbuttontext_2cd0f3be8738'), type: 'warning' },
    )
    const clientRequestId = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID()
      : `restock-plan-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`
    const res = await post(`/${factoryId.value}/production-plans`, {
      clientRequestId,
      sourceType: 'SAFETY_STOCK',
      productTypeId: row.productTypeId,
      plannedQuantity: row.endingShortfallQty,
      plannedDate: today,
      notes: `来自 ${startDate.value} 至 ${endDate.value} 备货看板缺口`,
    }, { headers: { 'Idempotency-Key': clientRequestId } })
    if (res.success) {
      ElMessage.success(t('production.restock_board_index.message_69e62394f411'))
      await load()
    } else {
      ElMessage({ message: res.message || t('production.restock_board_index.display_470f92db3d64'), type: 'error', duration: 0, showClose: true })
    }
  } catch {
    // user cancelled
  }
}

onMounted(load)

const tableDisplay = useBusinessTableColumns({
  storageKey: 'production-restock-board-index-0-columns',
  columns: () => [
    { key: 'productName', get label() { return t('production.restock_board_index.label_aea82737cc01'); } },
    { key: 'demand', get label() { return t('production.restock_board_index.text_b8323acbe6e6'); } },
    { key: 'inventory', get label() { return t('production.restock_board_index.text_fb159df6cfff'); } },
    { key: 'coverage', get label() { return t('production.restock_board_index.text_21a64ae4123a'); } },
    { key: 'inbound', get label() { return t('production.restock_board.shippable_stock'); } },
    { key: 'available', get label() { return t('production.restock_board_index.text_4216fbdf5cf6'); } },
    { key: 'confirmed', get label() { return t('production.restock_board_index.text_a4de157f2de2'); } },
    { key: 'safetyStock', get label() { return t('production.restock_board_index.text_079faf592512'); } },
    { key: 'shortfall', get label() { return t('production.restock_board_index.label_245cdcd5fad2'); } },
    { key: 'ending', get label() { return t('production.restock_board_index.label_e852f4d79c2c'); } },
  ],
  defaults: ['productName', 'demand', 'inventory', 'coverage', 'inbound', 'available', 'confirmed', 'safetyStock', 'shortfall', 'ending'],
  max: 10,
});
const { visibleKeys: tableDisplayKeys, columns: tableDisplayColumns } = tableDisplay;
</script>

<template>
  <div class="restock-page">
    <div class="toolbar">
      <div class="flex flex-wrap items-center gap-2">
        <span class="label">{{ t('production.restock_board_index.text_70d0c1b33626') }}</span>
        <CompatDatePicker v-model="startDate" type="date" value-format="YYYY-MM-DD" />
        <span class="label">{{ t('production.restock_board_index.text_65edbf9f1c67') }}</span>
        <CompatDatePicker v-model="endDate" type="date" value-format="YYYY-MM-DD" />
        <UButton color="primary" @click="load">{{ t('production.restock_board_index.action_bcd6771e08ec') }}</UButton>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <UBadge variant="soft">{{ t('production.restock_board_index.text_aea82737cc01') }} {{ summary.totalProducts }}</UBadge>
        <UBadge variant="soft" color="success">{{ t('production.restock_board_index.text_4ce4c98eb27e') }} {{ summary.fullyCoveredProducts }}</UBadge>
        <UBadge variant="soft" color="warning">{{ t('production.restock_board_index.text_245cdcd5fad2') }} {{ summary.shortfallProducts }}</UBadge>
        <UBadge variant="soft" color="info">{{ summary.days }} {{ t('production.restock_board_index.text_49da61ceeea2') }}</UBadge>
      </div>
    </div>

    <!-- T134 banner: 计划覆盖充足但可发现货不足 -->
    <CompatAlert
      v-if="hasCoveredButNotShippable"
      type="warning"
      :closable="true"
      show-icon
      class="wh-log-banner"
    >
      <template #title>
        {{ t('production.restock_board.not_shippable_title') }}
      </template>
      <template #default>
        {{ t('production.restock_board.not_shippable_hint') }}
      </template>
    </CompatAlert>

    <div class="mb-2 flex justify-end">
      <ListColumnSelector
        v-model="tableDisplayKeys"
        :columns="tableDisplayColumns"
        :max="10"
        @reset="tableDisplay.reset"
      />
    </div>
    <CompatTable
      :data="rows"
      :loading="loading"
      border
      stripe
      row-key="productTypeId"
      :empty-text="t('production.restock_board_index.empty_text_2f9153f70e87')"
      class="business-list-table horizon-table"
    >
      <CompatTableColumn type="expand" width="44" fixed="left">
        <template #default="{ row }">
          <div class="expand-grid">
            <div>
              <div class="muted">{{ t('production.restock_board_index.text_e63280c7ebcc') }}</div>
              <div>{{ row.rawMaterialName || '-' }}: {{ fmt(row.rawAvailableQty) }} {{ row.rawUnit || '' }}</div>
              <div>
                <span class="term">
                  {{ t('production.restock_board_index.text_587b69cb4612') }}
                  <CompatTooltip :content="t('production.restock_board_index.content_5d7dd1f6d3a4')" placement="top">
                    <span class="head-help"><QuestionFilled /></span>
                  </CompatTooltip>
                </span>
                : {{ fmt(row.rawEstimatedFgQty) }} {{ row.unit }}
              </div>
            </div>
            <div>
              <div class="muted">{{ t('production.restock_board_index.text_763f1c2543bd') }}</div>
              <div>{{ t('production.restock_board_index.text_a1442b82bf79') }} {{ fmt(row.wipAvailableQty) }} kg</div>
              <div>
                <span class="term">
                  {{ t('production.restock_board_index.text_0d11083bb157') }}
                  <CompatTooltip :content="t('production.restock_board_index.content_bb822d8420f8')" placement="top">
                    <span class="head-help"><QuestionFilled /></span>
                  </CompatTooltip>
                </span>
                : {{ fmt(row.wipEstimatedQty) }} {{ row.unit }}
              </div>
            </div>
            <div>
              <div class="muted">{{ t('production.restock_board_index.text_14026dc5dd7f') }}</div>
              <div>
                <span class="term">
                  {{ t('production.restock_board_index.text_e61abb8bf8a8') }}
                  <CompatTooltip :content="t('production.restock_board_index.content_58dc21b58107')" placement="top">
                    <span class="head-help"><QuestionFilled /></span>
                  </CompatTooltip>
                </span>
                : {{ yieldText(row, 'rawToWipYield') }}
              </div>
              <div>
                <span class="term">
                  {{ t('production.restock_board_index.text_7159747f78c4') }}
                  <CompatTooltip :content="t('production.restock_board_index.content_2ca3774598e4')" placement="top">
                    <span class="head-help"><QuestionFilled /></span>
                  </CompatTooltip>
                </span>
                : {{ yieldText(row, 'wipToFgYield') }}
              </div>
              <div>
                <span class="term">
                  {{ t('production.restock_board_index.text_f7ca3c97152a') }}
                  <CompatTooltip :content="t('production.restock_board_index.content_4ecff8e7ec01')" placement="top">
                    <span class="head-help"><QuestionFilled /></span>
                  </CompatTooltip>
                </span>
                : {{ yieldText(row, 'rawToFgYield') }}
              </div>
            </div>
            <!-- T136: 出成率未配置等告警 + 权限门控「去配置」跳转 (fool-proof Rule 5) -->
            <div v-if="row.conversionWarning" class="warning-icon-line">
              <CompatTooltip :content="row.conversionWarning" placement="top">
                <span class="warning-text">{{ t('production.restock_board_index.text_e98718a14c7b') }}</span>
              </CompatTooltip>
              <UButton
                v-if="canAccessProducts"
                variant="link"
                color="primary"
                size="sm"
                style="padding: 0 0 0 4px; font-size: 12px; vertical-align: middle;"
                @click="goConfigureProduct()"
              >{{ t('production.restock_board_index.action_c4791f28d54f') }}</UButton>
            </div>
          </div>
        </template>
      </CompatTableColumn>

      <CompatTableColumn v-if="tableDisplay.isVisible('productName')" key="productName" prop="productName" :label="t('production.restock_board_index.label_aea82737cc01')" min-width="160" fixed />
      <CompatTableColumn v-if="tableDisplay.isVisible('demand')" key="demand" width="100">
        <template #header>
          <span>{{ t('production.restock_board_index.text_b8323acbe6e6') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_aab7154b2daf') }}<br />{{ t('production.restock_board_index.text_e3ba64763fdd') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">{{ fmt(row.totalDemandQty) }}</template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('inventory')" key="inventory" width="128">
        <template #header>
          <span>{{ t('production.restock_board_index.text_fb159df6cfff') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_c8b818061e8c') }}<br />{{ t('production.restock_board_index.text_20f6f92523f5') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <span class="cover-qty">{{ fmt(row.startingCoverQty) }}</span>
        </template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('coverage')" key="coverage" width="90">
        <template #header>
          <span>{{ t('production.restock_board_index.text_21a64ae4123a') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board.finished_goods_scope') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">{{ fmt(row.fgAvailableQty) }}</template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('inbound')" key="inbound" width="120">
        <template #header>
          <span>{{ t('production.restock_board.shippable_stock') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board.shippable_stock_scope') }}<br />{{ t('production.restock_board.shippable_stock_compare') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <span :class="row.fgShippableQty < row.totalDemandQty && row.endingShortfallQty === 0 ? 'shippable-warning' : ''">
            {{ fmt(row.fgShippableQty) }}
          </span>
        </template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('available')" key="available" width="120">
        <template #header>
          <span>{{ t('production.restock_board_index.text_4216fbdf5cf6') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_f0d7b5f24634') }}<br />{{ t('production.restock_board_index.text_768fec15bc5b') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <div class="inline-value">
            <span>{{ fmt(row.wipEstimatedQty) }}</span>
            <UBadge v-if="hasWipEstimate(row)" size="sm" color="warning" variant="outline">{{ t('production.restock_board_index.text_f438dc8e7a6a') }}</UBadge>
          </div>
        </template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('confirmed')" key="confirmed" width="124">
        <template #header>
          <span>{{ t('production.restock_board_index.text_a4de157f2de2') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_b9eb55f63d6a') }}<br />{{ t('production.restock_board_index.text_7b93068b41f9') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <CompatTooltip :content="t('production.restock_board_index.content_04e0534be0a3')" placement="top">
            <UBadge
              v-if="row.rawEstimatedFgQty !== null && row.rawEstimatedFgQty !== undefined"
              color="info"
              variant="outline"
              class="raw-tag"
            >
              {{ fmt(row.rawEstimatedFgQty) }}
            </UBadge>
            <span v-else class="muted">{{ t('production.restock_board_index.text_80a57e03f071') }}</span>
          </CompatTooltip>
        </template>
      </CompatTableColumn>
      <CompatTableColumn v-if="tableDisplay.isVisible('safetyStock')" key="safetyStock" width="90">
        <template #header>
          <span>{{ t('production.restock_board_index.text_079faf592512') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_33294f8a3186') }}<br />{{ t('production.restock_board_index.text_8ca9e8e25e58') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">{{ fmt(row.scheduledQty) }}</template>
      </CompatTableColumn>

      <CompatTableColumn
        v-for="(date, index) in dates"
        :key="date"
        :label="date.slice(5)"
        min-width="150"
        :class-name="index === 0 ? 'day-matrix-first' : ''"
        :header-align="'center'"
      >
        <template #header>
          <span>{{ date.slice(5) }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_ef6eecd1a1a3') }}<br />{{ t('production.restock_board_index.text_351886235576') }}<br />{{ t('production.restock_board_index.text_39599c79a8f8') }}<br />{{ t('production.restock_board_index.text_8e3d820572c8') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <div v-if="dayCell(row, date)" class="day-cell">
            <div>{{ t('production.restock_board_index.text_0a6df94ac8db') }} {{ fmt(dayCell(row, date)?.demandQty) }}</div>
            <div>{{ t('production.restock_board_index.text_86b296ab68b6') }} {{ fmt(dayCell(row, date)?.availableAfterDemandQty) }}</div>
            <div v-if="(dayCell(row, date)?.shortfallQty || 0) > 0" class="shortfall">
              {{ t('production.restock_board_index.text_d08d064a3ca8') }} {{ fmt(dayCell(row, date)?.shortfallQty) }}
            </div>
            <div v-else-if="dayCell(row, date)?.status === 'UNIT_INCONSISTENT'" class="warning-text">
              {{ t('production.restock_board_index.text_53aaceb96001') }}
            </div>
          </div>
          <span v-else>-</span>
        </template>
      </CompatTableColumn>

      <CompatTableColumn v-if="tableDisplay.isVisible('shortfall')" key="shortfall" :label="t('production.restock_board_index.label_245cdcd5fad2')" width="90" fixed="right">
        <template #header>
          <span>{{ t('production.restock_board_index.text_24a3a20b5e19') }}</span>
          <CompatTooltip :content="t('production.restock_board_index.content_3facdcc90d79')" placement="top">
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <span v-if="row.endingShortfallQty > 0" class="shortfall-strong">{{ fmt(row.endingShortfallQty) }}</span>
          <span v-else class="covered-dash">-</span>
        </template>
      </CompatTableColumn>

      <CompatTableColumn v-if="tableDisplay.isVisible('ending')" key="ending" :label="t('production.restock_board_index.label_e852f4d79c2c')" width="120" fixed="right">
        <template #header>
          <span>{{ t('production.restock_board_index.text_e852f4d79c2c') }}</span>
          <CompatTooltip placement="top">
            <template #content>{{ t('production.restock_board_index.text_6cb1dcb58249') }}<br />{{ t('production.restock_board_index.text_05a45474b8d3') }}</template>
            <span class="head-help"><QuestionFilled /></span>
          </CompatTooltip>
        </template>
        <template #default="{ row }">
          <CompatTag :type="statusType(row)">
            {{ row.endingShortfallQty > 0 ? t('production.restock_board_index.display_fa545fb34480', { qty: fmt(row.endingShortfallQty) }) : t('production.restock_board_index.display_aed1382a933d', { qty: fmt(row.endingAvailableQty) }) }}
          </CompatTag>
        </template>
      </CompatTableColumn>
      <CompatTableColumn key="actions" :label="t('production.restock_board_index.label_ed31fbb483ee')" width="100" fixed="right">
        <template #default="{ row }">
          <UButton
            v-if="row.endingShortfallQty > 0"
            size="sm"
            color="warning"
            @click="createPlan(row)"
          >
            {{ t('production.restock_board_index.action_0e4a5d941354') }}
          </UButton>
        </template>
      </CompatTableColumn>
    </CompatTable>
  </div>
</template>

<style scoped>
.restock-page {
  padding: 12px;
}

.toolbar {
  align-items: center;
  border-bottom: 1px solid #e5e7eb;
  display: flex;
  justify-content: space-between;
  margin-bottom: 12px;
  padding-bottom: 12px;
}

.label,
.muted {
  color: var(--cs-muted);
  font-size: 13px;
}

.horizon-table {
  width: 100%;
}

.day-cell {
  font-size: 12px;
  line-height: 1.6;
}

.shortfall,
.warning-text {
  color: var(--cs-warning);
}

.shortfall-strong {
  color: var(--cs-danger);
  font-weight: 600;
}

.covered-dash {
  color: var(--cs-success);
}

.head-help {
  cursor: help;
  margin-left: 4px;
  vertical-align: middle;
}

.term {
  align-items: center;
  display: inline-flex;
}

.warning-icon-line {
  align-self: center;
}

/* 日期矩阵第一列加左分隔, 与汇总列视觉区分 */
.horizon-table :deep(.day-matrix-first) {
  border-left: 2px solid var(--cs-border);
  background-color: var(--cs-surface-subtle);
}

.expand-grid {
  display: grid;
  gap: 14px;
  grid-template-columns: repeat(4, minmax(180px, 1fr));
  padding: 8px 32px;
}

.cover-qty {
  font-weight: 600;
}

.inline-value {
  align-items: center;
  display: flex;
  gap: 4px;
}

.raw-tag {
  border-style: dashed;
}

.wh-log-banner {
  margin-bottom: 10px;
}

.shippable-warning {
  color: var(--cs-warning);
  font-weight: 600;
}

@media (max-width: 900px) {
  .toolbar {
    align-items: flex-start;
    flex-direction: column;
    gap: 10px;
  }

  .expand-grid {
    grid-template-columns: 1fr;
  }
}
.head-help :deep(svg) {
  width: 1em;
  height: 1em;
}
</style>
