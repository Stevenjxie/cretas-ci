<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 交付风险: 扫描未交订单, 有风险的成为处理实例, 走 证据 → 影响 → 处理建议 → 负责人 → 处理结果。
 * 「无法判断」单独列出, 不算正常。这里只记录任务和结果, 排程、采购到各自页面处理。
 * 组件: Nuxt UI (UTable / UBadge / USlideover / USelectMenu / UTextarea / UButton) + --cs-*; 详情抽屉整体是 USlideover。
 */
import { ref, computed, onMounted } from 'vue';

import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { badgeColor } from '@/utils/csBadge';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import {
  listDeliveryRisks,
  scanDeliveryRisks,
  getDeliveryRisk,
  listAssignees,
  assignDeliveryRisk,
  recheckDeliveryRisk,
  finishDeliveryRisk,
  type Assignee,
  type DeliveryRiskCase,
  type DeliveryRiskDetail,
  type RiskLevel,
  type ScanResult,
} from '@/api/deliveryRisks';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId || '');
// 与后端写接口的 @RequirePermission 同一份口径
const canWrite = computed(() => permissionStore.canWrite('production') || permissionStore.canWrite('sales'));

const LEVEL_LABEL: Record<RiskLevel, string> = { get RISK() { return t('production.delivery_risks_index.text_45bc4a2fbada'); }, get UNKNOWN() { return t('production.delivery_risks_index.text_bb02f3f67bb3'); }, get OK() { return t('production.delivery_risks_index.text_296de0e31f8c'); } };
const LEVEL_TAG: Record<RiskLevel, 'danger' | 'warning' | 'success'> = { RISK: 'danger', UNKNOWN: 'warning', OK: 'success' };
const ROLE_LABEL: Record<string, string> = { get production_manager() { return t('production.delivery_risks_index.text_76ab7d3b41f2'); }, get procurement_manager() { return t('production.delivery_risks_index.text_6e098153a586'); } };

const scanColumns = computed<TableColumn<ScanResult['orders'][number]>[]>(() => [
  { accessorKey: 'orderNumber', header: t('production.delivery_risks_index.text_3d5436ea23d2') },
  { id: 'due', header: t('production.delivery_risks_index.text_7d0e25d161e5') },
  { id: 'level', header: t('production.delivery_risks_index.text_14163a5df29f') },
  { id: 'note', header: t('production.delivery_risks_index.text_4262c45dc797') },
]);
const caseColumns = computed<TableColumn<DeliveryRiskCase>[]>(() => [
  { id: 'order', header: t('production.delivery_risks_index.text_3d5436ea23d2') },
  { id: 'customer', header: t('production.delivery_risks_index.text_ad4af312dbc2') },
  { id: 'due', header: t('production.delivery_risks_index.text_7d0e25d161e5') },
  { id: 'level', header: t('production.delivery_risks_index.text_ea40e5451f61') },
  { accessorKey: 'stageLabel', header: t('production.delivery_risks_index.text_59eb8d03efea') },
  { id: 'owner', header: t('production.delivery_risks_index.text_a525346277ed') },
  { id: 'assessed', header: t('production.delivery_risks_index.text_aba1e5d23b59') },
]);
function onSelect(_: Event, r: { original: DeliveryRiskCase }) {
  openDetail(r.original);
}

const openOnly = ref(true);
const loading = ref(false);
const loadFailed = ref(false);
const rows = ref<DeliveryRiskCase[]>([]);
const scanning = ref(false);
const scan = ref<ScanResult | null>(null);

const detailVisible = ref(false);
const detail = ref<DeliveryRiskDetail | null>(null);
const assignees = ref<Assignee[]>([]);
const ownerUserId = ref<number | null>(null);
const task = ref('');
const result = ref('');
const busy = ref(false);
const isOpen = computed(() => !!detail.value && detail.value.case.closedAt == null);

function time(v: string | null) {
  return v ? v.replace('T', ' ').slice(0, 16) : '—';
}
function errorText(e: unknown, fallback: string) {
  return e instanceof Error && e.message ? e.message : fallback;
}

