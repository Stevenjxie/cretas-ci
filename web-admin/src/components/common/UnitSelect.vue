<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import {
  canonicalSystemUnitCode,
  createSystemUnit,
  defaultUnitCode,
  findDuplicateUnit,
  listSystemUnits,
  normalizeUnitIdentity,
  unitAliases,
  type SystemUnit,
  type SystemUnitCategory,
} from '@/api/systemUnits';
import { handleCatchError } from '@/utils/errorToast';

const { t: localize } = useT();

const props = withDefaults(defineProps<{
  modelValue?: string | null;
  factoryId?: string | null;
  placeholder?: string;
  clearable?: boolean;
  disabled?: boolean;
  usageScope?: string;
  showSymbol?: boolean;
  appendTo?: HTMLElement;
  options?: SystemUnit[] | null;
}>(), {
  modelValue: '',
  factoryId: '',
  clearable: true,
  disabled: false,
  usageScope: '',
  showSymbol: true,
  options: null,
});

const emit = defineEmits<{
  'update:modelValue': [value: string];
  change: [value: string];
  created: [unit: SystemUnit];
}>();

const CREATE_VALUE = '__CREATE_SYSTEM_UNIT__';
const units = ref<SystemUnit[]>([]);
const loading = ref(false);
const query = ref('');
const dialogVisible = ref(false);
const submitting = ref(false);
const formRef = ref();
const form = reactive({
  unitCode: '',
  unitName: '',
  unitSymbol: '',
  category: 'COUNT' as SystemUnitCategory,
});

const sourceUnits = computed(() => props.options ?? units.value);
const activeUnits = computed(() => sourceUnits.value.filter((unit) => unit.isActive !== false && unit.unitName?.trim()));
const filteredUnits = computed(() => {
  const needle = normalizeUnitIdentity(query.value);
  if (!needle) return activeUnits.value;
  return activeUnits.value.filter((unit) => unitAliases(unit).some((alias) => normalizeUnitIdentity(alias).includes(needle)));
});
const exactMatch = computed(() => findDuplicateUnit(activeUnits.value, [query.value]));
const canCreate = computed(() => !props.usageScope && Boolean(query.value.trim()) && !exactMatch.value);
const selectedModelValue = computed(() => {
  const current = findDuplicateUnit(activeUnits.value, [props.modelValue]);
  return canonicalSystemUnitCode(current?.unitCode || props.modelValue);
});

const categoryOptions: Array<{ value: SystemUnitCategory; label: string }> = [
  { value: 'COUNT', get label() { return localize('common.unitselect.text_5e29d121dda0'); } },
  { value: 'WEIGHT', get label() { return localize('common.unitselect.text_5081ead9bbce'); } },
  { value: 'VOLUME', get label() { return localize('common.unitselect.text_59899b92d943'); } },
  { value: 'LENGTH', get label() { return localize('common.unitselect.text_fcd53935fd79'); } },
  { value: 'TEMPERATURE', get label() { return localize('common.unitselect.text_3732e264dfa9'); } },
];

const rules = {
  unitName: [{ required: true, get message() { return localize('common.unitselect.text_3d90a2fd5555'); }, trigger: 'blur' }],
  category: [{ required: true, get message() { return localize('common.unitselect.text_0e9a3adbf7b4'); }, trigger: 'change' }],
};

async function loadUnits(): Promise<void> {
  if (props.options !== null) return;
  if (!props.factoryId) return;
  loading.value = true;
  try {
    const response = await listSystemUnits(props.factoryId, props.usageScope || undefined);
    units.value = response.success && Array.isArray(response.data) ? response.data : [];
  } catch (error) {
    handleCatchError(error, localize('common.unitselect.text_ef69af12b38d'));
  } finally {
    loading.value = false;
  }
}

function filterUnits(value: string): void {
  query.value = value;
}

function selectValue(value: string): void {
  if (value === CREATE_VALUE) {
    openCreateDialog(query.value);
    return;
  }
  const canonical = canonicalSystemUnitCode(findDuplicateUnit(activeUnits.value, [value])?.unitCode || value);
  emit('update:modelValue', canonical);
  emit('change', canonical);
  query.value = '';
}

function openCreateDialog(name: string): void {
  const trimmed = name.trim();
  form.unitName = trimmed;
  form.unitCode = defaultUnitCode(trimmed);
  form.unitSymbol = trimmed;
  form.category = 'COUNT';
  dialogVisible.value = true;
}

function selectExisting(unit: SystemUnit): void {
  const value = canonicalSystemUnitCode(unit.unitCode);
  emit('update:modelValue', value);
  emit('change', value);
}

