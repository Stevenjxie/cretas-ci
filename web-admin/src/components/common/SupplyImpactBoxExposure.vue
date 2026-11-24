<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { computed } from 'vue'
import { isSupplyImpactBoxExposure, type SupplyImpactBoxExposure, type SupplyImpactBoxSource, type SupplyImpactBoxTotals } from '@/api/supplyImpact'

const { t: localize } = useT();

const props = defineProps<{ exposure?: SupplyImpactBoxExposure | null }>()
const validExposure = computed(() => props.exposure && isSupplyImpactBoxExposure(props.exposure) ? props.exposure : null)
const invalidExposure = computed(() => props.exposure != null && !validExposure.value)

function totalLabel(totals: SupplyImpactBoxTotals): string {
  return totals.complete && totals.totalBoxQuantity !== null ? totals.totalBoxQuantity : localize('common.supplyimpactboxexposure.text_33df16b4afab')
}
function subtotalLabel(totals: SupplyImpactBoxTotals): string {
  return totals.knownBoxSubtotal ?? '—'
}
function sourceQuantity(source: SupplyImpactBoxSource): string {
  return source.sourceQuantity === null ? localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') : `${source.sourceQuantity}${source.sourceUnit ? ` ${source.sourceUnit}` : ''}`
}
function boxQuantity(source: SupplyImpactBoxSource): string {
  return source.boxQuantity ?? localize('common.supplyimpactboxexposure.text_33df16b4afab')
}
</script>

<template>
  <section class="box-exposure" data-testid="impact-box-exposure" aria-labelledby="box-exposure-title">
    <div class="section-heading">
      <div>
        <h4 id="box-exposure-title">{{ localize('common.supplyimpactboxexposure.text_1ae5f55c5272') }}</h4>
        <p class="explanation">{{ localize('common.supplyimpactboxexposure.text_10bfe18bd369') }}</p>
      </div>
    </div>
    <div v-if="!validExposure" class="unknown-state" role="status">
      <strong>{{ invalidExposure ? localize('common.supplyimpactboxexposure.text_75448d4fbed4') : localize('common.supplyimpactboxexposure.text_15d8bd01fb3b') }}</strong>
      <p>{{ localize('common.supplyimpactboxexposure.text_e595e9ca1527') }}</p>
    </div>
    <template v-else>
      <div class="scope-note">{{ localize('common.supplyimpactboxexposure.text_c083009acfd6') }}</div>
      <div class="totals-grid">
        <article class="total-card">
          <span>{{ localize('common.supplyimpactboxexposure.text_e2d991a753fd') }}</span>
          <strong data-testid="box-stock-total">{{ totalLabel(validExposure.stock) }}</strong>
          <small>{{ localize('common.supplyimpactboxexposure.text_8294d5001295') }}<b data-testid="box-known-subtotal">{{ subtotalLabel(validExposure.stock) }}</b></small>
          <small>{{ localize('common.supplyimpactboxexposure.text_e186a6c384d6', { known: validExposure.stock.knownSourceCount, unknown: validExposure.stock.unknownSourceCount }) }}</small>
        </article>
        <article class="total-card">
          <span>{{ localize('common.supplyimpactboxexposure.text_06585d43a85a') }}</span>
          <strong data-testid="box-shipped-total">{{ totalLabel(validExposure.shipped) }}</strong>
          <small>{{ localize('common.supplyimpactboxexposure.text_8294d5001295') }}<b data-testid="box-shipped-known-subtotal">{{ subtotalLabel(validExposure.shipped) }}</b></small>
          <small>{{ localize('common.supplyimpactboxexposure.text_e186a6c384d6', { known: validExposure.shipped.knownSourceCount, unknown: validExposure.shipped.unknownSourceCount }) }}</small>
        </article>
      </div>
      <div class="source-grid">
        <div>
          <h5>{{ localize('common.supplyimpactboxexposure.text_a966b333ab4f') }}</h5>
          <table data-testid="box-stock-sources"><thead><tr><th>{{ localize('common.supplyimpactboxexposure.text_620226469b1a') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_1681ac44e084') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_22084d5d45d4') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_15a06d4bce8f') }}</th></tr></thead><tbody>
            <tr v-for="source in validExposure.stockSources" :key="`stock-${source.sourceId}`"><td>{{ source.batchNumber || source.finishedGoodsBatchId }}</td><td>{{ sourceQuantity(source) }}</td><td>{{ source.packagingUnit || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }} / {{ source.packagingBaseUnit || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }} × {{ source.packagingFactor || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }}</td><td>{{ boxQuantity(source) }}<small v-if="source.gaps.length">；{{ source.gaps.join('、') }}</small></td></tr>
            <tr v-if="!validExposure.stockSources.length"><td colspan="4">{{ localize('common.supplyimpactboxexposure.text_8a10d0a9be96') }}</td></tr>
          </tbody></table>
        </div>
        <div>
          <h5>{{ localize('common.supplyimpactboxexposure.text_466bc0d325d9') }}</h5>
          <table data-testid="box-shipment-sources"><thead><tr><th>{{ localize('common.supplyimpactboxexposure.text_8388c662bd48') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_ad4af312dbc2') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_1681ac44e084') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_22084d5d45d4') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_15a06d4bce8f') }}</th></tr></thead><tbody>
            <tr v-for="source in validExposure.shipmentSources" :key="`shipment-${source.sourceId}`"><td>{{ source.deliveryRecordId || source.deliveryItemId || source.sourceId }}</td><td>{{ source.customerName || source.customerId || localize('common.supplyimpactboxexposure.text_25af4930e144') }}</td><td>{{ sourceQuantity(source) }}</td><td>{{ source.packagingUnit || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }} / {{ source.packagingBaseUnit || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }} × {{ source.packagingFactor || localize('common.supplyimpactboxexposure.text_4d8c1c5b4283') }}</td><td>{{ boxQuantity(source) }}<small v-if="source.gaps.length">；{{ source.gaps.join('、') }}</small></td></tr>
            <tr v-if="!validExposure.shipmentSources.length"><td colspan="5">{{ localize('common.supplyimpactboxexposure.text_2a9195def429') }}</td></tr>
          </tbody></table>
        </div>
      </div>
      <div v-if="validExposure.customers.length" class="customer-section">
        <h5>{{ localize('common.supplyimpactboxexposure.text_48f1ba27e59e') }}</h5>
        <table data-testid="box-customers"><thead><tr><th>{{ localize('common.supplyimpactboxexposure.text_ad4af312dbc2') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_ab02d73dcaf8') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_3cddfd8804f6') }}</th><th>{{ localize('common.supplyimpactboxexposure.text_cce894450069') }}</th></tr></thead><tbody>
          <tr v-for="customer in validExposure.customers" :key="customer.customerId || customer.customerName || 'unknown'"><td>{{ customer.customerName || customer.customerId || localize('common.supplyimpactboxexposure.text_25af4930e144') }}</td><td>{{ totalLabel(customer.totals) }}</td><td>{{ subtotalLabel(customer.totals) }}</td><td>{{ customer.totals.unknownSourceCount }}</td></tr>
        </tbody></table>
      </div>
      <div v-if="validExposure.gaps.length" class="gap-section" data-testid="box-exposure-gaps"><strong>{{ localize('common.supplyimpactboxexposure.text_c82851388c2b') }}</strong><ul><li v-for="gap in validExposure.gaps" :key="`${gap.code}-${gap.message}`">{{ gap.message }}</li></ul></div>
    </template>
  </section>
