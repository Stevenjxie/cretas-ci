<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { isAxiosError } from 'axios';
import { get, post } from '@/api/request';
import type { ApiResponse } from '@/types/api';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useT } from '@/i18n-pilot/useT';
import { ROLE_LABELS } from '@/utils/enumDisplay';
import { tradeCsv, type FeeDetail } from './tradeCsv';

interface Task {
  id: string; taskId: string; title: string; ownerRole: string;
  version: number; status: 'OPEN' | 'DONE' | 'CANCELLED';
}
const props = defineProps<{ mode: 'tasks' | 'fees'; factory: string }>();
const auth = useAuthStore();
const perm = usePermissionStore();
const { t } = useT();
const base = '/' + encodeURIComponent(props.factory) + '/trade-documents/' + props.mode;
const busy = ref(false);
const error = ref('');
const tasks = ref<Task[]>([]);
const numbers = ref<string[]>([]);
const selected = ref('');
const detail = ref<FeeDetail>();
const task = reactive({ taskId: '', title: '', ownerRole: '' });
const fee = reactive({ feeNumber: '', amount: '', batches: '' });
const batches = computed(() => fee.batches.split(/[,，]/).map(s => s.trim()));
const roles = computed(() => Object.keys(ROLE_LABELS)
  .filter(code => !['platform_admin', 'factory_admin', 'viewer', 'unactivated'].includes(code))
  .map(value => ({ value, label: ROLE_LABELS[value] })));

function unwrap<T>(response: ApiResponse<T>) {
  if (!response.success) throw new Error(response.message);
  return response.data;
}
async function run(action: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = '';
  try {
    await action();
  } catch (cause) {
    const message = isAxiosError(cause) ? cause.response?.data?.message : cause instanceof Error ? cause.message : '';
    error.value = [
      'BATCH_NOT_FOUND', 'FEE_CONFLICT', 'PRICE_REQUIRED', 'TASK_CONFLICT', 'DUPLICATE_BATCH',
      'TASK_OWNER_ONLY', 'TASK_NOT_FOUND', 'FEE_NOT_FOUND', 'INVALID_OWNER', 'FACTORY_ONLY',
    ]
      .includes(message) ? t('trade.' + message) : message || t('trade.error');
  } finally {
    busy.value = false;
  }
}
async function show(number: string) {
  detail.value = undefined;
  selected.value = number;
  if (number) detail.value = unwrap(await get<FeeDetail>(base + '/detail', { params: { number } }));
}
function selectFee(value: string) {
  return run(() => show(value));
}
async function reload() {
  if (props.mode === 'tasks') {
    tasks.value = unwrap(await get<Task[]>(base));
  } else {
    detail.value = undefined;
    numbers.value = unwrap(await get<string[]>(base));
    await show(numbers.value.includes(selected.value) ? selected.value : numbers.value[0] ?? '');
  }
}
async function create() {
  unwrap(await post<Task>(base, { ...task }));
  Object.assign(task, { taskId: '', title: '', ownerRole: '' });
  await reload();
}
async function change(row: Task, status: Task['status']) {
  unwrap(await post<Task>(base + '/' + row.id + '/status', { version: row.version, status }));
  await reload();
}
async function register() {
  selected.value = unwrap(await post<string>(base, {
    feeNumber: fee.feeNumber, amount: fee.amount, batchNumbers: batches.value,
  }));
  Object.assign(fee, { feeNumber: '', amount: '', batches: '' });
  await reload();
}
function download() {
  if (!detail.value) return;
  const link = document.createElement('a');
  link.href = URL.createObjectURL(new Blob([tradeCsv(detail.value, t)], { type: 'text/csv;charset=utf-8' }));
  link.download = 'batch-fees.csv';
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
}
onMounted(() => run(reload));
</script>

