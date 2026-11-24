<template>
  <el-dialog
    :model-value="modelValue"
    :title="localize('common.supplyimpactdialog.text_1fe86e85c8de', { target: targetName })"
    width="1040px"
    destroy-on-close
    data-test="supply-impact-dialog"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-radio-group v-model="event" data-test="supply-impact-event" @change="run">
      <el-radio-button value="disruption">{{ localize('common.supplyimpactdialog.text_9ad9859ff5ba') }}</el-radio-button>
      <el-radio-button value="quality">{{ localize('common.supplyimpactdialog.text_0f22786cfc73') }}</el-radio-button>
      <el-radio-button value="price" :disabled="!target.materialTypeId">{{ localize('common.supplyimpactdialog.text_a360356a8c86') }}</el-radio-button>
    </el-radio-group>

    <div class="params">
      <template v-if="event === 'disruption'">
        {{ localize('common.supplyimpactdialog.text_dad3e8a1908a') }}
        <el-input-number v-model="horizonDays" :min="1" :max="180" size="small" />
        {{ localize('common.supplyimpactdialog.text_49da61ceeea2') }}
      </template>
      <template v-else-if="event === 'quality'">
        {{ localize('common.supplyimpactdialog.text_12adbd42e7c9') }}
        <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" size="small"
                        :range-separator="localize('common.supplyimpactdialog.range_separator_65edbf9f1c67')" :start-placeholder="localize('common.supplyimpactdialog.start_placeholder_d2bb025a2e51')" :end-placeholder="localize('common.supplyimpactdialog.end_placeholder_c7b24e7997e9')" />
      </template>
      <template v-else>
        {{ localize('common.supplyimpactdialog.text_5a6dd7d66cea') }}
        <el-input-number v-model="percent" :min="-100" :max="1000" size="small" />
        %
      </template>
      <el-button type="primary" size="small" :loading="loading" data-test="supply-impact-run" @click="run">{{ localize('common.supplyimpactdialog.text_bcd6771e08ec') }}</el-button>
    </div>

    <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
    <div v-loading="loading" style="min-height: 120px">
      <template v-if="disruption && event === 'disruption'">
        <h4>{{ localize('common.supplyimpactdialog.text_9b7a0b585259') }}</h4>
        <el-table :data="disruption.materials" size="small" border>
          <el-table-column prop="name" :label="localize('common.supplyimpactdialog.label_e63280c7ebcc')" />
          <el-table-column prop="unit" :label="localize('common.supplyimpactdialog.label_80b19d68b149')" width="80" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_7072b0416ea1')">
            <template #default="{ row }">{{ row.otherSuppliers.length ? row.otherSuppliers.join('、') : localize('common.supplyimpactdialog.text_5b2ed0b21b12') }}</template>
          </el-table-column>
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_4013391bc2ea') }}</h4>
        <el-table :data="disruption.recipes" size="small" border :empty-text="localize('common.supplyimpactdialog.empty_text_01e9edaf6991')" data-test="impact-recipes">
          <el-table-column prop="productName" :label="localize('common.supplyimpactdialog.label_aea82737cc01')" />
          <el-table-column prop="version" :label="localize('common.supplyimpactdialog.label_5f76b2bf82dd')" width="70" />
          <el-table-column prop="materialName" :label="localize('common.supplyimpactdialog.label_e63280c7ebcc')" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_a3612432a0b1')" width="70">
            <template #default="{ row }">{{ row.hasAlternative ? localize('common.supplyimpactdialog.text_90ce0f66f094') : localize('common.supplyimpactdialog.text_484d55613910') }}</template>
          </el-table-column>
          <el-table-column :label="localize('common.supplyimpactdialog.label_6b3503cebbb4')">
            <template #default="{ row }">{{ recipeAlt(row) }}</template>
          </el-table-column>
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_9c6a0a52c17a', { days: disruption.horizonDays }) }}</h4>
        <el-table :data="disruption.plans" size="small" border data-test="impact-plans" :empty-text="localize('common.supplyimpactdialog.empty_text_5741b00a6e03')">
          <el-table-column prop="planNumber" :label="localize('common.supplyimpactdialog.label_0f6b1949b093')" width="170" />
          <el-table-column prop="plannedDate" :label="localize('common.supplyimpactdialog.label_c1d8f15d50bb')" width="110" />
          <el-table-column prop="status" :label="localize('common.supplyimpactdialog.label_6320b4a8722a')" width="100" />
          <el-table-column prop="materialName" :label="localize('common.supplyimpactdialog.label_e63280c7ebcc')" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_371b7d714735')" width="220">
            <template #default="{ row }">
              <span v-if="row.requiredQuantity != null">{{ row.requiredQuantity }} {{ row.quantityUnit }}</span>
              <el-text v-else type="warning" size="small">{{ row.quantityReason }}</el-text>
            </template>
          </el-table-column>
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_85341ed9e2fc') }}</h4>
        <el-table :data="disruption.stock" size="small" border data-test="impact-stock">
          <el-table-column prop="materialName" :label="localize('common.supplyimpactdialog.label_e63280c7ebcc')" />
          <el-table-column prop="onHand" :label="localize('common.supplyimpactdialog.label_77a5541fefbd')" width="90" />
          <el-table-column prop="inTransitFromSubject" :label="localize('common.supplyimpactdialog.label_94d287d6924a')" width="130" />
          <el-table-column prop="inTransitFromOthers" :label="localize('common.supplyimpactdialog.label_dacb68c5712f')" width="130" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_1516042233ac')" width="90">
            <template #default="{ row }">{{ row.coverDays != null ? localize('common.supplyimpactdialog.text_7000331b0100', { days: row.coverDays }) : localize('common.supplyimpactdialog.text_912ef60196e6') }}</template>
          </el-table-column>
          <el-table-column prop="note" :label="localize('common.supplyimpactdialog.label_4262c45dc797')" />
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_e0bbeeddb2ca') }}</h4>
        <OrderRows :rows="disruption.orders" />
        <GapList :gaps="disruption.gaps" />
      </template>

      <template v-if="quality && event === 'quality'">
        <h4>{{ localize('common.supplyimpactdialog.text_031dc43fbda0', { count: quality.sourceBatches.length }) }}</h4>
        <el-table :data="quality.sourceBatches" size="small" border data-test="impact-batches">
          <el-table-column prop="batchNumber" :label="localize('common.supplyimpactdialog.label_620226469b1a')" />
          <el-table-column prop="materialName" :label="localize('common.supplyimpactdialog.label_e63280c7ebcc')" />
          <el-table-column prop="supplierName" :label="localize('common.supplyimpactdialog.label_033ed5945254')" />
          <el-table-column prop="receiptDate" :label="localize('common.supplyimpactdialog.label_ec7511dadcad')" width="110" />
          <el-table-column prop="remainingQuantity" :label="localize('common.supplyimpactdialog.label_d6822b04178d')" width="90" />
          <el-table-column prop="unit" :label="localize('common.supplyimpactdialog.label_80b19d68b149')" width="70" />
        </el-table>
        <p>
          {{ localize('common.supplyimpactdialog.text_fcb1d4170803', { wip: quality.productionBatches.length, finished: quality.finishedBatches.length, shipments: quality.shipments.length }) }}
        </p>
        <h4>{{ localize('common.supplyimpactdialog.text_b2a8b677559f') }}</h4>
        <el-table :data="quality.customers" size="small" border data-test="impact-customers" :empty-text="localize('common.supplyimpactdialog.empty_text_5a7f4a50a31a')">
          <el-table-column prop="customerName" :label="localize('common.supplyimpactdialog.label_ad4af312dbc2')" />
          <el-table-column prop="shipmentCount" :label="localize('common.supplyimpactdialog.label_3f984b784f74')" width="100" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_5e29d121dda0')">
            <template #default="{ row }">{{ row.quantities.join('、') || '—' }}</template>
          </el-table-column>
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_94409ec44687') }}</h4>
        <el-table :data="quality.finishedBatches" size="small" border :empty-text="localize('common.supplyimpactdialog.empty_text_484d55613910')">
          <el-table-column prop="batchNumber" :label="localize('common.supplyimpactdialog.label_620226469b1a')" />
          <el-table-column prop="name" :label="localize('common.supplyimpactdialog.label_d44e9b3d3b31')" />
        </el-table>
        <SupplyImpactBoxExposure :exposure="quality.boxExposure" />
        <h4>{{ localize('common.supplyimpactdialog.text_97139ab5ce1e') }}</h4>
        <OrderRows :rows="quality.unshippedOrders" />
        <GapList :gaps="quality.gaps" />
      </template>

      <template v-if="price && event === 'price'">
        <p>档案单价：{{ price.currentUnitPrice ?? '未填' }}；涨幅 {{ price.percent }}%</p>
        <h4>{{ localize('common.supplyimpactdialog.text_b9165512d485') }}</h4>
        <el-table :data="price.products" size="small" border data-test="impact-products">
          <el-table-column prop="planNumber" :label="localize('common.supplyimpactdialog.label_0f6b1949b093')" width="170" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_b01850e4aa90')">
            <template #default="{ row }">
              <span v-if="row.unitCostDelta != null">
                +{{ row.unitCostDelta }} 元/{{ row.plannedUnit }}（原料部分 {{ row.unitCostBefore }}）
              </span>
              <el-text v-else type="warning" size="small">{{ row.reason }}</el-text>
            </template>
          </el-table-column>
          <el-table-column prop="planCostDelta" label="整张计划增加(元)" width="140" />
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_7805c84b9e1f') }}</h4>
        <el-table :data="price.recipes" size="small" border :empty-text="localize('common.supplyimpactdialog.empty_text_484d55613910')" data-test="impact-recipes">
          <el-table-column prop="productName" :label="localize('common.supplyimpactdialog.label_aea82737cc01')" />
          <el-table-column prop="version" :label="localize('common.supplyimpactdialog.label_5f76b2bf82dd')" width="70" />
          <el-table-column :label="localize('common.supplyimpactdialog.label_a3612432a0b1')">
            <template #default="{ row }">{{ recipeAlt(row) }}</template>
          </el-table-column>
        </el-table>
        <h4>{{ localize('common.supplyimpactdialog.text_772cd95216dd') }}</h4>
        <OrderRows :rows="price.orders" />
        <GapList :gaps="price.gaps" />
      </template>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { computed, defineComponent, h, ref, watch } from 'vue';