async function load() {
  if (!factoryId.value) return;
  loading.value = true;
  loadFailed.value = false;
  try {
    const res = await listDeliveryRisks(factoryId.value, openOnly.value);
    if (res.success) {
      rows.value = res.data ?? [];
    } else {
      loadFailed.value = true;
      ElMessage.error(res.message || t('production.delivery_risks_index.message_25f3652aa992'));
    }
  } catch (e) {
    loadFailed.value = true;
    ElMessage.error(errorText(e, t('production.delivery_risks_index.text_acdb109582f1')));
  } finally {
    loading.value = false;
  }
}

async function runScan() {
  scanning.value = true;
  try {
    const res = await scanDeliveryRisks(factoryId.value);
    if (res.success) {
      scan.value = res.data;
      await load();
    } else {
      ElMessage.error(res.message || t('production.delivery_risks_index.message_b1ca0741b05c'));
    }
  } catch (e) {
    ElMessage.error(errorText(e, t('production.delivery_risks_index.text_805fd2b7f565')));
  } finally {
    scanning.value = false;
  }
}

async function openDetail(row: DeliveryRiskCase) {
  detailVisible.value = true;
  // 同一条实例刷新时保留旧内容, 不让抽屉闪空
  if (detail.value?.case.id !== row.id) detail.value = null;
  task.value = '';
  result.value = '';
  try {
    const [d, a] = await Promise.all([getDeliveryRisk(factoryId.value, row.id), listAssignees(factoryId.value)]);
    if (d.success) {
      detail.value = d.data;
      // 负责人以服务端最新值为准: 传进来的 row 可能是指派之前的
      ownerUserId.value = d.data.case.ownerUserId;
    } else ElMessage.error(d.message || t('production.delivery_risks_index.message_19a7ca44a09a'));
    assignees.value = a.success ? a.data ?? [] : [];
  } catch (e) {
    ElMessage.error(errorText(e, t('production.delivery_risks_index.text_19a7ca44a09a')));
  }
}

