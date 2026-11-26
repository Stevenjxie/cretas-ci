<template>
  <el-card class="analysis-card" shadow="never" v-loading="busy">
    <template #header>
      <div class="analysis-toolbar">
        <strong>{{ t('production.byproductAnalysis.title') }}</strong>
        <div class="analysis-controls">
          <el-select
            v-model="selectedVersion"
            :aria-label="t('production.byproductAnalysis.version')"
            :disabled="busy || policies.length === 0"
            @change="loadAllocation"
          >
            <el-option
              v-for="policy in policies"
              :key="policy.version"
              :label="policyLabel(policy)"
              :value="policy.version"
            />
          </el-select>
          <el-button :disabled="busy" @click="load">{{ t('production.byproductAnalysis.refresh') }}</el-button>
          <el-button v-if="canEdit && current" :disabled="busy" @click="openEditor">
            {{ t('production.byproductAnalysis.edit') }}
          </el-button>
        </div>
      </div>
    </template>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />
    <template v-if="result">
      <dl class="analysis-summary">
        <div><dt>{{ t('production.byproductAnalysis.applied') }}</dt><dd>{{ policyLabel(result.policy) }}</dd></div>
        <div><dt>{{ t('production.byproductAnalysis.source') }}</dt><dd>{{ t(`production.byproductAnalysis.sources.${result.source}`) }}</dd></div>
        <div><dt>{{ t('production.byproductAnalysis.denominator') }}</dt><dd>{{ kg(result.denominatorKg) }}</dd></div>
        <div><dt>{{ t('production.byproductAnalysis.total') }}</dt><dd>{{ money(result.totalCost) }}</dd></div>
        <div><dt>{{ t('production.byproductAnalysis.perKg') }}</dt><dd>{{ money(result.mainCostPerKg, 4) }}</dd></div>
      </dl>
      <el-alert
        v-if="result.unknownReason"
        :title="t(`production.byproductAnalysis.reasons.${result.unknownReason}`)"
        type="info"
        show-icon
        :closable="false"
      />
      <el-table :data="rows" size="small">
        <el-table-column prop="name" :label="t('production.byproductAnalysis.product')" min-width="150" />
        <el-table-column :label="t('production.byproductAnalysis.weight')" min-width="120">
          <template #default="{ row }">{{ kg(row.weightKg) }}</template>
        </el-table-column>
        <el-table-column :label="t('production.byproductAnalysis.amount')" min-width="120">
          <template #default="{ row }">{{ money(row.amount) }}</template>
        </el-table-column>
      </el-table>
    </template>
  </el-card>
  <el-dialog
    v-model="editing"
    :title="t('production.byproductAnalysis.edit')"
    width="min(440px, 95vw)"
    :close-on-click-modal="!saving"
    :close-on-press-escape="!saving"
    :show-close="!saving"
  >
    <p>{{ t('production.byproductAnalysis.factoryScope', { factory: factoryId }) }}</p>
    <el-form label-position="top" @submit.prevent="save">
      <el-form-item :label="t('production.byproductAnalysis.applied')">
        <el-select v-model="draftMode" :disabled="saving">
          <el-option v-for="mode in modes" :key="mode" :value="mode" :label="modeLabel(mode)" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="draftMode === 'FIXED_RATIO'" :label="t('production.byproductAnalysis.mainShare')">
        <el-input-number
          v-model="draftShare"
          :precision="2"
          :step="0.01"
          :min="0.01"
          :max="100"
          :disabled="saving"
        />
      </el-form-item>
      <el-button :disabled="saving" @click="editing = false">{{ t('production.byproductAnalysis.cancel') }}</el-button>
      <el-button type="primary" native-type="submit" :loading="saving" :disabled="!canSave">
        {{ t('production.byproductAnalysis.save') }}
      </el-button>
    </el-form>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { get, put } from '@/api/request';
import { usePermissionStore } from '@/store/modules/permission';

const { t, locale } = useI18n();
const props = defineProps<{ factoryId: string; targetUrl: string }>();
const permissions = usePermissionStore();
const canEdit = computed(() => permissions.canWrite('production') || permissions.canWrite('finance'));
const modes = ['NONE', 'WEIGHT', 'FIXED_RATIO'] as const;
type Mode = typeof modes[number];
interface Policy { version: number; effectiveAt: string | null; mode: Mode; mainSharePct: number | null }
interface Share { name: string | null; weightKg: number | null; amount: number | null }
interface Result {
  policy: Policy;
  source: 'CRETAS_WEIGHING' | 'MISSING';
  unknownReason: string | null;
  mainWeightKg: number | null;
  denominatorKg: number | null;
  totalCost: number | null;
  mainCost: number | null;
  mainCostPerKg: number | null;
  byproducts: Share[];
}

