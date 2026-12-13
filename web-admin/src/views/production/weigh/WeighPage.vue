<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { CompatTimeSelect } from '@/components/compat';

import { CompatDatePicker, CompatForm, CompatFormItem, CompatOption, CompatSelect, CompatTable, CompatTableColumn } from '@/components/compat';

/**
 * 迁移 P5「称重报工」/production/weigh（原型 R23 A①、R25、R34、R36）。
 * 选生产批次 → 选工序任务 → 逐笔称重（投入 / 良品毛重 / 皮重 / 不良 / 起止时间）。
 * 一项任务可以报多笔，每笔只累加，不把任务置完工。写入复用已有逐道报工接口，服务端同口径兜底校验。
 * 数据疑点（出成率 ≥100% / 起止相同 / 单位明显不符）只标「数据疑点 · 找谁核」，不改原值，不进异常。
 */
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { getBatchWorkProcessTasks, type WorkProcessTaskItem } from '@/api/processProduction';
import { listTaskWeighings, submitWeighing, type WeighingEntry } from '@/api/weighing';
import { ApiError } from '@/types/api';
import { beijingNow, buildPayload, checkWeigh, type WeighDraft, type WeighField } from './weighForm';

interface BatchOption { id: number; batchNumber: string; productName?: string; status?: string }

const auth = useAuthStore();
const route = useRoute();
const router = useRouter();
const factoryId = computed(() => auth.factoryId || '');

const batches = ref<BatchOption[]>([]);
const batchErr = ref('');
const batchId = ref<number | null>(route.query.batchId ? Number(route.query.batchId) : null);
const tasks = ref<WorkProcessTaskItem[]>([]);
const taskErr = ref('');
const taskId = ref<number | null>(route.query.taskId ? Number(route.query.taskId) : null);
const entries = ref<WeighingEntry[]>([]);
const entriesState = ref<'idle' | 'loading' | 'ok' | 'error'>('idle');
const entriesErr = ref('');

const task = computed(() => tasks.value.find((t) => t.id === taskId.value) ?? null);
const batch = computed(() => batches.value.find((b) => b.id === batchId.value) ?? null);

function freshDraft(): WeighDraft {
  const n = beijingNow(new Date());
  return { inputKg: '', goodGrossKg: '', tareKg: '', defectKg: '', date: n.date, start: n.time, end: n.time };
}
const draft = reactive<WeighDraft>(freshDraft());
const touched = ref(false);
const nowTick = ref(Date.now());
const check = computed(() => { void nowTick.value; return checkWeigh(draft, new Date()); });
const serverErr = reactive<Partial<Record<WeighField | 'form', string>>>({});
const fieldErr = (f: WeighField) => serverErr[f] || (touched.value ? check.value.errors[f] : '') || '';
const fieldWarn = (f: WeighField) => (!fieldErr(f) ? check.value.warnings[f] ?? '' : '');
const saving = ref(false);
const savedMsg = ref('');
let requestId = '';

const errOf = (e: unknown) => (e instanceof Error && e.message ? e.message : t('production.weigh_weighpage.text_6aa27f14bff1'));

async function loadBatches() {
  if (!factoryId.value) return;
  batchErr.value = '';
  try {
    const res = await get<{ content?: Array<Record<string, unknown>> }>(`/${factoryId.value}/processing/batches-with-clerk-wip`, {
      params: { page: 1, size: 100, status: 'IN_PROGRESS' }, _silent: true,
    });
    batches.value = (res.data?.content ?? []).map((b) => ({
      id: Number(b.id), batchNumber: String(b.batchNumber ?? b.id), productName: b.productName ? String(b.productName) : undefined,
      status: b.status ? String(b.status) : undefined,
    }));
  } catch (e) { batchErr.value = t('production.weigh_weighpage.text_e734431f753d', [errOf(e)]); }
}

async function loadTasks() {
  tasks.value = [];
  taskErr.value = '';
  if (!factoryId.value || !batchId.value) return;
  try {
    const res = await getBatchWorkProcessTasks(factoryId.value, batchId.value);
    tasks.value = (res.data ?? []).slice().sort((a, b) => a.processOrder - b.processOrder);
  } catch (e) { taskErr.value = t('production.weigh_weighpage.text_cd8a24aa53e2', [errOf(e)]); }
}

