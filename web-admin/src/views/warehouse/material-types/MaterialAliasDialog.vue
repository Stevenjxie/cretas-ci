<script setup lang="ts">
import { CompatAlert, CompatDialog } from '@/components/compat';
import { ElMessage } from 'element-plus';

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * 物料别名管理弹窗 (仅写权限角色可打开, 门禁在 list.vue)
 *
 * 配方单、供应商单据上的叫法都可以加成别名, 搜索时能直接找到这个物料。
 * 错误文案原样显示后端 message (409「已是物料「Y」的别名」等), 拦截器已弹 sticky toast,
 * 这里再在弹窗内留一行, 用户关掉 toast 后仍能看到为什么没加成。
 */
import { ref, computed, watch } from 'vue';

import {
  listMaterialAliases,
  addMaterialAlias,
  deleteMaterialAlias,
  type MaterialAliasItem,
  type RawMaterialTypeRow,
} from '@/api/materialAliasMerge';
import { getErrorMessage } from '@/utils/errorToast';

const props = defineProps<{
  modelValue: boolean;
  factoryId: string;
  material: RawMaterialTypeRow | null;
}>();
const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void;
  (e: 'changed'): void;
}>();

const ALIAS_MAX_LEN = 100;

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
});

const aliases = ref<MaterialAliasItem[]>([]);
const loading = ref(false);
const adding = ref(false);
const newAlias = ref('');
const errorText = ref('');

const title = computed(() =>
  props.material ? t('warehouse.materialaliasdialog.message_4c206dc4d85b', { value1: String(props.material.name), value2: String(props.material.code || '-') }) : t('warehouse.materialaliasdialog.text_55c4cb3d7464'),
);
const trimmed = computed(() => newAlias.value.trim());
const tooLong = computed(() => trimmed.value.length > ALIAS_MAX_LEN);
const canAdd = computed(() => trimmed.value !== '' && !tooLong.value && !adding.value);

async function load(): Promise<void> {
  if (!props.material || !props.factoryId) return;
  loading.value = true;
  errorText.value = '';
  try {
    const res = await listMaterialAliases(props.factoryId, props.material.id);
    aliases.value = res.data || [];
  } catch (e) {
    errorText.value = getErrorMessage(e, t('warehouse.materialaliasdialog.text_6aab819738cf'));
  } finally {
    loading.value = false;
  }
}

watch(
  () => [props.modelValue, props.material?.id] as const,
  ([open]) => {
    if (open) {
      newAlias.value = '';
      aliases.value = [];
      void load();
    }
  },
  { immediate: true },
);

async function handleAdd(): Promise<void> {
  if (!props.material || !canAdd.value) return;
  adding.value = true;
  errorText.value = '';
  try {
    await addMaterialAlias(props.factoryId, props.material.id, trimmed.value);
    newAlias.value = '';
    ElMessage.success(t('warehouse.materialaliasdialog.text_e1bc98c89c5e'));
    await load();
    emit('changed');
  } catch (e) {
    errorText.value = getErrorMessage(e, t('warehouse.materialaliasdialog.text_4099fc93af33'));
  } finally {
    adding.value = false;
  }
}

async function handleDelete(item: MaterialAliasItem): Promise<void> {
  if (!props.material) return;
  errorText.value = '';
  try {
    await deleteMaterialAlias(props.factoryId, props.material.id, item.id);
    ElMessage.success(t('warehouse.materialaliasdialog.text_28ef223c004f'));
    await load();
    emit('changed');
  } catch (e) {
    errorText.value = getErrorMessage(e, t('warehouse.materialaliasdialog.text_fac58e28a6aa'));
  }
}
</script>

<template>
  <CompatDialog v-model="visible" :title="title" width="520px" destroy-on-close>
    <CompatAlert
      type="info"
      :closable="false"
      show-icon
      :title="t('warehouse.materialaliasdialog.title_1aa735864345')"
    />
    <CompatAlert
      v-if="errorText"
      class="alias-error"
      type="error"
      :closable="false"
      show-icon
      :title="errorText"
    />

    <div v-loading="loading" class="alias-list">
      <div v-if="!loading && aliases.length === 0" class="alias-empty">{{ t('warehouse.materialaliasdialog.text_939c4449883b') }}</div>
      <div v-for="item in aliases" :key="item.id" class="alias-row">
        <span class="alias-text">{{ item.alias }}</span>
        <UBadge variant="soft" v-if="item.source === 'MERGE'" size="sm" color="info">{{ t('warehouse.materialaliasdialog.text_7749f4c7ba98') }}</UBadge>
        <UButton
          variant="link"
          color="error"
          :data-test="`alias-delete-${item.id}`"
          @click="handleDelete(item)"
        >{{ t('warehouse.materialaliasdialog.text_2f9daa828907') }}</UButton>
      </div>
    </div>

    <div class="alias-add">
      <UInput
        v-model="newAlias"
        :placeholder="t('warehouse.materialaliasdialog.placeholder_a9c7ca83b86d')"
        :maxlength="ALIAS_MAX_LEN + 20"
        data-test="alias-input"
        @keyup.enter="handleAdd"
      />
      <UButton color="primary" :loading="adding" :disabled="!canAdd" data-test="alias-add" @click="handleAdd">
        {{ t('warehouse.materialaliasdialog.text_7a8a11ead507') }}
      </UButton>
    </div>
    <div v-if="tooLong" class="alias-too-long">{{ t('warehouse.materialaliasdialog.message_1180f0be05f6', { value1: ALIAS_MAX_LEN }) }}</div>
  </CompatDialog>
</template>

<style scoped>
.alias-error { margin-top: 8px; }
.alias-list { margin: 12px 0; min-height: 48px; }
.alias-empty { color: var(--cs-muted); padding: 8px 0; }
.alias-row { display: flex; align-items: center; gap: 8px; padding: 4px 0; border-bottom: 1px solid #f0f0f0; }
.alias-text { flex: 1; }
.alias-add { display: flex; gap: 8px; }
.alias-too-long { color: var(--cs-danger); font-size: 12px; margin-top: 4px; }
</style>
