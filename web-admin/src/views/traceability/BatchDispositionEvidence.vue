<script setup lang="ts">
import { CompatAlert, CompatTable, CompatTableColumn } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { getDispositionHistory, type DispositionHistoryRow } from '@/api/quality-disposition';
import { formatDateTime } from '@/utils/dateFormat';

const props = defineProps<{ factoryId?: string | null; batchId?: number | null }>();
const auth = useAuthStore(); const permission = usePermissionStore(); const router = useRouter();
const rows = ref<DispositionHistoryRow[]>([]); const loading = ref(false); const error = ref('');
const allowed = computed(() => permission.canAccess('quality') && Boolean(props.factoryId)
  && props.factoryId === auth.factoryId && Number.isSafeInteger(props.batchId) && Number(props.batchId) > 0);
let sequence = 0;
async function load() {
  const request = ++sequence; const actor = auth.user?.id; const factory = props.factoryId; const batch = props.batchId;
  rows.value = []; error.value = ''; loading.value = false;
  if (!allowed.value || !factory || batch == null) return;
  const current = () => request === sequence && allowed.value && factory === props.factoryId
    && batch === props.batchId && actor === auth.user?.id;
  loading.value = true;
  try {
    const history = await getDispositionHistory(factory, batch);
    if (!current()) return;
    if (history.some(row => row.batchId !== batch || !row.id || !row.inspectionId)) throw new Error(t('traceability.traceability_batchdispositionevidence.text_362c9690d96a'));
    rows.value = history.filter(row => row.requiresApproval === true);
  } catch (failure) {
    if (current()) error.value = failure instanceof Error ? failure.message : t('traceability.traceability_batchdispositionevidence.text_cb010e114c31');
  } finally { if (current()) loading.value = false; }
}
watch(() => [props.factoryId, props.batchId, auth.factoryId, auth.user?.id, allowed.value], load, { immediate: true });
onBeforeUnmount(() => { ++sequence; });
const actions: Record<string, string> = {
  get RELEASE() { return t('traceability.traceability_batchdispositionevidence.text_395eaf1afea6'); },
  get CONDITIONAL_RELEASE() { return t('traceability.traceability_batchdispositionevidence.text_c1f81ce537ce'); },
  get REWORK() { return t('traceability.traceability_batchdispositionevidence.text_895e1317401f'); },
  get SCRAP() { return t('traceability.traceability_batchdispositionevidence.text_d392529f3b02'); },
  get HOLD() { return t('traceability.traceability_batchdispositionevidence.text_63ec276c6386'); },
  get SPECIAL_APPROVAL() { return t('traceability.traceability_batchdispositionevidence.text_0b80a8b36501'); },
};
const statuses = {
  get PENDING() { return t('traceability.traceability_batchdispositionevidence.text_dcb49342a5e5'); },
  get APPROVED() { return t('traceability.traceability_batchdispositionevidence.text_b42cb548c1d4'); },
  get REJECTED() { return t('traceability.traceability_batchdispositionevidence.text_f098218a3032'); },
};
function openReview() {
  if (allowed.value) void router.push({ path: '/quality/disposition', query: { batchId: String(props.batchId) } });
}
</script>

<template>
  <section v-if="allowed" class="disposition-evidence" data-testid="disposition-evidence">
    <h3>{{ t('traceability.batchdispositionevidence.text_fee3cd8e88dd') }}</h3>
    <p>{{ t('traceability.batchdispositionevidence.text_380b9a62b95e') }}</p>
    <CompatAlert v-if="error" :title="error" type="error" :closable="false" />
    <p v-else-if="loading">{{ t('traceability.batchdispositionevidence.text_8295b93fa013') }}</p>
    <CompatTable v-else-if="rows.length" :data="rows" size="small">
      <CompatTableColumn :label="t('traceability.batchdispositionevidence.label_7033f7026579')" min-width="120"><template #default="{ row }">{{ actions[row.action] || row.actionDescription || t('traceability.batchdispositionevidence.text_0ee014f19bfd') }}</template></CompatTableColumn>
      <CompatTableColumn :label="t('traceability.batchdispositionevidence.label_5d9f1d27b14c')" min-width="100"><template #default="{ row }">{{ statuses[row.approvalStatus as keyof typeof statuses] || t('traceability.batchdispositionevidence.text_ea295dc207ae') }}</template></CompatTableColumn>
      <CompatTableColumn prop="approverName" :label="t('traceability.batchdispositionevidence.label_37a1ad5aa05d')" min-width="120" />
      <CompatTableColumn :label="t('traceability.batchdispositionevidence.label_85e9184c863c')" min-width="170"><template #default="{ row }">{{ formatDateTime(row.approvedAt) }}</template></CompatTableColumn>
    </CompatTable>
    <p v-else>{{ t('traceability.batchdispositionevidence.text_a5a768c36c70') }}</p>
    <UButton variant="link" color="primary" @click="openReview">{{ t('traceability.batchdispositionevidence.action_dcf47aefe89e') }}</UButton>
    <UButton color="neutral" v-if="error" variant="link" @click="load">{{ t('traceability.batchdispositionevidence.action_df7392cc96be') }}</UButton>
  </section>
</template>

<style scoped>
.disposition-evidence { margin-top: 16px; }
h3 { margin: 0 0 8px; font-size: 14px; }
p { color: var(--el-text-color-secondary); font-size: 12px; }
</style>
