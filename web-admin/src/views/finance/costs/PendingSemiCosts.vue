<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { get, post } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { useT } from '@/i18n-pilot/useT';

interface Pool {
  stockId: number | string;
  planId?: string;
  batch: string;
  product: string;
  unit: string;
  quantity: number;
  version: number;
  outputs?: number;
  shipments: number;
}

const props = defineProps<{ factoryId: string; finished?: boolean }>();
const { t } = useT();
const endpoint = `/${props.factoryId}/finance/${props.finished ? 'pending-finished-costs' : 'pending-semi-costs'}`;
const pools = ref<Pool[]>([]);
interface Waiting {
  stockId: string;
  batch: string;
  sourceId: string;
  ready: boolean;
}
const waiting = ref<Waiting[]>([]);
const auth = useAuthStore();
interface Policy { mode: 'A' | 'C'; freezePending: boolean }
const policy = ref<Policy>();
const savedPolicy = ref<Policy>();
async function savePolicy() {
  if (!policy.value || busy.value || selected.value) return;
  busy.value = true;
  notice.value = '';
  try {
    const response = await post<Policy>(endpoint + '/policy', { ...policy.value });
    if (!response.success || !response.data) throw new Error(response.message);
    savedPolicy.value = { ...response.data };
    notice.value = t('common.costPolicy.saved');
  } catch (error) {
    notice.value = error instanceof Error ? error.message : t('common.semiCost.failure');
  } finally {
    busy.value = false;
  }
}
const selected = ref<Pool>();
const cost = ref('');
const documentRef = ref('');
const attachmentRef = ref('');
const busy = ref(false);
const failed = ref(false);
const notice = ref('');
let key = '';

async function load() {
  busy.value = true;
  failed.value = false;
  selected.value = undefined;
  pools.value = [];
  waiting.value = [];
  try {
    const response = await get<Pool[]>(endpoint);
    if (!response.success || !response.data) throw new Error(response.message);
    pools.value = response.data;
    if (props.finished) {
      policy.value = undefined;
      const config = await get<Policy>(endpoint + '/policy');
      if (!config.success || !config.data) throw new Error(config.message);
      savedPolicy.value = config.data;
      policy.value = { ...config.data };
      const sources = await get<Waiting[]>(endpoint + '/waiting-on-source');
      if (!sources.success || !sources.data) throw new Error(sources.message);
      waiting.value = sources.data;
    }
  } catch {
    failed.value = true;
  } finally {
    busy.value = false;
  }
}

function edit(row: Pool) {
  selected.value = row;
  cost.value = documentRef.value = attachmentRef.value = notice.value = '';
  key = crypto.randomUUID();
}

async function inherit(row: Waiting) {
  if (busy.value || selected.value || !row.ready) return;
  busy.value = true;
  notice.value = '';
  try {
    const result = await post<{ workflowId?: string; updatedBatches: number }>(
      endpoint + '/' + encodeURIComponent(row.stockId) + '/inherit', {});
    if (!result.success || !result.data) throw new Error(result.message);
    notice.value = result.data.workflowId
      ? t('common.semiCost.approval')
      : t('common.semiCost.saved', { count: result.data.updatedBatches });
    await load();
  } catch (error) {
    notice.value = error instanceof Error ? error.message : t('common.semiCost.failure');
  } finally {
    busy.value = false;
  }
}

async function save() {
  const row = selected.value;
  if (!row || busy.value || !documentRef.value.trim() || !(Number(cost.value) > 0)) return;
  busy.value = true;
  notice.value = '';
  try {
    const result = await post<{ workflowId?: string; updatedBatches: number }>(`${endpoint}/${encodeURIComponent(row.stockId)}`, {
      unit: row.unit, version: row.version, idempotencyKey: key, unitCost: cost.value,
      documentRef: documentRef.value.trim(), attachmentRef: attachmentRef.value.trim() || null,
    });
    if (!result.success || !result.data) throw new Error(result.message);
    notice.value = t('common.semiCost.saved', { count: result.data.updatedBatches });
    if (result.data.workflowId) notice.value += ' ' + t('common.semiCost.approval');
    await load();
  } catch (error) {
    notice.value = error instanceof Error ? error.message : t('common.semiCost.failure');
  } finally {
    busy.value = false;
  }
}
onMounted(load);
</script>