<template>
  <UCard class="trade">
    <template #header>
      <div class="bar">
        <b>{{ t('trade.' + mode) }}</b>
        <UButton size="sm" variant="outline" color="neutral" :loading="busy" @click="run(reload)">{{ t('trade.refresh') }}</UButton>
      </div>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="mode === 'tasks'">
      <form v-if="perm.canWrite('operations')" @submit.prevent="run(create)">
        <label>{{ t('trade.taskId') }}<UInput v-model="task.taskId" required maxlength="191" /></label>
        <label>{{ t('trade.title') }}<UInput v-model="task.title" required maxlength="200" /></label>
        <label>{{ t('trade.owner') }}<USelect v-model="task.ownerRole" :items="roles" /></label>
        <UButton type="submit" :loading="busy" :disabled="!task.taskId.trim() || !task.title.trim() || !task.ownerRole">{{ t('trade.create') }}</UButton>
      </form>
      <article v-for="row in tasks" :key="row.id" class="bar">
        <div>
          <b>{{ row.title }}</b> · {{ ROLE_LABELS[row.ownerRole] }} · {{ t('trade.' + row.status) }}
          <small>{{ row.taskId }} · {{ row.id }}</small>
        </div>
        <div v-if="auth.currentRole === row.ownerRole" class="actions">
          <template v-if="row.status === 'OPEN'">
            <UButton size="sm" :disabled="busy" @click="run(() => change(row, 'DONE'))">{{ t('trade.done') }}</UButton>
            <UButton size="sm" variant="outline" color="neutral" :disabled="busy" @click="run(() => change(row, 'CANCELLED'))">{{ t('trade.cancel') }}</UButton>
          </template>
          <UButton v-else size="sm" variant="outline" :disabled="busy" @click="run(() => change(row, 'OPEN'))">{{ t('trade.reopen') }}</UButton>
        </div>
      </article>
      <p v-if="!tasks.length && !busy && !error">{{ t('trade.empty') }}</p>
    </template>
    <template v-else>
      <p>{{ t('trade.note') }}</p>
      <form v-if="perm.canWrite('finance')" @submit.prevent="run(register)">
        <label>{{ t('trade.number') }}<UInput v-model="fee.feeNumber" required maxlength="80" /></label>
        <label>{{ t('trade.amount') }}<UInput v-model="fee.amount" inputmode="decimal" required /></label>
        <label>{{ t('trade.batches') }}<UInput v-model="fee.batches" required /></label>
        <UButton type="submit" :loading="busy" :disabled="!fee.feeNumber.trim() || !/^\d{1,14}(\.\d{1,2})?$/.test(fee.amount) || Number(fee.amount) <= 0 || batches.length > 200 || batches.includes('') || new Set(batches).size !== batches.length">{{ t('trade.register') }}</UButton>
      </form>
      <div v-if="numbers.length" class="bar">
        <USelect :model-value="selected" :items="numbers" :disabled="busy" :aria-label="t('trade.number')" @update:model-value="selectFee" />
        <UButton variant="outline" :disabled="busy || !detail" @click="download">{{ t('trade.export') }}</UButton>
      </div>
      <p v-else-if="!busy && !error">{{ t('trade.empty') }}</p>
      <template v-if="detail">
        <p>{{ t('trade.amount') }} · {{ detail.amount ?? t('trade.masked') }}</p>
        <p :role="detail.status === 'CANNOT_ALLOCATE' ? 'alert' : 'status'">{{ t('trade.' + detail.status) }}</p>
        <table>
          <thead><tr><th>{{ t('trade.batch') }}</th><th>{{ t('trade.weight') }}</th><th>{{ t('trade.share') }}</th></tr></thead>
          <tbody><tr v-for="(line, index) in detail.lines" :key="index">
            <td>{{ line.batchNumber ?? t('trade.unknown') }}</td><td>{{ line.netKg ?? t('trade.unknown') }}</td>
            <td>{{ detail.status === 'CANNOT_ALLOCATE' ? '—' : line.allocated ?? t('trade.masked') }}</td>
          </tr></tbody>
        </table>
      </template>
    </template>
  </UCard>
</template>

<style scoped>
.trade { margin-bottom: 12px; overflow-wrap: anywhere; }
.bar, form, .actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.bar { justify-content: space-between; }
form { align-items: end; margin-bottom: 16px; }
label { display: grid; gap: 4px; flex: 1 1 160px; }
small { display: block; color: var(--cs-muted); }
article, td, th { padding: 12px 0; border-bottom: 1px solid var(--cs-border); }
table { width: 100%; text-align: right; table-layout: fixed; }
td:first-child, th:first-child { text-align: left; }
p { margin: 8px 0; }
[role="alert"] { color: var(--ui-error); }
</style>