async function loadEntries() {
  entries.value = [];
  if (!factoryId.value || !taskId.value) { entriesState.value = 'idle'; return; }
  entriesState.value = 'loading';
  try {
    const res = await listTaskWeighings(factoryId.value, taskId.value);
    entries.value = res.data ?? [];
    entriesState.value = 'ok';
  } catch (e) { entriesState.value = 'error'; entriesErr.value = t('production.weigh_weighpage.text_f90993c8beb9', [errOf(e)]); }
}

watch(batchId, (v) => {
  void router.replace({ query: v ? { batchId: String(v) } : {} });
  if (task.value && task.value.productionBatchId !== v) taskId.value = null;
  void loadTasks();
});
watch(taskId, (v) => {
  if (v) void router.replace({ query: { batchId: String(batchId.value), taskId: String(v) } });
  void loadEntries();
});
onMounted(async () => { await loadBatches(); await loadTasks(); await loadEntries(); });

const n2 = (v: number | null | undefined) => (v === null || v === undefined ? '—' : Number(v).toFixed(2));
const pct = (v: number | null) => (v === null ? t('production.weigh_weighpage.text_7dd95f3d5a53') : `${(v * 100).toFixed(2)}%`);
const entryYield = (e: WeighingEntry) =>
  e.inputQuantity && e.inputQuantity > 0 && e.outputQuantity !== null ? e.outputQuantity / e.inputQuantity : null;
const entryTime = (e: WeighingEntry) => {
  const s = e.laborSegments?.[0];
  return s?.startTime || s?.endTime ? `${s?.startTime ?? '?'} – ${s?.endTime ?? '?'}` : t('production.weigh_weighpage.text_3e6cef391a68');
};
const totals = computed(() => {
  const withInput = entries.value.filter((e) => (e.inputQuantity ?? 0) > 0 && e.outputQuantity !== null);
  const input = withInput.reduce((a, e) => a + Number(e.inputQuantity), 0);
  const good = withInput.reduce((a, e) => a + Number(e.outputQuantity), 0);
  return { count: entries.value.length, input, good, rate: input > 0 ? good / input : null,
    suspects: entries.value.filter((e) => e.suspects.length).length };
});
function clearServerErr() { for (const k of Object.keys(serverErr)) delete serverErr[k as WeighField]; }
watch(draft, () => { clearServerErr(); savedMsg.value = ''; }, { deep: true });

function fieldOfError(e: ApiError): WeighField | 'form' {
  if (e.code === 'WEIGHING_TIME_IN_FUTURE') return e.message.startsWith('开始') ? 'start' : 'end';
  if (e.code === 'WEIGHING_TARE_NEGATIVE' || e.code === 'WEIGHING_TARE_EXCEEDS_GROSS'
    || e.code === 'WEIGHING_TARE_SCALE' || e.code === 'WEIGHING_TARE_UNIT_NOT_MASS') return 'tareKg';
  return 'form';
}