import { ElAlert, ElTable, ElTableColumn } from 'element-plus';
import {
  fetchDisruption, fetchPrice, fetchQuality,
  type SupplyImpactDisruption, type SupplyImpactGap, type SupplyImpactOrder,
  type SupplyImpactPrice, type SupplyImpactQuality, type SupplyImpactRecipe, type SupplyImpactTarget,
} from '@/api/supplyImpact';
import SupplyImpactBoxExposure from './SupplyImpactBoxExposure.vue';

const { t: localize } = useT();

const props = defineProps<{
  modelValue: boolean;
  factoryId: string;
  target: SupplyImpactTarget;
  targetName: string;
}>();
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>();

type EventKind = 'disruption' | 'quality' | 'price';
const event = ref<EventKind>('disruption');
const horizonDays = ref(14);
const range = ref<[string, string] | null>(null);
const percent = ref(10);
const loading = ref(false);
const error = ref('');
const disruption = ref<SupplyImpactDisruption | null>(null);
const quality = ref<SupplyImpactQuality | null>(null);
const price = ref<SupplyImpactPrice | null>(null);
let requestEpoch = 0;

function recipeAlt(row: SupplyImpactRecipe): string {
  const alts = [...row.groupAlternatives, ...row.registeredSubstitutes].join('、');
  return alts || (row.optional ? localize('common.supplyimpactdialog.text_e56f66014e2b') : localize('common.supplyimpactdialog.text_484d55613910'));
}

