<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { get } from '@/api/request';
import { useT } from '@/i18n-pilot/useT';
import type { CsTableColumn } from '@/types/csTable';
import { formatAmount, formatDateTimeCell } from '@/utils/tableFormatters';

interface PendingPostingRow {
  deliveryNumber: string | null;
  amount: number | null;
  failureReason: string;
  createdAt: string | null;
  resolvedAt: string | null;
}

const props = defineProps<{ factoryId: string }>();
const { t } = useT();
const status = ref<'PENDING' | 'RESOLVED'>('PENDING');
const page = ref(1);
const size = 20;
const rows = ref<PendingPostingRow[]>([]);
const total = ref(0);
const loading = ref(false);
const failed = ref(false);
let request = 0;
const columns = computed<CsTableColumn<PendingPostingRow>[]>(() => [
  { accessorKey: 'deliveryNumber', header: t('common.pendingPosting.delivery') },
  { accessorKey: 'amount', header: t('common.pendingPosting.amount') },
  { accessorKey: 'failureReason', header: t('common.pendingPosting.reason') },
  { accessorKey: 'createdAt', header: t('common.pendingPosting.created') },
  ...(status.value === 'RESOLVED'
    ? [{ accessorKey: 'resolvedAt' as const, header: t('common.pendingPosting.resolvedAt') }]
    : []),
]);

async function load() {
  const sequence = ++request;
  loading.value = true;
  failed.value = false;
  try {
    const response = await get<{ content: PendingPostingRow[]; totalElements: number }>(
      `/${props.factoryId}/finance/ar-posting-pending`,
      { params: { status: status.value, page: page.value, size }, _silent: true },
    );
    if (sequence !== request) return;
    if (!response.success || !response.data) throw new Error(response.message);
    rows.value = response.data.content;
    total.value = response.data.totalElements;
  } catch {
    if (sequence === request) {
      failed.value = true;
      rows.value = [];
      total.value = 0;
    }
  } finally {
    if (sequence === request) loading.value = false;
  }
}

function changeStatus(next: typeof status.value) {
  if (status.value === next) return;
  status.value = next;
  page.value = 1;
}
watch([status, page], load, { immediate: true });
defineExpose({ load });
</script>

<template>
  <div data-testid="arap-pending-posting">
    <div class="mb-3 flex gap-2">
      <UButton :variant="status === 'PENDING' ? 'solid' : 'outline'" @click="changeStatus('PENDING')">
        {{ t('common.pendingPosting.pending') }}
      </UButton>
      <UButton :variant="status === 'RESOLVED' ? 'solid' : 'outline'" @click="changeStatus('RESOLVED')">
        {{ t('common.pendingPosting.resolved') }}
      </UButton>
    </div>
    <UAlert v-if="failed" color="error" variant="soft" :title="t('common.pendingPosting.error')" />
    <UTable v-else :data="loading ? [] : rows" :columns="columns" :loading="loading" class="cs-table">
      <template #empty>{{ t('common.pendingPosting.empty') }}</template>
      <template #deliveryNumber-cell="{ row }">{{ row.original.deliveryNumber ?? '—' }}</template>
      <template #amount-cell="{ row }">{{ formatAmount(row.original.amount) }}</template>
      <template #createdAt-cell="{ row }">{{ formatDateTimeCell(null, null, row.original.createdAt) }}</template>
      <template #resolvedAt-cell="{ row }">{{ formatDateTimeCell(null, null, row.original.resolvedAt) }}</template>
    </UTable>
    <UPagination v-if="total > size && !failed" v-model:page="page" :items-per-page="size" :total="total" class="mt-3" />
  </div>
</template>