<template>
  <section class="cs-card pending-cost" :data-testid="finished ? 'pending-finished-costs' : 'pending-semi-costs'">
    <header>
      <strong>{{ finished ? t('common.finishedCost.title') : t('common.semiCost.title') }} ({{ pools.length }})</strong>
      <UButton color="neutral" variant="outline" :loading="busy" :disabled="!!selected" @click="load">{{ t('common.semiCost.refresh') }}</UButton>
    </header>
    <details v-if="policy && savedPolicy" class="policy">
      <summary>{{ t('common.costPolicy.title') }} · {{ savedPolicy.mode }}</summary>
      <form @submit.prevent="savePolicy">
        <fieldset :disabled="busy || !!selected || auth.currentRole !== 'factory_super_admin'">
          <legend>{{ t('common.costPolicy.scope') }}</legend>
          <label><input v-model="policy.mode" type="radio" value="A"> {{ t('common.costPolicy.current') }}</label>
          <label><input v-model="policy.mode" type="radio" value="C"> {{ t('common.costPolicy.reopen') }}</label>
          <label><input v-model="policy.freezePending" type="checkbox"> {{ t('common.costPolicy.pending') }}</label>
          <UButton type="submit" :loading="busy"
            :disabled="policy.mode === savedPolicy.mode && policy.freezePending === savedPolicy.freezePending">
            {{ t('common.costPolicy.save') }}
          </UButton>
        </fieldset>
      </form>
    </details>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="failed" role="alert">{{ t('common.semiCost.failure') }}</p>
    <p v-else-if="!busy && !pools.length && !waiting.length">{{ t('common.semiCost.empty') }}</p>
    <div v-if="pools.length" class="scroll">
      <table>
        <thead><tr>
          <th>{{ t('common.semiCost.product') }}</th><th v-if="!finished">{{ t('common.semiCost.plan') }}</th>
          <th>{{ t('common.semiCost.quantity') }}</th><th>{{ finished ? t('common.finishedCost.shipments') : t('common.semiCost.impact') }}</th>
          <th>{{ t('common.semiCost.action') }}</th>
        </tr></thead>
        <tbody>
          <tr v-for="row in pools" :key="row.stockId">
            <td>{{ row.product }}<br>{{ row.batch }}</td><td v-if="!finished">{{ row.planId }}</td>
            <td>{{ row.quantity }} {{ row.unit }}</td><td><template v-if="!finished">{{ row.outputs }} / </template>{{ row.shipments }}</td>
            <td><UButton :disabled="busy || !!selected" @click="edit(row)">{{ t('common.semiCost.enter') }}</UButton></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-for="row in waiting" :key="row.stockId + ':' + row.sourceId">
      {{ row.batch }} · {{ t('common.finishedCost.source', { batch: row.sourceId }) }}
      <UButton v-if="row.ready" :disabled="busy || !!selected" @click="inherit(row)">
        {{ t('common.finishedCost.inherit') }}
      </UButton>
      <span v-else>{{ t('common.finishedCost.waiting') }}</span>
    </p>
    <form v-if="selected" @submit.prevent="save">
      <strong>{{ selected.batch }}</strong>
      <p>{{ t('common.semiCost.note') }}</p>
      <div class="fields">
        <label>{{ t('common.semiCost.cost') }} / {{ selected.unit }}
          <input v-model.trim="cost" required inputmode="decimal" pattern="[0-9]{1,10}([.][0-9]{1,4})?" :disabled="busy">
        </label>
        <label>{{ t('common.semiCost.document') }}
          <input v-model.trim="documentRef" required maxlength="200" :disabled="busy">
        </label>
        <label>{{ t('common.semiCost.attachment') }}
          <input v-model.trim="attachmentRef" maxlength="500" :disabled="busy">
        </label>
        <UButton color="neutral" variant="outline" type="button" :disabled="busy" @click="selected = undefined">{{ t('common.semiCost.cancel') }}</UButton>
        <UButton type="submit" :loading="busy" :disabled="!documentRef || !(Number(cost) > 0)">{{ t('common.semiCost.submit') }}</UButton>
      </div>
    </form>
  </section>
</template>

<style scoped>
.pending-cost { padding: 18px; margin-bottom: 16px; }
header, .fields { display: flex; gap: 12px; flex-wrap: wrap; align-items: center; }
header { justify-content: space-between; }
.fields { align-items: flex-end; }
.policy { margin-top: 12px; }
.policy summary { cursor: pointer; }
.policy fieldset { border: 1px solid var(--el-border-color-light); }
.policy label { display: flex; align-items: baseline; margin-bottom: 10px; }
.scroll { overflow: auto; }
table { width: 100%; text-align: left; white-space: nowrap; }
td, th { padding: 10px; border-bottom: 1px solid var(--el-border-color-light); }
form, p { margin-top: 12px; }
p { color: var(--el-text-color-secondary); }
label { display: grid; gap: 5px; margin-top: 10px; }
input { padding: 6px 10px; border: 1px solid var(--el-border-color); border-radius: 5px; }
</style>