const OrderRows = defineComponent({
  props: { rows: { type: Array as () => SupplyImpactOrder[], required: true } },
  setup: (p) => () => h(ElTable, { data: p.rows, size: 'small', border: true, emptyText: localize('common.supplyimpactdialog.text_cc595dd320e7'), 'data-test': 'impact-orders' }, () => [
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_3d5436ea23d2'), prop: 'orderNumber', width: 170 }),
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_ad4af312dbc2'), prop: 'customerName' }),
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_aea82737cc01'), prop: 'productName' }),
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_3640cefb57fe'), width: 120 }, { default: ({ row }: { row: SupplyImpactOrder }) => `${row.undeliveredQuantity} ${row.unit ?? ''}` }),
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_7d0e25d161e5'), prop: 'requiredDeliveryDate', width: 110 }),
    h(ElTableColumn, { label: localize('common.supplyimpactdialog.text_748cd875b23a'), width: 130 }, { default: ({ row }: { row: SupplyImpactOrder }) => (row.linkedBy === 'PLAN' ? localize('common.supplyimpactdialog.text_a3e54e1a2854') : localize('common.supplyimpactdialog.text_b90a686393ee')) }),
  ]),
});
const GapList = defineComponent({
  props: { gaps: { type: Array as () => SupplyImpactGap[], required: true } },
  setup: (p) => () => (p.gaps.length
    ? h(ElAlert, { type: 'warning', closable: false, title: localize('common.supplyimpactdialog.text_9989b972ca73'), 'data-test': 'impact-gaps' },
      { default: () => h('ul', p.gaps.map((g) => h('li', g.message))) })
    : null),
});

