<!--
  QC-F4-QUARANTINE-WH-1202: 扣着的成品挪不挪进隔离仓 (工厂开关 quality.hold.quarantine_move_mode)
  + 哪个仓是隔离仓 (仓库默认用途 QUARANTINE_DEFAULT, 由本厂自己指定, ⛔ 系统不替工厂挑)。
  只经 QualityHoldSettingsController 读写; 后端两项写入都与建厂 AI 是同一个 service 方法。
-->
<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';
import {
  getQualityHoldSettings,
  updateQuarantineSettings,
  type QuarantineMoveMode,
  type QuarantineSettingsUpdate,
} from '@/api/qualityHoldSettings';
import { listWarehouses, type FactoryWarehouse } from '@/api/factoryWarehouse';

const props = defineProps<{ factoryId: string | null | undefined; canWrite: boolean }>();
const { t } = useT();

const OPTIONS: QuarantineMoveMode[] = ['BLOCK', 'INHERIT_AND_ALLOW', 'QUARANTINE_CHANNEL'];
const currentMode = ref<QuarantineMoveMode | null>(null);
const draftMode = ref<QuarantineMoveMode | null>(null);
const defaultMode = ref<QuarantineMoveMode>('BLOCK');
const currentWarehouse = ref<string | null>(null);
const draftWarehouse = ref<string | null>(null);
const warehouses = ref<FactoryWarehouse[]>([]);
const loading = ref(false);
const saving = ref(false);

const dirty = computed(
  () => draftMode.value !== currentMode.value || (draftWarehouse.value || null) !== currentWarehouse.value,
);
const activeWarehouses = computed(() => warehouses.value.filter((w) => w.isActive !== false));

function apply(data: { quarantineMoveMode?: QuarantineMoveMode; quarantineMoveModeDefault?: QuarantineMoveMode; quarantineWarehouseId?: string | null }) {
  currentMode.value = data.quarantineMoveMode ?? null;
  draftMode.value = data.quarantineMoveMode ?? null;
  if (data.quarantineMoveModeDefault) defaultMode.value = data.quarantineMoveModeDefault;
  currentWarehouse.value = data.quarantineWarehouseId ?? null;
  draftWarehouse.value = data.quarantineWarehouseId ?? null;
}

async function load() {
  if (!props.factoryId) return;
  loading.value = true;
  try {
    const [data, list] = await Promise.all([
      getQualityHoldSettings(props.factoryId),
      listWarehouses(props.factoryId),
    ]);
    apply(data);
    warehouses.value = Array.isArray(list?.data) ? list.data : [];
  } catch (e) {
    // request 拦截器已弹错误提示; 读不到就不显示选中值, 不猜默认
    console.error('[QuarantineSettings] load failed:', e);
  } finally {
    loading.value = false;
  }
}

async function save() {
  if (!props.factoryId || !props.canWrite || !dirty.value) return;
  const body: QuarantineSettingsUpdate = {};
  if (draftMode.value && draftMode.value !== currentMode.value) body.quarantineMoveMode = draftMode.value;
  if ((draftWarehouse.value || null) !== currentWarehouse.value) body.quarantineWarehouseId = draftWarehouse.value || null;
  saving.value = true;
  try {
    apply(await updateQuarantineSettings(props.factoryId, body));
    ElMessage.success(t('quality.quarantine.saved'));
  } catch (e) {
    console.error('[QuarantineSettings] save failed:', e);
  } finally {
    saving.value = false;
  }
}

watch(() => props.factoryId, load, { immediate: true });
</script>

<template>
  <div v-loading="loading" class="quarantine-card" data-testid="quality-quarantine">
    <div class="quarantine-title">{{ t('quality.quarantine.title') }}</div>
    <div class="quarantine-desc">{{ t('quality.quarantine.desc') }}</div>
    <el-radio-group v-model="draftMode" :disabled="!canWrite">
      <el-radio v-for="opt in OPTIONS" :key="opt" :value="opt" :data-testid="'quarantine-mode-' + opt">
        {{ t('quality.quarantine.option.' + opt) }}
        <el-tag v-if="opt === defaultMode" size="small" type="info">{{ t('quality.quarantine.defaultTag') }}</el-tag>
      </el-radio>
    </el-radio-group>
    <div class="quarantine-row">
      <span class="quarantine-label">{{ t('quality.quarantine.warehouseLabel') }}</span>
      <el-select
        v-model="draftWarehouse"
        clearable
        filterable
        size="small"
        :disabled="!canWrite"
        :placeholder="t('quality.quarantine.warehousePlaceholder')"
        data-testid="quarantine-warehouse"
      >
        <el-option
          v-for="w in activeWarehouses"
          :key="w.id"
          :value="w.id"
          :label="w.name + ' (' + w.code + ')'"
        />
      </el-select>
    </div>
    <div v-if="!draftWarehouse" class="quarantine-note" data-testid="quarantine-not-set">
      {{ t('quality.quarantine.notSetNote') }}
    </div>
    <div class="quarantine-actions">
      <el-button
        v-if="canWrite"
        type="primary"
        size="small"
        :loading="saving"
        :disabled="!dirty"
        data-testid="quarantine-save"
        @click="save"
      >
        {{ t('quality.quarantine.save') }}
      </el-button>
      <span v-else class="quarantine-desc">{{ t('quality.quarantine.readonly') }}</span>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.quarantine-card {
  margin-bottom: 16px;
  padding: 12px 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
}
.quarantine-title {
  font-weight: 600;
  margin-bottom: 4px;
}
.quarantine-desc,
.quarantine-note {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin-bottom: 8px;
}
.quarantine-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 8px 0;
}
.quarantine-actions {
  margin-top: 8px;
}
</style>
