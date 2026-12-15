<script setup lang="ts">
/**
 * S4 产线产能与设备: 每条产线 (可细到产品) 每小时能做多少、按什么单位; 每个产品要用哪些设备。
 * 紧急插单判断「产能够不够 / 设备在不在」只读这里的配置: 没配或单位对不上会显示「缺配置」, 不会套默认值。
 * 人数配置: 最少人数 = 插单时比较当天排班人数, 不够只提示、不拦; 不填就不比较。最多人数 / 技能等级目前只保存。
 */
import { ref, computed, onMounted } from 'vue';
import { i18n } from '@/i18n';
import { handleCatchError } from '@/utils/errorToast';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Plus, Refresh } from '@element-plus/icons-vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';
import {
  getProductionLines,
  createProductionLine,
  getLineCapacityConfigs,
  setLineCapacity,
  deleteLineCapacity,
  getProductEquipmentRequirements,
  setProductEquipment,
  setProductionLineStaffing,
  type ProductionLine,
  type LineCapacityConfig,
  type ProductEquipmentRequirement,
  type CapacityUnit,
} from '@/api/scheduling';

interface ProductOption { id: string; name: string; code?: string; unit?: string }
interface EquipmentOption { id: number; name: string; equipmentCode?: string; status?: string }

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId || '');
const canWrite = computed(() => permissionStore.canWrite('scheduling'));

const t = i18n.global.t;
const UNIT_OPTIONS = ['PIECE', 'KG', 'BATCH', 'PACKAGE'] as const;
const unitLabel = (u: CapacityUnit, packageUnit?: string | null) =>
  u === 'PACKAGE' ? (packageUnit || t('common.lineCapacity.pack'))
    : ({ PIECE: t('common.lineCapacity.piece'), KG: 'kg', BATCH: t('common.lineCapacity.batch') }[u]);
const sourceLabel = (s: string) => s === 'CONVERSATIONAL_BUILD'
  ? t('common.lineCapacity.build') : t('common.lineCapacity.manual');
const displayTime = (value: string) => value.replace('T', ' ').split('.')[0];

const loading = ref(false);
const lines = ref<ProductionLine[]>([]);
const products = ref<ProductOption[]>([]);
const equipmentList = ref<EquipmentOption[]>([]);
const capacityRows = ref<LineCapacityConfig[]>([]);
const requirementRows = ref<ProductEquipmentRequirement[]>([]);

const lineName = (id: string) => lines.value.find(l => l.id === id)?.name || `已删除的产线 (${id})`;
const productName = (id: string | null) =>
  id == null ? t('common.lineCapacity.generic') : products.value.find(p => p.id === id)?.name || id;
const equipmentName = (id: number) => {
  const e = equipmentList.value.find(x => x.id === id);
  return e ? `${e.name}${e.equipmentCode ? ` (${e.equipmentCode})` : ''}` : `#${id}`;
};

async function loadAll() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const [lineRes, capRes, reqRes, productRes, equipmentRes] = await Promise.all([
      getProductionLines(factoryId.value),
      getLineCapacityConfigs(factoryId.value),
      getProductEquipmentRequirements(factoryId.value),
      get<ProductOption[]>(`/${factoryId.value}/product-types/active`),
      get<{ content: EquipmentOption[] }>(`/${factoryId.value}/equipment`, { params: { page: 1, size: 500 } }),
    ]);
    const failed = [lineRes, capRes, reqRes, productRes, equipmentRes].find(r => !r.success);
    if (failed) {
      ElMessage.error(failed.message || '加载失败');
      return;
    }
    lines.value = lineRes.data || [];
    capacityRows.value = capRes.data || [];
    requirementRows.value = reqRes.data || [];
    products.value = productRes.data || [];
    equipmentList.value = equipmentRes.data?.content || [];
  } catch (error) {
    console.error('加载产线产能配置失败:', error);
    ElMessage.error('加载失败，请刷新重试');
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);

// ---------------------------------------------------------------- 新增产线

const lineDialog = ref(false);
const lineForm = ref({ name: '', lineCode: '' });
const savingLine = ref(false);

function openLineDialog() {
  lineForm.value = { name: '', lineCode: '' };
  lineDialog.value = true;
}