const canRunPrice = computed(() => !!props.target.materialTypeId);

async function run(): Promise<void> {
  const epoch = ++requestEpoch;
  const signature = requestSignature();
  loading.value = true;
  error.value = '';
  disruption.value = null;
  quality.value = null;
  price.value = null;
  try {
    if (event.value === 'disruption') {
      const value = await fetchDisruption(props.factoryId, props.target, horizonDays.value);
      if (isCurrentRequest(epoch, signature)) disruption.value = value;
    } else if (event.value === 'quality') {
      const value = await fetchQuality(props.factoryId, props.target, range.value?.[0], range.value?.[1]);
      if (isCurrentRequest(epoch, signature)) quality.value = value;
    } else if (canRunPrice.value) {
      const value = await fetchPrice(props.factoryId, props.target.materialTypeId as string, percent.value);
      if (isCurrentRequest(epoch, signature)) price.value = value;
    }
  } catch (e) {
    if (isCurrentRequest(epoch, signature)) error.value = e instanceof Error ? e.message : localize('common.supplyimpactdialog.text_bf4cedf76a4e');
  } finally {
    if (isCurrentRequest(epoch, signature)) loading.value = false;
  }
}

function requestSignature(): string {
  return JSON.stringify({
    factoryId: props.factoryId,
    supplierId: props.target.supplierId || null,
    materialTypeId: props.target.materialTypeId || null,
    event: event.value,
    horizonDays: horizonDays.value,
    range: range.value,
    percent: percent.value,
  });
}

function isCurrentRequest(epoch: number, signature: string): boolean {
  return epoch === requestEpoch && signature === requestSignature();
}

function clearResults(): void {
  disruption.value = null;
  quality.value = null;
  price.value = null;
  error.value = '';
  loading.value = false;
}

watch(() => props.modelValue, (open) => {
  requestEpoch += 1;
  clearResults();
  if (open) {
    event.value = 'disruption';
    void run();
  }
}, { immediate: true });

watch(() => [props.factoryId, props.target.supplierId, props.target.materialTypeId], () => {
  requestEpoch += 1;
  clearResults();
  if (props.modelValue) void run();
});

watch([event, range, horizonDays, percent], () => {
  if (requestEpoch > 0) {
    requestEpoch += 1;
    clearResults();
  }
}, { flush: 'sync' });
</script>

<style scoped>
.params { display: flex; align-items: center; gap: 8px; margin: 12px 0; }
h4 { margin: 14px 0 6px; }
</style>