</template>

<style scoped>
.box-exposure { margin: 18px 0; padding: 16px; border: 1px solid var(--el-border-color-lighter, #edf2f7); border-radius: 10px; background: var(--el-bg-color, #fff); }
.section-heading { display: flex; justify-content: space-between; }
h4, h5, p { margin: 0; }
h4 { color: var(--el-text-color-primary, #1a2332); }
h5 { margin: 14px 0 7px; color: var(--el-text-color-regular, #303133); }
.explanation, .scope-note, .unknown-state p, small { color: var(--el-text-color-secondary, #7a8599); }
.explanation, .scope-note { margin-top: 6px; font-size: 13px; line-height: 1.5; }
.unknown-state { margin-top: 12px; padding: 14px; border: 1px solid rgb(230 162 60 / 35%); border-radius: 7px; color: var(--el-color-warning, #b88230); }
.unknown-state p { margin-top: 6px; line-height: 1.5; }
.totals-grid, .source-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; margin-top: 12px; }
.source-grid > div { min-width: 0; overflow-x: auto; }
.total-card { display: grid; gap: 6px; padding: 13px; border: 1px solid var(--el-border-color-lighter, #edf2f7); border-radius: 7px; }
.total-card > span { color: var(--el-text-color-secondary, #7a8599); font-size: 13px; }
.total-card > strong { color: var(--el-color-primary, #1b65a8); font-size: 22px; }
.total-card small { font-size: 12px; }
table { width: 100%; border-collapse: collapse; font-size: 13px; }
th, td { padding: 8px; border-bottom: 1px solid var(--el-border-color-lighter, #edf2f7); text-align: left; vertical-align: top; }
th { color: var(--el-text-color-secondary, #7a8599); font-weight: 500; }
td small { display: block; margin-top: 4px; }
.customer-section, .gap-section { margin-top: 12px; }
.gap-section { padding: 12px; border-radius: 7px; background: var(--el-color-warning-light-9, #fdf6ec); color: var(--el-color-warning, #b88230); }
.gap-section ul { margin: 6px 0 0; padding-left: 18px; }
@media (max-width: 760px) { .totals-grid, .source-grid { grid-template-columns: 1fr; } }
</style>