const policies = ref<Policy[]>([]);
const selectedVersion = ref<number>();
const current = computed(() => policies.value[0]);
const result = ref<Result>();
const busy = ref(false);
const saving = ref(false);
const error = ref('');
const editing = ref(false);
const draftMode = ref<Mode>('NONE');
const draftShare = ref<number>();
const expectedVersion = ref<number>();
const canSave = computed(() => canEdit.value && expectedVersion.value != null && !saving.value
  && (draftMode.value !== 'FIXED_RATIO'
    || (draftShare.value != null && draftShare.value > 0 && draftShare.value <= 100)));
const policyUrl = computed(() => `/${props.factoryId}/production/byproduct-analysis/policies`);
const masked = computed(() => !permissions.canViewPrice || result.value?.unknownReason === 'PRICE_MASKED'
  || result.value?.unknownReason === 'SECRET_HIDDEN');
const rows = computed(() => result.value ? [
  { name: t('production.byproductAnalysis.mainProduct'), weightKg: result.value.mainWeightKg, amount: result.value.mainCost },
  ...result.value.byproducts.map(line => ({
    ...line, name: line.name || t('production.byproductAnalysis.unnamed'),
  })),
] : []);

function kg(value: number | null): string {
  return value == null ? '—' : `${new Intl.NumberFormat(locale.value, { maximumFractionDigits: 8 }).format(value)} kg`;
}

function money(value: number | null, digits = 2): string {
  if (masked.value) return '****';
  return value == null ? '—' : new Intl.NumberFormat(locale.value, {
    style: 'currency', currency: 'CNY', maximumFractionDigits: digits,
  }).format(value);
}

function modeLabel(mode: Mode): string {
  return t(`production.byproductAnalysis.modes.${mode}`);
}

function policyLabel(policy: Policy): string {
  const label = policy.mainSharePct == null ? modeLabel(policy.mode)
    : `${modeLabel(policy.mode)} (${new Intl.NumberFormat(locale.value, { style: 'percent', maximumFractionDigits: 2 }).format(policy.mainSharePct / 100)})`;
  const date = policy.effectiveAt ? new Date(policy.effectiveAt).toLocaleString(locale.value) : '';
  return [`v${policy.version}`, label, date].filter(Boolean).join(' · ');
}

function showError(cause: unknown): void {
  error.value = cause instanceof Error ? cause.message : t('production.byproductAnalysis.loadError');
}

async function loadAllocation(): Promise<void> {
  result.value = undefined;
  error.value = '';
  busy.value = true;
  try {
    const response = await get<Result>(props.targetUrl, { params: { version: selectedVersion.value } });
    if (!response.success || !response.data) throw new Error(response.message || t('production.byproductAnalysis.loadError'));
    result.value = response.data;
  } catch (cause) {
    showError(cause);
  } finally {
    busy.value = false;
  }
}

async function load(): Promise<void> {
  result.value = undefined;
  error.value = '';
  busy.value = true;
  try {
    const response = await get<Policy[]>(policyUrl.value);
    if (!response.success || !response.data?.length) throw new Error(response.message || t('production.byproductAnalysis.loadError'));
    policies.value = response.data;
    selectedVersion.value = current.value?.version;
    await loadAllocation();
  } catch (cause) {
    showError(cause);
  } finally {
    busy.value = false;
  }
}

function openEditor(): void {
  if (!current.value) return;
  expectedVersion.value = current.value.version;
  draftMode.value = current.value.mode;
  draftShare.value = current.value.mainSharePct ?? undefined;
  editing.value = true;
}

async function save(): Promise<void> {
  if (!canSave.value) return;
  saving.value = true;
  try {
    const response = await put<Policy>(policyUrl.value, {
      expectedVersion: expectedVersion.value,
      mode: draftMode.value,
      mainSharePct: draftMode.value === 'FIXED_RATIO' ? draftShare.value : null,
    });
    if (!response.success || !response.data) throw new Error(response.message || t('production.byproductAnalysis.loadError'));
    editing.value = false;
    await load();
  } catch (cause) {
    showError(cause);
  } finally {
    saving.value = false;
  }
}

onMounted(load);
</script>

<style scoped>
.analysis-card { margin-bottom: 16px; }
.analysis-toolbar, .analysis-controls { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.analysis-toolbar { justify-content: space-between; }
.analysis-controls .el-select { width: min(320px, 65vw); }
.analysis-controls .el-button + .el-button { margin-left: 0; }
.analysis-summary { display: flex; flex-wrap: wrap; gap: 12px 24px; margin: 0 0 12px; }
.analysis-summary dt { color: var(--el-text-color-secondary); font-size: 12px; }
.analysis-summary dd { margin: 4px 0 0; }
</style>