async function saveLine() {
  const name = lineForm.value.name.trim();
  if (!name) return;
  savingLine.value = true;
  try {
    const res = await createProductionLine(factoryId.value, { name, lineCode: lineForm.value.lineCode.trim() || undefined } as Partial<ProductionLine>);
    if (!res.success) {
      ElMessage.error(res.message || '新增产线失败');
      return;
    }
    ElMessage.success(`已新增产线「${name}」，接着给它设定每小时产能`);
    lineDialog.value = false;
    await loadAll();
  } finally {
    savingLine.value = false;
  }
}

// ---------------------------------------------------------------- 人数配置

/** 表格里一行字说清这条线配了什么; 没配最少人数 = 插单不比较人数。 */
function staffingSummary(l: ProductionLine): string {
  const parts: string[] = [];
  parts.push(l.standardWorkers != null && l.standardWorkers > 0 ? `插单最少 ${l.standardWorkers} 人` : '插单最少人数未填（不比较）');
  if (l.maxWorkers != null) parts.push(`最多 ${l.maxWorkers} 人`);
  if (l.requiredSkillLevel != null) parts.push(`技能 ${l.requiredSkillLevel} 级`);
  return parts.join(' · ');
}

const staffingDialog = ref(false);
const staffingLine = ref<ProductionLine | null>(null);
const staffingForm = ref<{ minWorkers: number | undefined; maxWorkers: number | undefined; requiredSkillLevel: number | undefined }>({
  minWorkers: undefined,
  maxWorkers: undefined,
  requiredSkillLevel: undefined,
});
const savingStaffing = ref(false);

/** 前端先拦一遍 (后端同样校验): 非负、最少 ≤ 最多、技能 1-5。返回问题说明, 没问题返回空串。 */
const staffingError = computed(() => {
  const { minWorkers: min, maxWorkers: max, requiredSkillLevel: skill } = staffingForm.value;
  if ((min != null && min < 0) || (max != null && max < 0)) return '人数不能是负数';
  if (min != null && max != null && min > max) return `最少人数 ${min} 人不能多于最多人数 ${max} 人`;
  if (skill != null && (skill < 1 || skill > 5)) return '所需技能等级只能是 1 到 5 级';
  return '';
});

function openStaffingDialog(l: ProductionLine) {
  staffingLine.value = l;
  staffingForm.value = {
    minWorkers: l.standardWorkers != null && l.standardWorkers > 0 ? l.standardWorkers : undefined,
    maxWorkers: l.maxWorkers ?? undefined,
    requiredSkillLevel: l.requiredSkillLevel ?? undefined,
  };
  staffingDialog.value = true;
}

/** el-input-number 清空后是 null/undefined; 统一成 null 发给后端 (= 清空 = 不比较)。 */
const orNull = (v: number | null | undefined) => (v == null ? null : v);

async function saveStaffing() {
  const l = staffingLine.value;
  if (!l || staffingError.value) return;
  savingStaffing.value = true;
  try {
    const f = staffingForm.value;
    const res = await setProductionLineStaffing(factoryId.value, l.id, {
      insertMinWorkers: orNull(f.minWorkers),
      maxWorkers: orNull(f.maxWorkers),
      requiredSkillLevel: orNull(f.requiredSkillLevel),
    });
    if (!res.success) {
      ElMessage.error(res.message || '保存失败');
      return;
    }
    ElMessage.success(`已保存「${l.name}」人数配置：${res.data ? staffingSummary(res.data) : ''}`);
    staffingDialog.value = false;
    await loadAll();
  } finally {
    savingStaffing.value = false;
  }
}

// ---------------------------------------------------------------- 设定产能

const effectiveFrom = ref<string | null>(null);
const disablePastDate = (date: Date) => date.getTime() < new Date().setHours(0, 0, 0, 0);
const isPastTime = () => !!effectiveFrom.value && Date.parse(effectiveFrom.value) <= Date.now();
const pastTime = computed(isPastTime);
const capacityDialog = ref(false);
const capacityForm = ref<{ productionLineId: string; productTypeId: string | null; capacityPerHour: number | undefined; capacityUnit: CapacityUnit | ''; packageUnit: string }>({
  productionLineId: '',
  productTypeId: null,
  capacityPerHour: undefined,
  capacityUnit: '',
  packageUnit: '',
});
const savingCapacity = ref(false);