async function save() {
  touched.value = true;
  nowTick.value = Date.now();
  clearServerErr();
  if (!task.value || !batchId.value) { serverErr.form = t('production.weigh_weighpage.text_9099309aa159'); return; }
  if (!check.value.ok || check.value.netKg === null) return;
  if (!requestId) requestId = `weigh-${task.value.id}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
  saving.value = true;
  try {
    await submitWeighing(factoryId.value, batchId.value, buildPayload(draft, task.value.id, requestId, check.value.netKg));
    const msg = t('production.weigh_weighpage.text_81de2f4b4de9', [n2(Number(draft.inputKg)), n2(check.value.netKg)]);
    requestId = '';
    const keepDate = draft.date;
    Object.assign(draft, freshDraft(), { date: keepDate });
    touched.value = false;
    // 清空表单会触发上面的 watch(draft) 把提示清掉 ⇒ 等它跑完再显示「已保存」
    await nextTick();
    savedMsg.value = msg;
    await loadEntries();
  } catch (e) {
    const where = e instanceof ApiError ? fieldOfError(e) : 'form';
    const hint = e instanceof ApiError && e.actionHint ? `（${e.actionHint}）` : '';
    serverErr[where] = t('production.weigh_weighpage.text_f32e4bd40256', [errOf(e), hint]);
    // 被拦的请求没有落库，下一次点保存用新的请求号；网络超时等不明结果才需要沿用同一个号重试
    if (e instanceof ApiError && e.status && e.status < 500) requestId = '';
  } finally { saving.value = false; }
}
</script>

<template>
  <div class="weigh" data-testid="weigh-page">
    <header class="head">
      <h1>{{ t('production.weigh_weighpage.text_630983665580') }}</h1>
      <p class="why">{{ t('production.weigh_weighpage.text_525436315645') }}</p>
    </header>

    <UCard  class="card">
      <div class="pick">
        <label>{{ t('production.weigh_weighpage.text_c675b0572236') }}
          <CompatSelect v-model="batchId" filterable :placeholder="t('production.weigh_weighpage.text_3ed6d3531d54')" data-testid="weigh-batch" style="width: 280px">
            <CompatOption v-for="b in batches" :key="b.id" :value="b.id" :label="`${b.batchNumber}${b.productName ? ' · ' + b.productName : ''}`" />
          </CompatSelect>
        </label>
        <label>{{ t('production.weigh_weighpage.text_b7e9ac44df03') }}
          <CompatSelect v-model="taskId" :disabled="!batchId" :placeholder="t('production.weigh_weighpage.text_84aa99a7a69f')" data-testid="weigh-task" style="width: 240px">
            <CompatOption v-for="step in tasks" :key="step.id" :value="step.id" :label="t('production.weigh_weighpage.text_f3f6eabf693b', [step.processOrder, step.processName || t('production.weigh_weighpage.text_648cd106a0b7')])" />
          </CompatSelect>
        </label>
      </div>
      <p v-if="batchErr" class="bad">{{ batchErr }}</p>
      <p v-if="taskErr" class="bad">{{ taskErr }}</p>
      <p v-if="!batchErr && batches.length === 0" class="muted">{{ t('production.weigh_weighpage.text_349151d6aaef') }}</p>
    </UCard>

    <template v-if="task">
      <UCard  class="card">
        <h2>{{ t('production.weigh_weighpage.text_389d6ebdc06f', [batch?.batchNumber, task.processOrder, task.processName]) }}</h2>
        <CompatForm label-position="top" class="form" @submit.prevent="save">
          <div class="grid">
            <CompatFormItem :label="t('production.weigh_weighpage.text_c6b3ea676c74')" :error="fieldErr('inputKg')">
              <UInput v-model="draft.inputKg" inputmode="decimal" data-testid="weigh-input" />
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_c665a8cd2a3b')" :error="fieldErr('goodGrossKg')">
              <UInput v-model="draft.goodGrossKg" inputmode="decimal" data-testid="weigh-gross" />
              <div v-if="fieldWarn('goodGrossKg')" class="warn" data-testid="weigh-warn-gross">{{ fieldWarn('goodGrossKg') }}</div>
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_81009f10b7fe')" :error="fieldErr('tareKg')">
              <UInput v-model="draft.tareKg" inputmode="decimal" :placeholder="t('production.weigh_weighpage.text_91ae503fb20b')" data-testid="weigh-tare" />
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_8a961042b827')" :error="fieldErr('defectKg')">
              <UInput v-model="draft.defectKg" inputmode="decimal" :placeholder="t('production.weigh_weighpage.text_fc8011bab787')" data-testid="weigh-defect" />
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_194f14b5bc2b')" :error="fieldErr('date')">
              <CompatDatePicker v-model="draft.date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 100%" />
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_6a9906c79f26')" :error="fieldErr('start')">
              <CompatTimeSelect v-model="draft.start" start="00:00" end="23:55" step="00:05" :clearable="false" data-testid="weigh-start" style="width: 100%" />
            </CompatFormItem>
            <CompatFormItem :label="t('production.weigh_weighpage.text_f50276449943')" :error="fieldErr('end')">
              <CompatTimeSelect v-model="draft.end" start="00:00" end="23:55" step="00:05" :clearable="false" data-testid="weigh-end" style="width: 100%" />
              <div v-if="fieldWarn('end')" class="warn" data-testid="weigh-warn-end">{{ fieldWarn('end') }}</div>
            </CompatFormItem>
          </div>
          <p class="calc" data-testid="weigh-calc">
            {{ t('production.weigh_weighpage.text_6f985f82db1e') }} <b>{{ n2(check.netKg) }}</b> {{ t('production.weigh_weighpage.text_2721310e30db') }} <b>{{ pct(check.yieldRate) }}</b>
          </p>
          <p v-if="serverErr.form" class="bad" data-testid="weigh-server-error">{{ serverErr.form }}</p>
          <p v-if="savedMsg" class="ok" data-testid="weigh-saved">{{ savedMsg }}</p>
          <UButton color="primary" :loading="saving" :disabled="touched && !check.ok" data-testid="weigh-save" @click="save">{{ t('production.weigh_weighpage.text_2d7295e22037') }}</UButton>
        </CompatForm>
      </UCard>

      <UCard  class="card">
        <h2>{{ t('production.weigh_weighpage.text_063256d904a7') }}</h2>
        <p v-if="entriesState === 'error'" class="bad">{{ entriesErr }}</p>
        <p v-else-if="entriesState === 'ok'" class="muted" data-testid="weigh-totals">
          {{ t('production.weigh_weighpage.text_76e547a8fa54') }} {{ totals.count }} {{ t('production.weigh_weighpage.text_984a8bf030ca') }} {{ n2(totals.input) }} {{ t('production.weigh_weighpage.text_752d47a08e7d') }} {{ n2(totals.good) }} {{ t('production.weigh_weighpage.text_24c456142aa4') }} {{ pct(totals.rate) }}
          <template v-if="totals.suspects"> · <span class="suspect-n">{{ totals.suspects }} {{ t('production.weigh_weighpage.text_d9fe7bf4b6d3') }}</span></template>
        </p>
        <CompatTable v-if="entries.length" :data="entries" size="small" data-testid="weigh-entries">
          <CompatTableColumn :label="t('production.weigh_weighpage.text_8b6ff498515b')" min-width="120">
            <template #default="{ row }">{{ row.reportDate }} {{ entryTime(row) }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_21477bfd41fb')" width="90"><template #default="{ row }">{{ n2(row.inputQuantity) }}</template></CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_6f985f82db1e')" width="90"><template #default="{ row }">{{ n2(row.outputQuantity) }}</template></CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_ce852b83ba41')" width="80"><template #default="{ row }">{{ row.tareWeight === null ? t('production.weigh_weighpage.text_7eebaada8a26') : n2(row.tareWeight) }}</template></CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_6c2e17fe90d5')" width="80"><template #default="{ row }">{{ row.defectQuantity === null ? t('production.weigh_weighpage.text_87710589b979') : n2(row.defectQuantity) }}</template></CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_14026dc5dd7f')" width="90"><template #default="{ row }">{{ pct(entryYield(row)) }}</template></CompatTableColumn>
          <CompatTableColumn :label="t('production.weigh_weighpage.text_4f8f632bd8dd')" min-width="220">
            <template #default="{ row }">
              <div v-if="row.suspects.length" class="suspect" :data-testid="`weigh-suspect-${row.reportId}`">
                <span class="tag">{{ t('production.weigh_weighpage.text_3e26ff7527a3') }}{{ row.whoToCheck }}</span>
                <div class="reasons">{{ row.suspects.join('；') }}</div>
              </div>
              <span v-else class="muted">—</span>
            </template>
          </CompatTableColumn>
        </CompatTable>
        <p v-else-if="entriesState === 'ok'" class="muted">{{ t('production.weigh_weighpage.text_abcd2138aa0a') }}</p>
      </UCard>
    </template>
  </div>
</template>

<style scoped>
.weigh { padding: 16px 0; max-width: 1040px; }
.head h1 { margin: 0; font-size: var(--cs-type-title); color: var(--cs-text); }
.why { margin: 4px 0 12px; color: var(--cs-muted); font-size: var(--cs-type-body); max-width: 760px; }
.card { margin-bottom: 12px; }
h2 { margin: 0 0 10px; font-size: var(--cs-type-body); color: var(--cs-text); }
.pick { display: flex; gap: 16px; flex-wrap: wrap; }
.pick label { display: grid; gap: 4px; font-size: var(--cs-type-caption); color: var(--cs-muted); }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); gap: 0 16px; }
.calc { margin: 0 0 10px; color: var(--cs-text); font-size: var(--cs-type-body); }
.warn { margin-top: 4px; line-height: 1.4; color: var(--cs-warning); font-size: var(--cs-type-caption); }
.bad { margin: 4px 0 8px; color: var(--cs-danger); font-size: var(--cs-type-caption); }
.ok { margin: 4px 0 8px; color: var(--cs-success); font-size: var(--cs-type-caption); }
.muted { margin: 4px 0; color: var(--cs-muted); font-size: var(--cs-type-caption); }
.suspect .tag { display: inline-block; padding: 1px 8px; border-radius: 10px; border: 1px solid var(--cs-warning); color: var(--cs-warning); font-size: var(--cs-type-caption); }
.suspect .reasons { margin-top: 2px; color: var(--cs-muted); font-size: var(--cs-type-caption); }
.suspect-n { color: var(--cs-warning); }
@media (max-width: 640px) { .pick :deep(.el-select) { width: 100% !important; } }
</style>
