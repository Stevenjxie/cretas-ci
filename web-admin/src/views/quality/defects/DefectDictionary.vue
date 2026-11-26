<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { get, post, put } from '@/api/request';
import { usePermissionStore } from '@/store/modules/permission';
import { formatDateTime, recentCalendarRange } from '@/utils/dateFormat';

const props = defineProps<{ factoryId: string }>();
const { t } = useI18n({ useScope: 'global' });
const permissions = usePermissionStore();
const canWrite = computed(() => permissions.canWrite('quality'));
const base = computed(() => `/${encodeURIComponent(props.factoryId)}/quality-defect-items`);
const reasons = ['DUPLICATE', 'PROCESS_CHANGED', 'INCORRECT_DEFINITION', 'NO_LONGER_USED', 'RESTORED', 'OTHER'] as const;
type Reason = typeof reasons[number];

interface Definition {
  code: string;
  name: string;
  category: string;
  workProcessIds: string[];
}
interface DefectItem extends Omit<Definition, 'category'> {
  id: string;
  category: string | null;
  enabled: boolean;
  statusReason: Reason | null;
  statusNote: string | null;
  statusChangedBy: number;
  statusChangedAt: string;
}
interface ProcessOption { id: string; name: string }
interface DistributionRow {
  workProcessId: string | null;
  unit: string | null;
  defectItemId: string | null;
  code: string | null;
  name: string | null;
  quantity: number;
}

const processId = ref<string>();
const [initialFrom, initialTo] = recentCalendarRange(30);
const from = ref(initialFrom);
const to = ref(initialTo);
const processes = ref<ProcessOption[]>([]);
const rows = ref<DefectItem[]>([]);
const distribution = ref<DistributionRow[]>([]);
const loading = ref(false);
const statsLoading = ref(false);
const listError = ref('');
const statsError = ref('');
const saving = ref(false);
const dialog = ref<'edit' | 'status' | null>(null);
const selected = ref<DefectItem | null>(null);
const form = ref<Definition>({ code: '', name: '', category: '', workProcessIds: [] });
const reason = ref<Reason>();
const note = ref('');
const statusReasons = computed(() => reasons.filter(value => selected.value?.enabled ? value !== 'RESTORED' : true));
const processNames = computed(() => new Map(processes.value.map(process => [process.id, process.name])));
const showStatusDialog = computed({
  get: () => dialog.value === 'status',
  set: visible => { if (!visible) dialog.value = null; },
});
const showEditDialog = computed({
  get: () => dialog.value === 'edit',
  set: visible => { if (!visible) dialog.value = null; },
});

let listRequest = 0;
let statsRequest = 0;
async function loadList() {
  const request = ++listRequest;
  const path = base.value;
  loading.value = true;
  listError.value = '';
  try {
    const [items, options] = await Promise.all([
      get<DefectItem[]>(path, { params: { workProcessId: processId.value || undefined } }),
      get<ProcessOption[]>(`${path}/processes`),
    ]);
    if (!items.success || !items.data) throw new Error(items.message);
    if (!options.success || !options.data) throw new Error(options.message);
    if (request !== listRequest) return;
    rows.value = items.data;
    processes.value = options.data;
  } catch (error) {
    if (request === listRequest) listError.value = error instanceof Error ? error.message : t('quality.defectDictionary.loadFailed');
  } finally {
    if (request === listRequest) loading.value = false;
  }
}

async function loadDistribution() {
  if (!from.value || !to.value || from.value > to.value) return;
  const request = ++statsRequest;
  statsLoading.value = true;
  statsError.value = '';
  distribution.value = [];
  try {
    const response = await get<DistributionRow[]>(`${base.value}/distribution`, {
      params: { workProcessId: processId.value || undefined, from: from.value, to: to.value },
    });
    if (!response.success || !response.data) throw new Error(response.message);
    if (request === statsRequest) distribution.value = response.data;
  } catch (error) {
    if (request === statsRequest) statsError.value = error instanceof Error ? error.message : t('quality.defectDictionary.loadFailed');
  } finally {
    if (request === statsRequest) statsLoading.value = false;
  }
}

watch(() => props.factoryId, () => {
  rows.value = [];
  processes.value = [];
  distribution.value = [];
  dialog.value = null;
  processId.value = undefined;
}, { flush: 'sync' });

watch([() => props.factoryId, processId], ([factoryId]) => {
  if (factoryId) {
    void loadList();
    void loadDistribution();
  }
}, { immediate: true });