/** 同线同产品已有的在用配置: 保存会替换它, 打开对话框就告诉用户 (防呆 Rule 1)。 */
const existingCapacity = computed(() =>
  capacityRows.value.find(
    r => !r.upcoming && r.productionLineId === capacityForm.value.productionLineId
      && (r.productTypeId ?? null) === (capacityForm.value.productTypeId || null),
  ),
);
const capacityValid = computed(() =>
  !!capacityForm.value.productionLineId
  && !pastTime.value
  && !!capacityForm.value.capacityUnit
  && (capacityForm.value.capacityUnit !== 'PACKAGE' || !!capacityForm.value.packageUnit.trim())
  && (capacityForm.value.capacityPerHour ?? 0) > 0,
);

function openCapacityDialog(row?: LineCapacityConfig) {
  effectiveFrom.value = null;
  capacityForm.value = row
    ? { productionLineId: row.productionLineId, productTypeId: row.productTypeId, capacityPerHour: row.capacityPerHour, capacityUnit: row.capacityUnit, packageUnit: row.packageUnit || '' }
    : { productionLineId: lines.value[0]?.id || '', productTypeId: null, capacityPerHour: undefined, capacityUnit: '', packageUnit: '' };
  capacityDialog.value = true;
}

async function saveCapacity() {
  if (!capacityValid.value) return;
  // A selected time can expire while the dialog stays open.
  if (isPastTime()) {
    ElMessage.error(t('common.lineCapacity.pastTime'));
    return;
  }
  savingCapacity.value = true;
  try {
    const f = capacityForm.value;
    const res = await setLineCapacity(factoryId.value, {
      productionLineId: f.productionLineId,
      productTypeId: f.productTypeId || null,
      effectiveFrom: effectiveFrom.value || undefined,
      capacityPerHour: f.capacityPerHour as number,
      // 本厂单位直接送单位名 (如「袋」); 后端按本厂开关决定收不收, 没开会说去哪里开
      capacityUnit: f.capacityUnit === 'PACKAGE' ? f.packageUnit.trim() : (f.capacityUnit as CapacityUnit),
    });
    if (!res.success) {
      ElMessage.error(res.message || t('common.lineCapacity.failed'));
      return;
    }
    ElMessage.success(t('common.lineCapacity.saved', {
      line: lineName(f.productionLineId), product: productName(f.productTypeId || null),
      rate: `${f.capacityPerHour} ${unitLabel(f.capacityUnit as CapacityUnit, f.packageUnit.trim())}`,
      time: effectiveFrom.value ? displayTime(effectiveFrom.value) : t('common.lineCapacity.current'),
    }));
    capacityDialog.value = false;
    await loadAll();
  } catch (error) {
    handleCatchError(error, t('common.lineCapacity.failed'));
  } finally {
    savingCapacity.value = false;
  }
}

async function removeCapacity(row: LineCapacityConfig) {
  try {
    await ElMessageBox.confirm(
      t('common.lineCapacity.confirm', {
        line: lineName(row.productionLineId), product: productName(row.productTypeId), time: displayTime(row.effectiveFrom),
      }),
      t('common.lineCapacity.remove'),
      { type: 'warning', confirmButtonText: t('common.lineCapacity.remove'), cancelButtonText: t('common.lineCapacity.cancel') },
    );
  } catch {
    return;
  }
  const res = await deleteLineCapacity(factoryId.value, row.id);
  if (!res.success) {
    ElMessage.error(res.message || t('common.lineCapacity.deleteFailed'));
    return;
  }
  ElMessage.success(t('common.lineCapacity.removed'));
  await loadAll();
}

// ---------------------------------------------------------------- 产品所需设备

const equipmentProductId = ref('');
const equipmentSelection = ref<number[]>([]);
const savingEquipment = ref(false);

const currentEquipmentIds = computed(() =>
  requirementRows.value.filter(r => r.productTypeId === equipmentProductId.value).map(r => r.equipmentId),
);
const productsWithEquipment = computed(() => {
  const byProduct = new Map<string, number[]>();
  requirementRows.value.forEach(r => byProduct.set(r.productTypeId, [...(byProduct.get(r.productTypeId) || []), r.equipmentId]));
  return [...byProduct.entries()].map(([productTypeId, ids]) => ({ productTypeId, ids }));
});

