<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';
import { get } from '@/api/request';
import { listActiveSuppliers } from '@/api/supplierManagement';
import { createOutsourceOrder, type CreateOutsourceOrder, type OutsourceOrderDetail } from '@/api/outsource';

const props = defineProps<{ factoryId: string }>();
const emit = defineEmits<{ close: []; created: [order: OutsourceOrderDetail] }>();
const { t } = useT();
type Line = Omit<CreateOutsourceOrder['lines'][number], 'plannedQuantity' | 'unitFee'> & {
  key: number; plannedQuantity: number | null; unitFee: number | null;
};
let nextKey = 0;
function newLine(): Line {
  return { key: ++nextKey, outsourceType: 'WHOLE', productTypeId: '', outputKind: 'FINISHED',
    plannedQuantity: null, unitFee: null };
}
const supplierId = ref('');
const expectedReturnDate = ref('');
const remark = ref('');
const lines = ref([newLine()]);
const supplierItems = ref<{ value: string; label: string }[]>([]);
const productItems = ref<{ value: string; label: string }[]>([]);
const kinds = computed(() => [
  { value: 'FINISHED', label: t('production.outsource.finished') },
  { value: 'SEMI', label: t('production.outsource.semi') },
] as const);
const loading = ref(true);
const loadFailed = ref(false);
const saving = ref(false);
const saveError = ref('');
const ready = computed(() => !loading.value && !loadFailed.value
  && supplierItems.value.length > 0 && productItems.value.length > 0);
const valid = computed(() => ready.value && supplierId.value && lines.value.every(line =>
  line.productTypeId && line.plannedQuantity !== null && Number.isFinite(line.plannedQuantity)
  && line.plannedQuantity > 0 && line.unitFee !== null && Number.isFinite(line.unitFee) && line.unitFee >= 0));

onMounted(async () => {
  try {
    const [suppliers, products] = await Promise.all([
      listActiveSuppliers(props.factoryId),
      get<{ id: string; name: string; unit: string | null }[]>(`/${props.factoryId}/product-types/active`, { _silent: true }),
    ]);
    if (!products.success || !products.data) throw new Error(products.message);
    supplierItems.value = suppliers.map(item => ({ value: item.id, label: item.name }));
    productItems.value = products.data.filter(item => item.unit?.trim())
      .map(item => ({ value: item.id, label: `${item.name} · ${item.unit}` }));
  } catch {
    loadFailed.value = true;
  } finally {
    loading.value = false;
  }
});

async function save() {
  if (!valid.value || saving.value) return;
  saving.value = true;
  saveError.value = '';
  try {
    const response = await createOutsourceOrder(props.factoryId, {
      supplierId: supplierId.value,
      expectedReturnDate: expectedReturnDate.value || undefined,
      remark: remark.value.trim() || undefined,
      lines: lines.value.map(line => ({
        outsourceType: line.outsourceType, outputKind: line.outputKind, productTypeId: line.productTypeId,
        plannedQuantity: Number(line.plannedQuantity), unitFee: Number(line.unitFee),
      })),
    });
    if (!response.success || !response.data) throw new Error(response.message);
    ElMessage.success(t('production.outsource.saved'));
    emit('created', response.data);
  } catch (error) {
    saveError.value = error instanceof Error && error.message ? error.message : t('production.outsource.createError');
  } finally {
    saving.value = false;
  }
}

function updateOpen(open: boolean) {
  if (!open && !saving.value) emit('close');
}
</script>

<template>
  <UModal :open="true" :dismissible="!saving" :close="!saving" :title="t('production.outsource.create')"
    :description="t('production.outsource.wholeHint')" :ui="{ content: 'sm:max-w-2xl' }"
    @update:open="updateOpen">
    <template #body>
      <UProgress v-if="loading" />
      <UAlert v-else-if="loadFailed" color="error" variant="soft" :title="t('production.outsource.optionsError')" />
      <UAlert v-else-if="!ready" color="warning" variant="soft" :title="t('production.outsource.optionsEmpty')" />
      <form v-else id="outsource-create-form" class="space-y-3" @submit.prevent="save">
        <div class="grid gap-3 sm:grid-cols-2">
          <UFormField :label="t('production.outsource.supplier')" required>
            <USelectMenu v-model="supplierId" :items="supplierItems" value-key="value" class="w-full" :disabled="saving"
              :aria-label="t('production.outsource.supplier')" data-testid="outsource-create-supplier" />
          </UFormField>
          <UFormField :label="t('production.outsource.expectedDate')">
            <UInput v-model="expectedReturnDate" type="date" class="w-full" :disabled="saving" />
          </UFormField>
        </div>
        <UFormField :label="t('production.outsource.remark')">
          <UInput v-model="remark" class="w-full" :disabled="saving" />
        </UFormField>
        <fieldset v-for="(line, index) in lines" :key="line.key" class="rounded-md border border-default p-3">
          <legend class="px-1">{{ t('production.outsource.line', { number: index + 1 }) }}</legend>
          <div class="grid gap-3 sm:grid-cols-2">
            <UFormField :label="t('production.outsource.product')" required>
              <USelectMenu v-model="line.productTypeId" :items="productItems" value-key="value" class="w-full" :disabled="saving"
                :aria-label="t('production.outsource.product')" data-testid="outsource-create-product" />
            </UFormField>
            <UFormField :label="t('production.outsource.outputKind')" required>
              <USelect v-model="line.outputKind" :items="kinds" class="w-full" :disabled="saving" />
            </UFormField>
            <UFormField :label="t('production.outsource.quantity')" required>
              <UInputNumber v-model="line.plannedQuantity" :min="0" :step="0.001" class="w-full" :disabled="saving" />
            </UFormField>
            <UFormField :label="t('production.outsource.unitFee')" required>
              <UInputNumber v-model="line.unitFee" :min="0" :step="0.01" class="w-full" :disabled="saving" />
            </UFormField>
          </div>
          <UButton v-if="lines.length > 1" type="button" class="mt-2" color="neutral" variant="outline" :disabled="saving"
            @click="lines.splice(index, 1)">{{ t('production.outsource.removeLine') }}</UButton>
        </fieldset>
        <UButton type="button" color="neutral" variant="outline" icon="i-lucide-plus" :disabled="saving"
          @click="lines.push(newLine())">{{ t('production.outsource.addLine') }}</UButton>
        <UAlert v-if="saveError" color="error" variant="soft" :title="saveError" />
      </form>
    </template>
    <template #footer>
      <UButton color="neutral" variant="outline" :disabled="saving" @click="emit('close')">{{ t('production.outsource.cancel') }}</UButton>
      <UButton type="submit" form="outsource-create-form" :disabled="!valid" :loading="saving">{{ t('production.outsource.save') }}</UButton>
    </template>
  </UModal>
</template>