async function act(run: () => Promise<{ success: boolean; message?: string }>, done: string) {
  if (!detail.value) return;
  const current = detail.value.case;
  busy.value = true;
  try {
    const res = await run();
    if (res.success) {
      ElMessage.success(done);
      await Promise.all([openDetail(current), load()]);
    } else {
      ElMessage.error(res.message || t('production.delivery_risks_index.message_0c3b4cf7aa25'));
    }
  } catch (e) {
    ElMessage.error(errorText(e, t('production.delivery_risks_index.text_b10d00fcbb77')));
  } finally {
    busy.value = false;
  }
}
const assign = () => act(() => assignDeliveryRisk(factoryId.value, detail.value!.case.id, ownerUserId.value!, task.value), t('production.delivery_risks_index.text_d96a3d56cf77'));
const recheck = () => act(() => recheckDeliveryRisk(factoryId.value, detail.value!.case.id), t('production.delivery_risks_index.text_f23cad25494d'));
const finish = (d: 'CLOSE' | 'CANCEL') => act(() => finishDeliveryRisk(factoryId.value, detail.value!.case.id, d, result.value), d === 'CLOSE' ? t('production.delivery_risks_index.text_6744b4c6a9aa') : t('production.delivery_risks_index.text_a37778f17c5f'));

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="cs-page-head">
      <div>
        <h2>{{ t('production.delivery_risks_index.text_549b9ed2803e') }}</h2>
        <p>{{ t('production.delivery_risks_index.text_df162154927a') }}</p>
      </div>
      <div class="head-actions">
        <UCheckbox v-model="openOnly" :label="t('production.delivery_risks_index.label_bd8bc9516c17')" @update:model-value="load" />
        <UButton v-if="canWrite" icon="i-lucide-refresh-cw" :loading="scanning" data-testid="scan" @click="runScan">{{ t('production.delivery_risks_index.action_59fdd967a6dd') }}</UButton>
      </div>
    </div>

    <UAlert v-if="loadFailed" color="error" variant="subtle" :title="t('production.delivery_risks_index.title_f7dce7fe00aa')" class="mb-3" />

    <section v-if="scan" class="cs-card" data-testid="scan-result">
      <header class="cs-card-head">
        {{ t('production.delivery_risks_index.text_5c4e5554a76a') }} {{ scan.scanned }} {{ t('production.delivery_risks_index.text_106a08d3755e') }} {{ scan.risk }}{{ t('production.delivery_risks_index.text_899d426736e5') }} {{ scan.unknown }}{{ t('production.delivery_risks_index.text_27d8bae0c0d0') }} {{ scan.ok }}{{ t('production.delivery_risks_index.text_7d5a9f525851') }} {{ scan.created }}{{ t('production.delivery_risks_index.text_8bb7671f9a58') }} {{ scan.refreshed }}
      </header>
      <UAlert v-if="scan.truncated" color="warning" variant="subtle" :title="t('production.delivery_risks_index.title_fbe3bd98f247')" class="m-3" />
      <UTable :data="scan.orders" :columns="scanColumns" class="cs-table">
        <template #due-cell="{ row }">{{ row.original.dueDate ?? t('production.delivery_risks_index.text_4d8c1c5b4283') }}</template>
        <template #level-cell="{ row }"><UBadge :color="badgeColor(LEVEL_TAG[row.original.level as RiskLevel])" variant="soft">{{ LEVEL_LABEL[row.original.level as RiskLevel] }}</UBadge></template>
        <template #note-cell="{ row }">{{ [...row.original.signals.map((s: { label: string }) => s.label), ...row.original.unknowns].join('；') || t('production.delivery_risks_index.text_922b533e0fda') }}</template>
      </UTable>
    </section>

    <section class="cs-card">
      <header class="cs-card-head">{{ t('production.delivery_risks_index.text_9a5bd8a620a9') }}</header>
      <UTable :data="rows" :columns="caseColumns" :loading="loading" class="cs-table cs-clickable" @select="onSelect">
        <template #empty>{{ t('production.delivery_risks_index.text_ae6684d86f53') }}</template>
        <template #order-cell="{ row }">{{ row.original.orderNumber ?? t('production.delivery_risks_index.text_a5f43ce5b9d2') }}</template>
        <template #customer-cell="{ row }">{{ row.original.customerName ?? t('production.delivery_risks_index.text_4d8c1c5b4283') }}</template>
        <template #due-cell="{ row }">{{ row.original.dueDate ?? t('production.delivery_risks_index.text_4d8c1c5b4283') }}</template>
        <template #level-cell="{ row }">
          <UBadge v-if="row.original.riskLevel" :color="badgeColor(LEVEL_TAG[row.original.riskLevel as RiskLevel])" variant="soft">{{ LEVEL_LABEL[row.original.riskLevel as RiskLevel] }}</UBadge>
          <span v-else>{{ t('production.delivery_risks_index.text_4d8c1c5b4283') }}</span>
        </template>
        <template #owner-cell="{ row }">{{ row.original.ownerName ?? t('production.delivery_risks_index.text_902634283f6c', [ROLE_LABEL[row.original.ownerRole] ?? row.original.ownerRole]) }}</template>
        <template #assessed-cell="{ row }">{{ time(row.original.assessedAt) }}</template>
      </UTable>
    </section>

    <USlideover
      :open="detailVisible"
      side="right"
      :title="detail ? t('production.delivery_risks_index.text_4f46fdd25853', [detail.case.orderNumber ?? '']) : t('production.delivery_risks_index.title_549b9ed2803e')"
      :description="t('production.delivery_risks_index.description_9fd8604d2c7c')"
      :ui="{ content: 'cs-slide', description: 'sr-only' }"
      @update:open="(o: boolean) => (detailVisible = o)"
    >
      <template #body>
        <template v-if="detail">
          <p>
            <UBadge :color="badgeColor(LEVEL_TAG[detail.assessment.level])" variant="soft" data-testid="detail-level">{{ LEVEL_LABEL[detail.assessment.level] }}</UBadge>
            {{ detail.case.stageLabel }} {{ t('production.delivery_risks_index.text_f53e43c9f2d3') }} {{ detail.assessment.dueDate ?? t('production.delivery_risks_index.text_4d8c1c5b4283') }}
          </p>
          <h4>{{ t('production.delivery_risks_index.text_428fb8bfeecf') }}</h4>
          <ul><li v-for="s in detail.assessment.signals" :key="s.code">{{ s.label }}</li><li v-if="!detail.assessment.signals.length">{{ t('production.delivery_risks_index.text_48d786f90829') }}</li></ul>
          <h4>{{ t('production.delivery_risks_index.text_d883c636d3f8') }}</h4>
          <ul><li v-for="(t, i) in detail.assessment.evidence" :key="i">{{ t }}</li></ul>
          <template v-if="detail.assessment.unknowns.length">
            <h4>{{ t('production.delivery_risks_index.text_436fde674629') }}</h4>
            <ul><li v-for="(t, i) in detail.assessment.unknowns" :key="i">{{ t }}</li></ul>
          </template>
          <h4>{{ t('production.delivery_risks_index.text_dfdcd4e5e7bb') }}</h4>
          <ul><li v-for="(t, i) in detail.assessment.impact" :key="i">{{ t }}</li></ul>
          <h4>{{ t('production.delivery_risks_index.text_d90d28a06816') }}</h4>
          <ul><li v-for="(t, i) in detail.assessment.suggestions" :key="i">{{ t }}</li><li v-if="!detail.assessment.suggestions.length">{{ t('production.delivery_risks_index.text_b336a174cd1f') }}</li></ul>

          <template v-if="isOpen && canWrite">
            <h4>{{ t('production.delivery_risks_index.text_42193c84124e') }}</h4>
            <USelectMenu v-model="ownerUserId" :items="assignees" value-key="id" label-key="name" :placeholder="t('production.delivery_risks_index.placeholder_5b894d63abb8')" class="w-full" data-testid="owner" />
            <UTextarea v-model="task" :rows="2" :placeholder="t('production.delivery_risks_index.placeholder_9bcbe4a8b777')" class="gap w-full" data-testid="task" />
            <div class="actions">
              <UButton :loading="busy" :disabled="!ownerUserId || !task.trim()" data-testid="assign" @click="assign">{{ t('production.delivery_risks_index.action_af0cb59bcd74') }}</UButton>
              <UButton color="neutral" variant="outline" :loading="busy" data-testid="recheck" @click="recheck">{{ t('production.delivery_risks_index.action_308f6f47419a') }}</UButton>
            </div>

            <h4>{{ t('production.delivery_risks_index.text_f62360f6e574') }}</h4>
            <UTextarea v-model="result" :rows="2" :placeholder="t('production.delivery_risks_index.placeholder_57da355b8a1c')" class="w-full" data-testid="result" />
            <div class="actions">
              <UButton color="success" :loading="busy" :disabled="!result.trim()" data-testid="close" @click="finish('CLOSE')">{{ t('production.delivery_risks_index.action_b88768cbeea9') }}</UButton>
              <UButton color="neutral" variant="outline" :loading="busy" :disabled="!result.trim()" data-testid="cancel" @click="finish('CANCEL')">{{ t('production.delivery_risks_index.action_6887372bdd16') }}</UButton>
            </div>
          </template>

          <h4>{{ t('production.delivery_risks_index.text_84fa4ccaece2') }}</h4>
          <ul>
            <li v-for="a in detail.actions" :key="a.id">{{ time(a.createdAt) }} {{ a.actionType === 'HANDLING_TASK' ? t('production.delivery_risks_index.text_5253040db864') : t('production.delivery_risks_index.text_bb7ef73495dd') }}：{{ a.reason }}</li>
            <li v-if="!detail.actions.length">{{ t('production.delivery_risks_index.text_b336a174cd1f') }}</li>
          </ul>
          <h4>{{ t('production.delivery_risks_index.text_2a7c9696d4f1') }}</h4>
          <ul>
            <li v-for="c in detail.checks" :key="c.id">{{ time(c.createdAt) }} {{ c.verdictLabel }}：{{ c.detail }}</li>
            <li v-if="!detail.checks.length">{{ t('production.delivery_risks_index.text_b336a174cd1f') }}</li>
          </ul>
          <h4>{{ t('production.delivery_risks_index.text_53e532dc4b08') }}</h4>
          <ul><li v-for="(e, i) in detail.events" :key="i">{{ time(e.createdAt) }} {{ e.detail }}</li></ul>
        </template>
      </template>
    </USlideover>
  </div>
</template>

<style scoped>
.page { padding: var(--cs-space-4); }
.head-actions { display: flex; align-items: center; gap: var(--cs-space-3); }
.gap { margin-top: 8px; }
.actions { display: flex; gap: 8px; margin-top: 8px; }
h4 { margin: var(--cs-space-4) 0 var(--cs-space-1); font-size: var(--cs-type-section); font-weight: 600; color: var(--cs-text); }
ul { margin: 0; padding-left: 1.25em; color: var(--cs-text); }
</style>