function openEdit(row: DefectItem | null) {
  selected.value = row;
  form.value = row
    ? { code: row.code, name: row.name, category: row.category ?? '', workProcessIds: [...row.workProcessIds] }
    : { code: '', name: '', category: '', workProcessIds: [] };
  dialog.value = 'edit';
}

function openStatus(row: DefectItem) {
  selected.value = row;
  reason.value = row.enabled ? undefined : 'RESTORED';
  note.value = '';
  dialog.value = 'status';
}

const formError = ref('');
watch(dialog, () => { formError.value = ''; });

async function save() {
  if (saving.value || !canWrite.value || !dialog.value) return;
  const row = selected.value;
  const path = base.value;
  saving.value = true;
  formError.value = '';
  try {
    const response = dialog.value === 'status' && row
      ? await put<DefectItem>(`${path}/${row.id}/status`, { enabled: !row.enabled, reason: reason.value, note: note.value })
      : row
        ? await put<DefectItem>(`${path}/${row.id}`, form.value)
        : await post<DefectItem>(path, form.value);
    if (!response.success || !response.data) throw new Error(response.message);
    if (path === base.value) {
      dialog.value = null;
      await loadList();
    }
  } catch (error) {
    if (path === base.value) formError.value = error instanceof Error ? error.message : t('quality.defectDictionary.loadFailed');
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <section v-loading="loading" class="cs-card dictionary-card">
    <div class="dictionary-toolbar">
      <el-select v-model="processId" clearable :placeholder="t('quality.defectDictionary.allProcesses')" :aria-label="t('quality.defectDictionary.process')">
        <el-option v-for="process in processes" :key="process.id" :label="process.name" :value="process.id" />
      </el-select>
      <UButton color="neutral" variant="outline" @click="loadList">{{ t('quality.defectDictionary.refresh') }}</UButton>
      <UButton v-if="canWrite" icon="i-lucide-plus" @click="openEdit(null)">{{ t('quality.defectDictionary.create') }}</UButton>
    </div>
    <el-alert v-if="listError" type="error" :title="listError" :closable="false" />
    <el-table :data="rows" :empty-text="t('quality.defectDictionary.empty')">
      <el-table-column prop="code" :label="t('quality.defectDictionary.code')" min-width="110" />
      <el-table-column prop="name" :label="t('quality.defectDictionary.name')" min-width="135" />
      <el-table-column prop="category" :label="t('quality.defectDictionary.category')" min-width="115" />
      <el-table-column :label="t('quality.defectDictionary.applies')" min-width="165">
        <template #default="{ row }: { row: DefectItem }">
          {{ row.workProcessIds.length ? row.workProcessIds.map(id => processNames.get(id) ?? id).join(', ') : t('quality.defectDictionary.allProcesses') }}
        </template>
      </el-table-column>
      <el-table-column :label="t('quality.defectDictionary.status')" min-width="115">
        <template #default="{ row }: { row: DefectItem }">
          <el-tag :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? t('quality.defectDictionary.enable') : t('quality.defectDictionary.disable') }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('quality.defectDictionary.statusChange')" min-width="215">
        <template #default="{ row }: { row: DefectItem }">
          <div>{{ formatDateTime(row.statusChangedAt) }} · #{{ row.statusChangedBy }}</div>
          <div v-if="row.statusReason">{{ t('quality.defectDictionary.' + row.statusReason) }}<template v-if="row.statusNote"> · {{ row.statusNote }}</template></div>
        </template>
      </el-table-column>
      <el-table-column v-if="canWrite" :label="t('quality.defectDictionary.actions')" min-width="190">
        <template #default="{ row }: { row: DefectItem }">
          <UButton size="sm" color="neutral" variant="ghost" @click="openEdit(row)">{{ t('quality.defectDictionary.edit') }}</UButton>
          <UButton size="sm" :color="row.enabled ? 'error' : 'primary'" variant="ghost" @click="openStatus(row)">
            {{ row.enabled ? t('quality.defectDictionary.disable') : t('quality.defectDictionary.enable') }}
          </UButton>
        </template>
      </el-table-column>
    </el-table>
  </section>

  <section v-loading="statsLoading" class="cs-card dictionary-card">
    <h3>{{ t('quality.defectDictionary.distribution') }}</h3>
    <div class="dictionary-toolbar">
      <label>{{ t('quality.defectDictionary.from') }} <input v-model="from" type="date" :max="to"></label>
      <label>{{ t('quality.defectDictionary.to') }} <input v-model="to" type="date" :min="from"></label>
      <UButton color="neutral" variant="outline" :disabled="!from || !to || from > to" @click="loadDistribution">
        {{ t('quality.defectDictionary.search') }}
      </UButton>
    </div>
    <el-alert v-if="statsError" type="error" :title="statsError" :closable="false" />
    <el-table :data="distribution" :empty-text="t('quality.defectDictionary.empty')">
      <el-table-column :label="t('quality.defectDictionary.process')">
        <template #default="{ row }: { row: DistributionRow }">
          {{ row.workProcessId ? processNames.get(row.workProcessId) ?? row.workProcessId : t('quality.defectDictionary.unknownProcess') }}
        </template>
      </el-table-column>
      <el-table-column :label="t('quality.defectDictionary.item')">
        <template #default="{ row }: { row: DistributionRow }">
          {{ row.defectItemId ? `${row.code} · ${row.name}` : t('quality.defectDictionary.unassigned') }}
        </template>
      </el-table-column>
      <el-table-column prop="quantity" :label="t('quality.defectDictionary.quantity')" align="right" />
      <el-table-column :label="t('quality.defectDictionary.unit')">
        <template #default="{ row }: { row: DistributionRow }">{{ row.unit || t('quality.defectDictionary.unknownUnit') }}</template>
      </el-table-column>
    </el-table>
  </section>

  <el-dialog v-model="showEditDialog" :title="selected ? `${t('quality.defectDictionary.edit')} · ${selected.code} ${selected.name}` : t('quality.defectDictionary.create')"
    :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving" width="min(520px, 92vw)">
    <el-form label-position="top" :disabled="saving" @submit.prevent="save">
      <el-form-item :label="t('quality.defectDictionary.code')" required><el-input v-model="form.code" maxlength="30" /></el-form-item>
      <el-form-item :label="t('quality.defectDictionary.name')" required><el-input v-model="form.name" maxlength="80" /></el-form-item>
      <el-form-item :label="t('quality.defectDictionary.category')"><el-input v-model="form.category" maxlength="60" /></el-form-item>
      <el-form-item :label="t('quality.defectDictionary.applies')">
        <el-select v-model="form.workProcessIds" multiple filterable :placeholder="t('quality.defectDictionary.allProcesses')">
          <el-option v-for="process in processes" :key="process.id" :label="process.name" :value="process.id" />
        </el-select>
      </el-form-item>
      <el-alert v-if="formError" type="error" :title="formError" :closable="false" />
      <div class="dialog-actions">
        <UButton type="button" color="neutral" variant="outline" :disabled="saving" @click="dialog = null">{{ t('quality.defectDictionary.cancel') }}</UButton>
        <UButton type="submit" :loading="saving" :disabled="!form.code.trim() || !form.name.trim()">{{ t('quality.defectDictionary.save') }}</UButton>
      </div>
    </el-form>
  </el-dialog>
  <el-dialog v-model="showStatusDialog" :title="`${selected?.enabled ? t('quality.defectDictionary.disable') : t('quality.defectDictionary.enable')} · ${selected?.code} ${selected?.name}`"
    :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving" width="min(520px, 92vw)">
    <p v-if="selected?.enabled">{{ t('quality.defectDictionary.disableHint') }}</p>
    <el-form label-position="top" :disabled="saving" @submit.prevent="save">
      <el-form-item :label="t('quality.defectDictionary.reason')" required>
        <el-select v-model="reason" :placeholder="t('quality.defectDictionary.reason')">
          <el-option v-for="value in statusReasons" :key="value" :value="value" :label="t('quality.defectDictionary.' + value)" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="reason === 'OTHER'" :label="t('quality.defectDictionary.note')" required>
        <el-input v-model="note" type="textarea" maxlength="500" />
      </el-form-item>
      <el-alert v-if="formError" type="error" :title="formError" :closable="false" />
      <div class="dialog-actions">
        <UButton type="button" color="neutral" variant="outline" :disabled="saving" @click="dialog = null">{{ t('quality.defectDictionary.cancel') }}</UButton>
        <UButton type="submit" :loading="saving" :disabled="!reason || (reason === 'OTHER' && !note.trim())">
          {{ selected?.enabled ? t('quality.defectDictionary.disable') : t('quality.defectDictionary.enable') }}
        </UButton>
      </div>
    </el-form>
  </el-dialog>
</template>

<style scoped>
.dictionary-card { padding: 16px; margin-bottom: 16px; }
.dictionary-card h3 { margin: 0 0 12px; }
.dictionary-toolbar, .dialog-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-bottom: 12px; }
.dictionary-toolbar .el-select { width: 240px; }
.dictionary-toolbar input { border: 1px solid var(--el-border-color); border-radius: 4px; padding: 4px 8px; }
.dialog-actions { justify-content: flex-end; margin: 12px 0 0; }
</style>