function pickEquipmentProduct(id: string) {
  equipmentProductId.value = id;
  equipmentSelection.value = [...currentEquipmentIds.value];
}

const equipmentChanged = computed(() => {
  const a = [...equipmentSelection.value].sort().join(',');
  const b = [...currentEquipmentIds.value].sort().join(',');
  return a !== b;
});

async function saveEquipment() {
  if (!equipmentProductId.value || !equipmentChanged.value) return;
  savingEquipment.value = true;
  try {
    const res = await setProductEquipment(factoryId.value, equipmentProductId.value, equipmentSelection.value);
    if (!res.success) {
      ElMessage.error(res.message || '保存失败');
      return;
    }
    ElMessage.success(`已保存「${productName(equipmentProductId.value)}」所需设备 ${equipmentSelection.value.length} 台`);
    await loadAll();
    equipmentSelection.value = [...currentEquipmentIds.value];
  } finally {
    savingEquipment.value = false;
  }
}
</script>

<template>
  <div class="page-container" v-loading="loading">
    <div class="page-header">
      <h2>产线产能与设备</h2>
      <el-button :icon="Refresh" @click="loadAll">刷新</el-button>
    </div>
    <el-alert type="info" :closable="false" show-icon class="intro">
      紧急插单判断「产能够不够、设备在不在」只看这里的配置。某条线没配、或配的单位和订单不一样（比如订单按件、产线只配了 kg/小时），插单会显示「缺配置」，系统不会自己换算或套默认值。
      每条产线「人数配置」里的插单最少人数，插单时用来和当天排班人数比，不够只提示、不拦；不填就不比较。
    </el-alert>

    <!-- 产线 -->
    <el-card shadow="never" class="section">
      <template #header>
        <div class="card-header">
          <span>产线（{{ lines.length }} 条）</span>
          <el-button v-if="canWrite" type="primary" :icon="Plus" @click="openLineDialog">新增产线</el-button>
        </div>
      </template>
      <el-empty v-if="!lines.length" description="还没有产线。先新增产线，再给它设定每小时产能。" />
      <el-table v-else :data="lines" size="small">
        <el-table-column prop="name" label="产线" min-width="160" />
        <el-table-column prop="lineCode" label="编号" width="140" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="row.status === 'active' ? 'success' : 'warning'" size="small">
              {{ row.status === 'active' ? '运行' : row.status === 'maintenance' ? '检修' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="已配产能" min-width="200">
          <template #default="{ row }">
            <span v-if="!capacityRows.some(c => c.productionLineId === row.id)" class="missing">缺配置</span>
            <span v-else>
              {{ t('common.lineCapacity.current') }} {{ capacityRows.filter(c => c.productionLineId === row.id && !c.upcoming).length }}
              · {{ t('common.lineCapacity.future') }} {{ capacityRows.filter(c => c.productionLineId === row.id && c.upcoming).length }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="人数配置" min-width="260">
          <template #default="{ row }">
            <span class="staffing-summary" :class="{ missing: !(row.standardWorkers > 0) }">{{ staffingSummary(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="canWrite" label="操作" width="110" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openStaffingDialog(row)">人数配置</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 产能 -->
    <el-card shadow="never" class="section">
      <template #header>
        <div class="card-header">
          <span>{{ t('common.lineCapacity.rate') }}</span>
          <el-button v-if="canWrite" type="primary" :icon="Plus" :disabled="!lines.length" @click="openCapacityDialog()">{{ t('common.lineCapacity.title') }}</el-button>
        </div>
      </template>
      <el-empty v-if="!capacityRows.length" :description="t('common.lineCapacity.empty')" />
      <el-table v-else :data="capacityRows" size="small">
        <el-table-column :label="t('common.lineCapacity.line')" min-width="140">
          <template #default="{ row }">{{ lineName(row.productionLineId) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.lineCapacity.product')" min-width="180">
          <template #default="{ row }">{{ productName(row.productTypeId) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.lineCapacity.rate')" width="160">
          <template #default="{ row }">{{ row.capacityPerHour }} {{ unitLabel(row.capacityUnit, row.packageUnit) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.lineCapacity.source')" min-width="120">
          <template #default="{ row }">{{ sourceLabel(row.source) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.lineCapacity.time')" width="175">
          <template #default="{ row }">{{ displayTime(row.effectiveFrom) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.lineCapacity.state')" width="130">
          <template #default="{ row }">
            <el-tag :type="row.upcoming ? 'warning' : 'success'">
              {{ row.upcoming ? t('common.lineCapacity.future') : t('common.lineCapacity.current') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="canWrite" :label="t('common.lineCapacity.actions')" width="165" fixed="right">
          <template #default="{ row }">
            <el-button v-if="!row.upcoming" link type="primary" @click="openCapacityDialog(row)">{{ t('common.lineCapacity.edit') }}</el-button>
            <el-button link type="danger" @click="removeCapacity(row)">{{ t('common.lineCapacity.remove') }}</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 产品所需设备 -->
    <el-card shadow="never" class="section">
      <template #header><span>产品所需设备</span></template>
      <div class="equipment-editor">
        <el-select
          :model-value="equipmentProductId"
          placeholder="选择产品"
          filterable
          style="width: 280px"
          @update:model-value="pickEquipmentProduct"
        >
          <el-option v-for="p in products" :key="p.id" :label="p.name" :value="p.id" />
        </el-select>
        <template v-if="equipmentProductId">
          <el-select
            v-model="equipmentSelection"
            multiple
            filterable
            :disabled="!canWrite"
            placeholder="选择做这个产品必须用到的设备"
            style="flex: 1; min-width: 320px"
          >
            <el-option
              v-for="e in equipmentList"
              :key="e.id"
              :label="equipmentName(e.id)"
              :value="e.id"
            />
          </el-select>
          <el-button
            v-if="canWrite"
            type="primary"
            :loading="savingEquipment"
            :disabled="!equipmentChanged"
            @click="saveEquipment"
          >保存</el-button>
        </template>
      </div>
      <p v-if="equipmentProductId && !equipmentSelection.length" class="hint missing">
        这个产品还没配所需设备，插单的设备会显示「缺配置」。
      </p>
      <el-empty v-if="!productsWithEquipment.length" description="还没有产品配置所需设备。" :image-size="60" />
      <el-table v-else :data="productsWithEquipment" size="small" class="equipment-table">
        <el-table-column label="产品" min-width="180">
          <template #default="{ row }">{{ productName(row.productTypeId) }}</template>
        </el-table-column>
        <el-table-column label="所需设备" min-width="320">
          <template #default="{ row }">{{ row.ids.map(equipmentName).join('、') }}</template>
        </el-table-column>
        <el-table-column v-if="canWrite" label="操作" width="100">
          <template #default="{ row }">
            <el-button link type="primary" @click="pickEquipmentProduct(row.productTypeId)">修改</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 新增产线 -->
    <el-dialog v-model="lineDialog" title="新增产线" width="440px">
      <el-form label-width="80px">
        <el-form-item label="产线名称" required>
          <el-input v-model="lineForm.name" maxlength="100" placeholder="例如：卤制一线" />
        </el-form-item>
        <el-form-item label="编号">
          <el-input v-model="lineForm.lineCode" maxlength="50" placeholder="可不填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="lineDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingLine" :disabled="!lineForm.name.trim()" @click="saveLine">新增</el-button>
      </template>
    </el-dialog>

    <!-- 人数配置 -->
    <el-dialog v-model="staffingDialog" :title="`人数配置 — ${staffingLine?.name ?? ''}`" width="520px">
      <el-alert type="info" :closable="false" show-icon class="staffing-intro">
        <p>这些数用在<strong>紧急插单</strong>：插单时拿「插单最少人数」和这条线当天排班的人数比，<strong>不够只提示，不会拦住</strong>插单。</p>
        <p>插单最少人数不填（或填 0）就不比较人数。最多人数、所需技能等级<strong>现在只保存，插单不用</strong>。</p>
      </el-alert>
      <el-form label-width="110px">
        <el-form-item label="插单最少人数">
          <el-input-number v-model="staffingForm.minWorkers" :min="0" :step="1" :precision="0" controls-position="right" placeholder="不填 = 不比较" />
          <span class="unit-suffix">人（插单时和当天排班人数比）</span>
        </el-form-item>
        <el-form-item label="最多人数（只保存）">
          <el-input-number v-model="staffingForm.maxWorkers" :min="0" :step="1" :precision="0" controls-position="right" placeholder="可不填" />
          <span class="unit-suffix">人</span>
        </el-form-item>
        <el-form-item label="所需技能等级（只保存）">
          <el-select v-model="staffingForm.requiredSkillLevel" clearable placeholder="不要求" style="width: 160px">
            <el-option v-for="n in 5" :key="n" :label="`${n} 级`" :value="n" />
          </el-select>
        </el-form-item>
      </el-form>
      <p v-if="staffingError" class="hint staffing-error">{{ staffingError }}</p>
      <template #footer>
        <el-button @click="staffingDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingStaffing" :disabled="!!staffingError" @click="saveStaffing">保存</el-button>
      </template>
    </el-dialog>

    <!-- 设定产能 -->
    <el-dialog
      v-model="capacityDialog"
      :title="`${t('common.lineCapacity.title')} — ${capacityForm.productionLineId ? lineName(capacityForm.productionLineId) : t('common.lineCapacity.line')}`"
      width="min(600px, 96vw)"
    >
      <el-form label-width="135px">
        <el-form-item :label="t('common.lineCapacity.line')" required>
          <el-select v-model="capacityForm.productionLineId" style="width: 100%">
            <el-option v-for="l in lines" :key="l.id" :label="l.name" :value="l.id" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('common.lineCapacity.product')">
          <el-select v-model="capacityForm.productTypeId" clearable filterable :placeholder="t('common.lineCapacity.generic')" style="width: 100%">
            <el-option v-for="p in products" :key="p.id" :label="p.name" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('common.lineCapacity.unit')" required>
          <el-radio-group v-model="capacityForm.capacityUnit">
            <el-radio-button v-for="u in UNIT_OPTIONS" :key="u" :value="u">{{ unitLabel(u) }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="capacityForm.capacityUnit === 'PACKAGE'" :label="t('common.lineCapacity.pack')" required>
          <el-input v-model="capacityForm.packageUnit" maxlength="20" :placeholder="t('common.lineCapacity.example')" style="width: 200px" />
          <div class="unit-hint">{{ t('common.lineCapacity.hint') }}</div>
        </el-form-item>
        <el-form-item :label="t('common.lineCapacity.rate')" required>
          <el-input-number v-model="capacityForm.capacityPerHour" :min="0.001" :precision="3" :step="10" controls-position="right" />
          <span class="unit-suffix">{{ capacityForm.capacityUnit ? `${unitLabel(capacityForm.capacityUnit, capacityForm.packageUnit.trim())}/${t('common.lineCapacity.hour')}` : t('common.lineCapacity.select') }}</span>
        </el-form-item>
        <el-form-item :label="t('common.lineCapacity.time')" :error="pastTime ? t('common.lineCapacity.pastTime') : ''">
          <el-date-picker v-model="effectiveFrom" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss"
            :disabled-date="disablePastDate"
            :placeholder="t('common.lineCapacity.now')" style="width: 100%" />
        </el-form-item>
      </el-form>
      <el-alert
        v-if="existingCapacity"
        type="warning"
        :closable="false"
        show-icon
        :title="t('common.lineCapacity.until', { rate: `${existingCapacity.capacityPerHour} ${unitLabel(existingCapacity.capacityUnit, existingCapacity.packageUnit)}` })"
      />
      <template #footer>
        <el-button @click="capacityDialog = false">{{ t('common.lineCapacity.cancel') }}</el-button>
        <el-button type="primary" :loading="savingCapacity" :disabled="!capacityValid" @click="saveCapacity">{{ t('common.lineCapacity.save') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page-container { padding: 20px; }
.page-header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; }
.page-header h2 { margin: 0; font-size: 20px; }
.intro { margin-bottom: 16px; }
.section { margin-bottom: 16px; }
.card-header { display: flex; align-items: center; justify-content: space-between; }
.missing { color: var(--el-color-warning); }
.equipment-editor { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; margin-bottom: 8px; }
.equipment-table { margin-top: 12px; }
.hint { margin: 4px 0 0; font-size: 13px; }
.unit-suffix { margin-left: 8px; color: var(--el-text-color-secondary); }
.staffing-intro { margin-bottom: 16px; }
.staffing-intro p { margin: 0; line-height: 1.6; }
.staffing-error { color: var(--el-color-danger); }
.unit-hint { width: 100%; font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.5; }
</style>