function generatedUnitCode(name: string): string {
  const base = defaultUnitCode(name) || 'unit';
  const usedCodes = new Set(units.value.map((unit) => normalizeUnitIdentity(unit.unitCode)));
  if (!usedCodes.has(normalizeUnitIdentity(base))) return base;
  for (let suffix = 2; suffix < 10000; suffix += 1) {
    const marker = `_${suffix}`;
    const candidate = `${base.slice(0, Math.max(1, 20 - marker.length))}${marker}`;
    if (!usedCodes.has(normalizeUnitIdentity(candidate))) return candidate;
  }
  return `${base.slice(0, 14)}_${Date.now().toString(36).slice(-5)}`;
}

async function submitUnit(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false);
  if (!valid || !props.factoryId) return;
  const duplicate = findDuplicateUnit(units.value, [form.unitName, form.unitSymbol]);
  if (duplicate) {
    selectExisting(duplicate);
    ElMessage.warning(localize('common.unitselect.text_fb30143c63a8', { name: duplicate.unitName }));
    dialogVisible.value = false;
    return;
  }

  form.unitCode = generatedUnitCode(form.unitName.trim());

  submitting.value = true;
  try {
    const response = await createSystemUnit(props.factoryId, {
      unitCode: form.unitCode.trim(),
      unitName: form.unitName.trim(),
      unitSymbol: form.unitSymbol.trim() || form.unitName.trim(),
      category: form.category,
      baseUnit: form.unitCode.trim(),
      conversionFactor: 1,
      decimalPlaces: form.category === 'COUNT' ? 0 : 3,
      isBaseUnit: true,
      isActive: true,
      isSystem: false,
      sortOrder: 100,
    });
    if (!response.success || !response.data) return;
    await loadUnits();
    const created = findDuplicateUnit(units.value, [response.data.unitCode, response.data.unitName]) || response.data;
    selectExisting(created);
    emit('created', created);
    dialogVisible.value = false;
    ElMessage.success(localize('common.unitselect.text_77de3d7bb9ff', { name: created.unitName }));
  } catch (error) {
    await loadUnits();
    const duplicate = findDuplicateUnit(units.value, [form.unitName, form.unitSymbol]);
    if (duplicate) {
      selectExisting(duplicate);
      dialogVisible.value = false;
      ElMessage.warning(localize('common.unitselect.text_fb30143c63a8', { name: duplicate.unitName }));
      return;
    }
    handleCatchError(error, localize('common.unitselect.text_6466b8aa6f7a'));
  } finally {
    submitting.value = false;
  }
}

watch(() => [props.factoryId, props.usageScope, props.options], (): void => { void loadUnits(); });
onMounted((): void => { void loadUnits(); });
</script>

<template>
  <div class="unit-select">
    <el-select
      :model-value="selectedModelValue"
      :placeholder="placeholder ?? localize('common.unitselect.text_164cb209d751')"
      :clearable="clearable"
      :disabled="disabled"
      :loading="loading"
      :append-to="appendTo"
      filterable
      :filter-method="filterUnits"
      style="width: 100%"
      @change="selectValue"
    >
      <el-option
        v-if="canCreate"
        :key="CREATE_VALUE"
        class="create-unit-option"
        :label="localize('common.unitselect.text_765bb9ec4fd0', { name: query.trim() })"
        :value="CREATE_VALUE"
      />
      <el-option
        v-for="unit in filteredUnits"
        :key="unit.unitCode"
        :label="showSymbol && unit.unitSymbol && unit.unitSymbol !== unit.unitName ? `${unit.unitName}（${unit.unitSymbol}）` : unit.unitName"
        :value="unit.unitCode"
      />
    </el-select>

    <el-dialog v-model="dialogVisible" :title="localize('common.unitselect.title_0cc735d0cc33')" width="440px" append-to-body :close-on-click-modal="false">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="86px">
        <el-form-item :label="localize('common.unitselect.label_21e4f26a7c46')" prop="unitName">
          <el-input v-model="form.unitName" maxlength="100" />
        </el-form-item>
        <el-form-item :label="localize('common.unitselect.label_9f93ed956a2a')">
          <el-input v-model="form.unitSymbol" maxlength="20" :placeholder="localize('common.unitselect.placeholder_fd9fe0f2d43e')" />
        </el-form-item>
        <el-form-item :label="localize('common.unitselect.label_71525b7fd81a')" prop="category">
          <el-select v-model="form.category" style="width: 100%">
            <el-option v-for="item in categoryOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <div class="unit-dialog-tip">{{ localize('common.unitselect.text_9c5050f9d618') }}</div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ localize('common.unitselect.text_2cd0f3be8738') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitUnit">{{ localize('common.unitselect.text_eee33291914b') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style lang="scss" scoped>
.unit-select { width: 100%; }
.unit-dialog-tip { margin-left: 86px; color: #909399; font-size: 12px; line-height: 1.5; }
:deep(.create-unit-option) { color: var(--cs-primary); font-weight: 600; }
</style>
