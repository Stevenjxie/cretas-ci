<script setup lang="ts">
import { CompatAlert, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { computed, ref, watch } from 'vue';
import { getInventory, type ProcessSheetInventoryItem } from '@/api/processSheet';
import { normalizeMassQuantityForReporting } from '@/utils/processSheetUnits';

const props = defineProps<{
  factoryId: string;
  planId: string;
  processCode: string;
  /** SP-F role-mode fix: 链内唯一工序序号; 传给后端双键过滤, 隔离同 archetype 多工序库存。 */
  processOrder?: number;
}>();

const rows = ref<ProcessSheetInventoryItem[]>([]);
const loading = ref(false);
const errorMessage = ref('');
let refreshSeq = 0;

const displayRows = computed(() => rows.value.map((row) => {
  const produced = normalizeMassQuantityForReporting(Number(row.produced), row.unit);
  const used = normalizeMassQuantityForReporting(Number(row.used), row.unit);
  const remaining = normalizeMassQuantityForReporting(Number(row.remaining), row.unit);
  const sourceUnit = row.unit?.trim().toLowerCase();
  return {
    ...row,
    produced: produced.quantity,
    used: used.quantity,
    remaining: remaining.quantity,
    unit: produced.unit,
    unitPrice: row.unitPrice == null
      ? row.unitPrice
      : ((sourceUnit === 'g' || sourceUnit === '克') ? row.unitPrice * 1000 : row.unitPrice),
  };
}));

async function refresh() {
  if (!props.factoryId || !props.planId) return;
  const seq = ++refreshSeq;
  loading.value = true;
  try {
    const resp = await getInventory(props.factoryId, props.planId, props.processCode, props.processOrder);
    if (seq !== refreshSeq) return;
    rows.value = resp.data || [];
    errorMessage.value = '';
  } catch {
    if (seq !== refreshSeq) return;
    rows.value = [];
    errorMessage.value = t('production.inventory_table.text_ce77f232c735');
  } finally {
    if (seq === refreshSeq) loading.value = false;
  }
}

watch(
  () => [props.factoryId, props.planId, props.processCode, props.processOrder],
  () => { void refresh(); },
  { immediate: true },
);
defineExpose({ refresh });
</script>

<template>
  <CompatAlert
    v-if="errorMessage"
    type="error"
    show-icon
    :closable="false"
    style="margin-bottom:8px"
  >
    <template #default>
      <span>{{ errorMessage }}</span>
      <UButton variant="link" color="primary" size="sm" @click="refresh">{{ t('production.inventory_table.text_9e6320b91e09') }}</UButton>
    </template>
  </CompatAlert>
  <CompatTable class="cs-table"
    :data="displayRows"
    v-loading="loading"
    size="small"
    border
    :empty-text="t('production.inventory_table.empty_text_02be53f8627b')"
    style="width:100%"
  >
    <CompatTableColumn prop="batchNumber" :label="t('production.inventory_table.label_cb5386f1a98a')" min-width="160" />
    <CompatTableColumn prop="produced" :label="t('production.inventory_table.label_fc59d2693952')" width="90" align="right" />
    <CompatTableColumn prop="used" :label="t('production.inventory_table.label_ed2b24a8ff2c')" width="90" align="right" />
    <CompatTableColumn prop="remaining" :label="t('production.inventory_table.label_83137cea0b82')" width="90" align="right">
      <template #default="{ row }">
        <span :style="{ color: row.remaining <= 0 ? 'var(--cs-danger)' : 'var(--cs-success)' }">
          {{ row.remaining }}
        </span>
      </template>
    </CompatTableColumn>
    <CompatTableColumn prop="unitPrice" :label="t('production.inventory_table.label_bc8d3ef315d2')" width="100" align="right">
      <template #default="{ row }">
        {{ row.unitPrice ? row.unitPrice.toFixed(2) : '—' }}
      </template>
    </CompatTableColumn>
    <CompatTableColumn prop="status" :label="t('production.inventory_table.label_6320b4a8722a')" width="80" align="center">
      <template #default="{ row }">
        <CompatTag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small">
          {{ row.status === 'ACTIVE' ? t('production.inventory_table.text_4d99c976beb8') : t('production.inventory_table.text_4f00787f5494') }}
        </CompatTag>
      </template>
    </CompatTableColumn>
  </CompatTable>
  <div v-if="rows.length === 0 && !loading && !errorMessage" style="text-align:center;color:var(--cs-muted);padding:12px;font-size:12px">
    {{ t('production.inventory_table.text_1213715c8bf6') }}
  </div>
</template>
