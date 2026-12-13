<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * S3-16 锅次面板 (生产批次详情): 本批次每一锅的下锅/出锅、出锅量、工艺参数、用料与去向,
 * 投入/产出分摊进度, 以及录入 / 更正 / 确认 / 作废。
 *
 * 锅次时间是设备/锅次事件, 与人工工时分开 (人工工时在报工里); 摄像候选时间只算候选, 主管确认后才算时长。
 */
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { handleCatchError } from '@/utils/errorToast';
import { formatDateTime } from '@/utils/dateFormat';
import {
  confirmPot, correctPot, isPotPending, listBatchPots, recordPot, voidPot, TIME_SOURCE_LABEL,
  type BatchPotsView, type PotAllocationLine, type PotLink, type PotTimeSource, type PotView,
} from '@/api/productionPot';

const props = defineProps<{
  factoryId: string;
  productionBatchId: number;
  batchNumber: string;
  canWrite: boolean;
}>();

const view = ref<BatchPotsView | null>(null);
const loading = ref(false);
const loadError = ref('');

async function load() {
  if (!props.factoryId || !props.productionBatchId) return;
  loading.value = true;
  loadError.value = '';
  try {
    const res = await listBatchPots(props.factoryId, props.productionBatchId);
    view.value = res.success ? res.data : null;
    if (!res.success) loadError.value = res.message || t('production.pot_productionpotspanel.text_4cbc62f5d5cd');
  } catch (e) {
    view.value = null;
    loadError.value = t('production.pot_productionpotspanel.text_4cbc62f5d5cd');
    handleCatchError(e, t('production.pot_productionpotspanel.text_4cbc62f5d5cd'));
  } finally {
    loading.value = false;
  }
}
watch(() => [props.factoryId, props.productionBatchId], load, { immediate: true });

const pots = computed(() => view.value?.pots ?? []);
const activePots = computed(() => pots.value.filter(p => p.status !== 'VOIDED'));

function nodeLabel(l: { batchNumber: string | null; nodeId: string }) {
  return l.batchNumber || l.nodeId;
}
function qty(v: number | null | undefined, unit?: string | null) {
  return v == null ? '-' : `${Number(v)}${unit ? ' ' + unit : ''}`;
}
function params(p: PotView) {
  if (p.processRedacted) return t('production.pot_productionpotspanel.text_cfdab2c1aea9');
  const entries = Object.entries(p.processParams || {});
  return entries.length ? entries.map(([k, v]) => `${PARAM_LABEL[k] ?? k} ${v}`).join('，') : '-';
}
const PARAM_LABEL: Record<string, string> = { get temperatureC() { return t('production.pot_productionpotspanel.text_c33b75f3aac6'); }, get durationMin() { return t('production.pot_productionpotspanel.text_2af432752cee'); }, get pressureKpa() { return t('production.pot_productionpotspanel.text_55a3f63549f0'); } };

/** 某节点还能分到锅上的量 (Rule 1: 先显示边界)。 */
function remaining(line: PotAllocationLine, excludePot?: PotView, side?: 'in' | 'out'): number | null {
  if (line.batchQuantity == null) return null;
  let own = 0;
  if (excludePot) {
    const list = side === 'out' ? excludePot.outputs : excludePot.inputs;
    own = list.filter(l => l.nodeId === line.nodeId).reduce((s, l) => s + Number(l.quantity), 0);
  }
  return Math.max(0, Number(line.batchQuantity) - Number(line.allocatedQuantity) + own);
}

// ==================== 录入 / 更正 ====================
interface LinkDraft { nodeType: string; nodeId: string; label: string; unit: string | null; max: number | null; quantity: number | null }
interface PotForm {
  potNumber: number | null; equipmentLabel: string; startedAt: string | null; endedAt: string | null;
  timeSource: PotTimeSource; outputQuantity: number | null; outputUnit: string;
  temperatureC: number | null; durationMin: number | null; remark: string;
  inputs: LinkDraft[]; outputs: LinkDraft[];
}
const dialogVisible = ref(false);
const editing = ref<PotView | null>(null);
const saving = ref(false);
const form = ref<PotForm>(emptyForm());
const REASONS = [
  { value: '录入笔误', get label() { return t('production.pot_productionpotspanel.text_dd5d26517bfc'); } },
  { value: '复秤更正', get label() { return t('production.pot_productionpotspanel.text_7e73926c6750'); } },
  { value: '补录用料/去向', get label() { return t('production.pot_productionpotspanel.text_6c443a032806'); } },
  { value: '时间核对后更正', get label() { return t('production.pot_productionpotspanel.text_b2655c855b75'); } },
  { value: '其他', get label() { return t('production.pot_productionpotspanel.text_d2909f1647e7'); } },
];
const reasonPick = ref('');
const reasonOther = ref('');
const reasonText = computed(() => (reasonPick.value === '其他' ? reasonOther.value.trim() : reasonPick.value));

function emptyForm(): PotForm {
  return { potNumber: null, equipmentLabel: '', startedAt: null, endedAt: null, timeSource: 'MANUAL',
    outputQuantity: null, outputUnit: '', temperatureC: null, durationMin: null, remark: '', inputs: [], outputs: [] };
}
function drafts(lines: PotAllocationLine[], pot: PotView | null, side: 'in' | 'out'): LinkDraft[] {
  return lines.map(l => {
    const mine = pot ? (side === 'in' ? pot.inputs : pot.outputs).find(x => x.nodeId === l.nodeId) : undefined;
    return { nodeType: l.nodeType, nodeId: l.nodeId, label: nodeLabel(l), unit: l.unit,
      max: remaining(l, pot ?? undefined, side), quantity: mine ? Number(mine.quantity) : null };
  });
}
function openCreate() {
  editing.value = null;
  const next = activePots.value.reduce((m, p) => Math.max(m, p.potNumber), 0) + 1;
  form.value = { ...emptyForm(), potNumber: next,
    inputs: drafts(view.value?.inputAllocation ?? [], null, 'in'),
    outputs: drafts(view.value?.outputAllocation ?? [], null, 'out') };
  dialogVisible.value = true;
}
function openEdit(p: PotView) {
  editing.value = p;
  reasonPick.value = '';
  reasonOther.value = '';
  form.value = {
    potNumber: p.potNumber, equipmentLabel: p.equipmentLabel ?? '', startedAt: p.startedAt, endedAt: p.endedAt,
    timeSource: p.timeSource, outputQuantity: p.outputQuantity == null ? null : Number(p.outputQuantity),
    outputUnit: p.outputUnit ?? '',
    temperatureC: typeof p.processParams?.temperatureC === 'number' ? (p.processParams.temperatureC as number) : null,
    durationMin: typeof p.processParams?.durationMin === 'number' ? (p.processParams.durationMin as number) : null,
    remark: p.remark ?? '',
    inputs: drafts(view.value?.inputAllocation ?? [], p, 'in'),
    outputs: drafts(view.value?.outputAllocation ?? [], p, 'out'),
  };
  dialogVisible.value = true;
}
const overLimit = computed(() => [...form.value.inputs, ...form.value.outputs]
  .some(d => d.quantity != null && d.max != null && d.quantity > d.max));
const timeInvalid = computed(() => Boolean(form.value.startedAt && form.value.endedAt
  && new Date(form.value.endedAt) < new Date(form.value.startedAt)));
const canSubmit = computed(() => Boolean(form.value.potNumber && form.value.potNumber > 0)
  && !overLimit.value && !timeInvalid.value && (!editing.value || Boolean(reasonText.value)));

function links(list: LinkDraft[]): PotLink[] {
  return list.filter(d => d.quantity != null && d.quantity > 0)
    .map(d => ({ nodeType: d.nodeType as PotLink['nodeType'], nodeId: d.nodeId, quantity: Number(d.quantity), unit: d.unit }));
}
function processParams(): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  if (form.value.temperatureC != null) out.temperatureC = form.value.temperatureC;
  if (form.value.durationMin != null) out.durationMin = form.value.durationMin;
  return out;
}
async function submit() {
  if (!canSubmit.value) return;
  saving.value = true;
  try {
    const f = form.value;
    if (editing.value) {
      await correctPot(props.factoryId, editing.value.id, {
        potNumber: f.potNumber ?? undefined, equipmentLabel: f.equipmentLabel, startedAt: f.startedAt, endedAt: f.endedAt,
        timeSource: f.timeSource, outputQuantity: f.outputQuantity, outputUnit: f.outputUnit,
        // 工艺保密时看不到原值: 不回传 (否则空值会把看不见的工艺参数 / 备注覆盖掉)
        remark: editing.value.processRedacted ? undefined : f.remark,
        processParams: editing.value.processRedacted ? undefined : processParams(),
        inputs: links(f.inputs), outputs: links(f.outputs), reason: reasonText.value,
      });
      ElMessage.success(t('production.pot_productionpotspanel.text_eeb130cac3aa', [f.potNumber]));
    } else {
      await recordPot(props.factoryId, {
        productionBatchId: props.productionBatchId, potNumber: f.potNumber!, equipmentLabel: f.equipmentLabel || null,
        startedAt: f.startedAt, endedAt: f.endedAt, timeSource: f.timeSource, outputQuantity: f.outputQuantity,
        outputUnit: f.outputUnit || null, processParams: processParams(), inputs: links(f.inputs),
        outputs: links(f.outputs), remark: f.remark || null,
      });
      ElMessage.success(t('production.pot_productionpotspanel.text_97c02ded5360', [f.potNumber]));
    }
    dialogVisible.value = false;
    await load();
  } catch (e) {
    handleCatchError(e, editing.value ? t('production.pot_productionpotspanel.text_3c592a04503a') : t('production.pot_productionpotspanel.text_4dd68ce1c665'));
  } finally {
    saving.value = false;
  }
}

// ==================== 确认 / 作废 ====================
const actionVisible = ref(false);
const actionKind = ref<'confirm' | 'void'>('confirm');
const actionPot = ref<PotView | null>(null);
const actionStarted = ref<string | null>(null);
const actionEnded = ref<string | null>(null);
const VOID_REASONS = [
  { value: '录错批次', get label() { return t('production.pot_productionpotspanel.text_c7a00c108749'); } },
  { value: '重复录入', get label() { return t('production.pot_productionpotspanel.text_c76b645eafa9'); } },
  { value: '这一锅没有实际生产', get label() { return t('production.pot_productionpotspanel.text_17f5d58a6c59'); } },
  { value: '其他', get label() { return t('production.pot_productionpotspanel.text_d2909f1647e7'); } },
];
const CONFIRM_REASONS = [
  { value: '已核对监控与锅边记录', get label() { return t('production.pot_productionpotspanel.text_23f7a52ca97d'); } },
  { value: '已核对设备记录', get label() { return t('production.pot_productionpotspanel.text_af5c2ac86836'); } },
  { value: '操作员当面确认', get label() { return t('production.pot_productionpotspanel.text_cd886c8a8137'); } },
  { value: '其他', get label() { return t('production.pot_productionpotspanel.text_d2909f1647e7'); } },
];
function openAction(kind: 'confirm' | 'void', p: PotView) {
  actionKind.value = kind;
  actionPot.value = p;
  actionStarted.value = p.startedAt;
  actionEnded.value = p.endedAt;
  reasonPick.value = '';
  reasonOther.value = '';
  actionVisible.value = true;
}
const confirmTimesMissing = computed(() => actionKind.value === 'confirm' && !(actionStarted.value && actionEnded.value)
  && actionPot.value?.bindingStatus !== 'PENDING_CONFIRMATION');
async function submitAction() {
  if (!actionPot.value || !reasonText.value || confirmTimesMissing.value) return;
  saving.value = true;
  try {
    if (actionKind.value === 'void') {
      await voidPot(props.factoryId, actionPot.value.id, reasonText.value);
      ElMessage.success(t('production.pot_productionpotspanel.text_90b107c1925a', [actionPot.value.potNumber]));
    } else {
      await confirmPot(props.factoryId, actionPot.value.id,
        { startedAt: actionStarted.value, endedAt: actionEnded.value, reason: reasonText.value });
      ElMessage.success(t('production.pot_productionpotspanel.text_4d9d2813ac49', [actionPot.value.potNumber]));
    }
    actionVisible.value = false;
    await load();
  } catch (e) {
    handleCatchError(e, actionKind.value === 'void' ? t('production.pot_productionpotspanel.text_34e66aee8f29') : t('production.pot_productionpotspanel.text_c33f6fccc13f'));
  } finally {
    saving.value = false;
  }
}

defineExpose({ reload: load });
</script>

<template>
  <el-card shadow="never" class="detail-card" data-testid="production-pots-panel">
    <template #header>
      <div class="pot-header">
        <span class="section-title">{{ t('production.pot_productionpotspanel.text_a472fb36f8fd') }}</span>
        <span v-if="view" class="pot-sub">
          {{ t('production.pot_productionpotspanel.text_76e547a8fa54') }} {{ view.potCount }} {{ t('production.pot_productionpotspanel.text_9599983cb948') }}<template v-if="view.pendingCount > 0">，<el-tag type="warning" size="small">{{ view.pendingCount }} {{ t('production.pot_productionpotspanel.text_819cdf17810b') }}</el-tag></template>
        </span>
        <el-button v-if="canWrite && view" type="primary" size="small" data-testid="pot-add" @click="openCreate">{{ t('production.pot_productionpotspanel.text_257a35181fc3') }}</el-button>
      </div>
    </template>

    <el-alert v-if="loadError" type="error" :title="loadError" :closable="false" show-icon />
    <div v-else-if="loading" class="pot-empty">{{ t('production.pot_productionpotspanel.text_4927a53bcc88') }}</div>
    <template v-else-if="view">
      <p class="pot-note">{{ t('production.pot_productionpotspanel.text_2caf34c126e0') }}</p>
      <el-empty v-if="pots.length === 0" :description="t('production.pot_productionpotspanel.text_008125e9a145')" :image-size="60">
        <el-button v-if="canWrite" type="primary" size="small" @click="openCreate">{{ t('production.pot_productionpotspanel.text_9a9eeb30f186') }}</el-button>
      </el-empty>
      <el-table v-else :data="pots" size="small" border data-testid="pot-table" row-key="id">
        <el-table-column type="expand">
          <template #default="{ row }">
            <div class="pot-expand">
              <div><b>{{ t('production.pot_productionpotspanel.text_278af6973a0f') }}</b>
                <span v-if="row.inputs.length === 0" class="pot-warn">{{ t('production.pot_productionpotspanel.text_0b56e99c8d6f') }}</span>
                <span v-for="i in row.inputs" :key="i.nodeId" class="pot-chip">{{ nodeLabel(i) }} {{ qty(i.quantity, i.unit) }}</span>
              </div>
              <div><b>{{ t('production.pot_productionpotspanel.text_e787a1381776') }}</b>
                <span v-if="row.outputs.length === 0" class="pot-warn">{{ t('production.pot_productionpotspanel.text_0e340100dce9') }}</span>
                <span v-for="o in row.outputs" :key="o.nodeId" class="pot-chip">{{ nodeLabel(o) }} {{ qty(o.quantity, o.unit) }}</span>
              </div>
              <div v-if="row.corrections.length > 0" data-testid="pot-corrections">
                <b>{{ t('production.pot_productionpotspanel.text_5936e82281c3') }}</b>
                <div v-for="(c, i) in row.corrections" :key="i" class="pot-correction">
                  {{ formatDateTime(c.correctedAt) }} {{ c.correctedByName || '' }}
                  {{ c.action === 'VOID' ? t('production.pot_productionpotspanel.text_d1a61d663759') : c.action === 'CONFIRM' ? t('production.pot_productionpotspanel.text_36f33adaf094') : t('production.pot_productionpotspanel.text_8cabf4496b96') }}
                  {{ c.fieldName }}：{{ c.oldValue ?? t('production.pot_productionpotspanel.text_2f8267a89ad5') }} → {{ c.newValue ?? t('production.pot_productionpotspanel.text_2f8267a89ad5') }}（{{ c.reason }}）
                </div>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_7d1d8cf59223')" width="70">
          <template #default="{ row }">{{ t('production.pot_productionpotspanel.text_af50a0fe2a50') }} {{ row.potNumber }} {{ t('production.pot_productionpotspanel.text_9599983cb948') }}</template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_25bb27ffc362')" min-width="120">
          <template #default="{ row }">{{ row.processName || row.processCode || '-' }}<br><span class="pot-sub">{{ row.equipmentLabel || '' }}</span></template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_886b55838581')" min-width="130">
          <template #default="{ row }">{{ row.startedAt ? formatDateTime(row.startedAt) : t('production.pot_productionpotspanel.text_4d8c1c5b4283') }}</template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_cffa18fb3be1')" min-width="130">
          <template #default="{ row }">{{ row.endedAt ? formatDateTime(row.endedAt) : t('production.pot_productionpotspanel.text_4d8c1c5b4283') }}</template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_0445c134c2e1')" width="110">
          <template #default="{ row }">
            <span v-if="row.durationMinutes != null">{{ row.durationMinutes }} {{ t('production.pot_productionpotspanel.text_bd957bc497aa') }}</span>
            <el-tag v-else type="warning" size="small">{{ t('production.pot_productionpotspanel.text_a8b0bd9c65f7') }}</el-tag>
            <div class="pot-sub">{{ TIME_SOURCE_LABEL[row.timeSource as PotTimeSource] }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_09819e0e4fe9')" width="100">
          <template #default="{ row }">{{ qty(row.outputQuantity, row.outputUnit) }}</template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_c2820db852fd')" min-width="130">
          <template #default="{ row }">{{ params(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('production.pot_productionpotspanel.text_6320b4a8722a')" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.status === 'VOIDED'" type="info" size="small">{{ t('production.pot_productionpotspanel.text_59d5d9ae7440') }}</el-tag>
            <el-tag v-else-if="row.bindingStatus === 'PENDING_CONFIRMATION'" type="warning" size="small">{{ t('production.pot_productionpotspanel.text_243dead6bd3a') }}</el-tag>
            <el-tag v-else-if="isPotPending(row)" type="warning" size="small">{{ t('production.pot_productionpotspanel.text_26fa989f4d43') }}</el-tag>
            <el-tag v-else type="success" size="small">{{ t('production.pot_productionpotspanel.text_d56a511f498f') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="canWrite" :label="t('production.pot_productionpotspanel.text_ed31fbb483ee')" width="170" fixed="right">
          <template #default="{ row }">
            <template v-if="row.status !== 'VOIDED'">
              <el-button link type="primary" size="small" @click="openEdit(row)">{{ t('production.pot_productionpotspanel.text_8cabf4496b96') }}</el-button>
              <el-button v-if="isPotPending(row)" link type="warning" size="small" @click="openAction('confirm', row)">{{ t('production.pot_productionpotspanel.text_36f33adaf094') }}</el-button>
              <el-button link type="danger" size="small" @click="openAction('void', row)">{{ t('production.pot_productionpotspanel.text_d1a61d663759') }}</el-button>
            </template>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="pots.length > 0" class="pot-alloc" data-testid="pot-allocation">
        <div v-for="line in view.inputAllocation" :key="'in' + line.nodeId">
          {{ t('production.pot_productionpotspanel.text_c88ec5182114') }} {{ nodeLabel(line) }}{{ t('production.pot_productionpotspanel.text_5cf515b96a90') }} {{ qty(line.allocatedQuantity, line.unit) }} {{ t('production.pot_productionpotspanel.text_94283acadded') }} {{ qty(line.batchQuantity, line.unit) }}
          <el-tag :type="line.complete ? 'success' : 'warning'" size="small">{{ line.complete ? t('production.pot_productionpotspanel.text_650a645e4630') : t('production.pot_productionpotspanel.text_23c69be1b23b') }}</el-tag>
        </div>
        <div v-for="line in view.outputAllocation" :key="'out' + line.nodeId">
          {{ t('production.pot_productionpotspanel.text_4c97f9db086d') }} {{ nodeLabel(line) }}{{ t('production.pot_productionpotspanel.text_5cf515b96a90') }} {{ qty(line.allocatedQuantity, line.unit) }} {{ t('production.pot_productionpotspanel.text_94283acadded') }} {{ qty(line.batchQuantity, line.unit) }}
        </div>
      </div>
    </template>

    <!-- 录入 / 更正 -->
    <el-dialog v-model="dialogVisible" :title="t('production.pot_productionpotspanel.text_91ef7e6f8251', [editing ? t('production.pot_productionpotspanel.text_8cabf4496b96') : t('production.pot_productionpotspanel.text_a91c385f08cf'), form.potNumber ?? '?', batchNumber])" width="640px" append-to-body>
      <el-form label-width="96px" size="small">
        <el-form-item :label="t('production.pot_productionpotspanel.text_7d1d8cf59223')" required>
          <el-input-number v-model="form.potNumber" :min="1" :step="1" step-strictly />
        </el-form-item>
        <el-form-item :label="t('production.pot_productionpotspanel.text_23d16aeccce8')"><el-input v-model="form.equipmentLabel" :placeholder="t('production.pot_productionpotspanel.text_2278cad8f02b')" /></el-form-item>
        <el-form-item :label="t('production.pot_productionpotspanel.text_29a2299506bf')">
          <el-radio-group v-model="form.timeSource">
            <el-radio-button value="MANUAL">{{ t('production.pot_productionpotspanel.text_ca65a275aa91') }}</el-radio-button>
            <el-radio-button value="DEVICE">{{ t('production.pot_productionpotspanel.text_e1506406a5bd') }}</el-radio-button>
            <el-radio-button value="CAMERA_CANDIDATE">{{ t('production.pot_productionpotspanel.text_97ad47cb34dd') }}</el-radio-button>
            <el-radio-button value="UNKNOWN">{{ t('production.pot_productionpotspanel.text_4d8c1c5b4283') }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <template v-if="form.timeSource !== 'UNKNOWN'">
          <el-form-item :label="t('production.pot_productionpotspanel.text_19dd702aa134')"><el-date-picker v-model="form.startedAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" /></el-form-item>
          <el-form-item :label="t('production.pot_productionpotspanel.text_8f890d8c1a11')" :error="timeInvalid ? t('production.pot_productionpotspanel.text_af1e5ee8ae9c') : ''">
            <el-date-picker v-model="form.endedAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" />
          </el-form-item>
        </template>
        <p v-if="form.timeSource === 'CAMERA_CANDIDATE'" class="pot-note">{{ t('production.pot_productionpotspanel.text_b09329d3b43c') }}</p>
        <el-form-item :label="t('production.pot_productionpotspanel.text_09819e0e4fe9')">
          <el-input-number v-model="form.outputQuantity" :min="0" :precision="3" :controls="false" />
          <el-input v-model="form.outputUnit" :placeholder="t('production.pot_productionpotspanel.text_80b19d68b149')" style="width: 80px; margin-left: 8px" />
        </el-form-item>
        <template v-if="!editing?.processRedacted">
          <el-form-item :label="t('production.pot_productionpotspanel.text_470db6b55c28')"><el-input-number v-model="form.temperatureC" :controls="false" /></el-form-item>
          <el-form-item :label="t('production.pot_productionpotspanel.text_833a5bb587f2')"><el-input-number v-model="form.durationMin" :min="0" :controls="false" /></el-form-item>
        </template>
        <p v-else class="pot-note">{{ t('production.pot_productionpotspanel.text_c09e43d2dfcf') }}</p>
        <el-form-item :label="t('production.pot_productionpotspanel.text_8e58371b2915')">
          <div class="pot-links">
            <p v-if="form.inputs.length === 0" class="pot-sub">{{ t('production.pot_productionpotspanel.text_38ea6c4bb1e0') }}</p>
            <div v-for="d in form.inputs" :key="d.nodeId" class="pot-link-row">
              <span class="pot-link-label">{{ d.label }}</span>
              <el-input-number v-model="d.quantity" :min="0" :max="d.max ?? undefined" :precision="3" :controls="false" />
              <span class="pot-sub">{{ d.unit || '' }}{{ t('production.pot_productionpotspanel.text_1d387db6055d') }} {{ d.max == null ? t('production.pot_productionpotspanel.text_26c46fdd5e44') : d.max }}</span>
            </div>
            <p class="pot-sub">{{ t('production.pot_productionpotspanel.text_1d5d88f65c65') }}</p>
          </div>
        </el-form-item>
        <el-form-item :label="t('production.pot_productionpotspanel.text_0042793f35c0')">
          <div class="pot-links">
            <p v-if="form.outputs.length === 0" class="pot-sub">{{ t('production.pot_productionpotspanel.text_2295bd333c14') }}</p>
            <div v-for="d in form.outputs" :key="d.nodeId" class="pot-link-row">
              <span class="pot-link-label">{{ d.label }}</span>
              <el-input-number v-model="d.quantity" :min="0" :max="d.max ?? undefined" :precision="3" :controls="false" />
              <span class="pot-sub">{{ d.unit || '' }}{{ t('production.pot_productionpotspanel.text_1d387db6055d') }} {{ d.max == null ? t('production.pot_productionpotspanel.text_26c46fdd5e44') : d.max }}</span>
            </div>
          </div>
        </el-form-item>
        <el-form-item v-if="!editing?.processRedacted" :label="t('production.pot_productionpotspanel.text_daede9881787')"><el-input v-model="form.remark" /></el-form-item>
        <el-form-item v-if="editing" :label="t('production.pot_productionpotspanel.text_e1a5e211ea1c')" required>
          <el-select v-model="reasonPick" :placeholder="t('production.pot_productionpotspanel.text_da590a8fe3ce')" style="width: 200px">
            <el-option v-for="r in REASONS" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
          <el-input v-if="reasonPick === '其他'" v-model="reasonOther" :placeholder="t('production.pot_productionpotspanel.text_ac21602dca15')" style="margin-top: 6px" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('production.pot_productionpotspanel.text_2cd0f3be8738') }}</el-button>
        <el-button type="primary" :disabled="!canSubmit" :loading="saving" data-testid="pot-submit" @click="submit">{{ t('production.pot_productionpotspanel.text_a3030bf8f16d') }}</el-button>
      </template>
    </el-dialog>

    <!-- 确认 / 作废 -->
    <el-dialog v-model="actionVisible" :title="t('production.pot_productionpotspanel.text_91ef7e6f8251', [actionKind === 'void' ? t('production.pot_productionpotspanel.text_d1a61d663759') : t('production.pot_productionpotspanel.text_36f33adaf094'), actionPot?.potNumber ?? '', batchNumber])" width="480px" append-to-body>
      <el-form label-width="90px" size="small">
        <template v-if="actionKind === 'confirm'">
          <el-form-item :label="t('production.pot_productionpotspanel.text_19dd702aa134')"><el-date-picker v-model="actionStarted" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" /></el-form-item>
          <el-form-item :label="t('production.pot_productionpotspanel.text_8f890d8c1a11')"><el-date-picker v-model="actionEnded" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" /></el-form-item>
          <p v-if="confirmTimesMissing" class="pot-warn">{{ t('production.pot_productionpotspanel.text_54ba12b66a3c') }}</p>
        </template>
        <p v-else class="pot-note">{{ t('production.pot_productionpotspanel.text_f615f7185282') }}</p>
        <el-form-item :label="t('production.pot_productionpotspanel.text_f029d9cb4a76')" required>
          <el-select v-model="reasonPick" :placeholder="t('production.pot_productionpotspanel.text_da590a8fe3ce')" style="width: 220px">
            <el-option v-for="r in (actionKind === 'void' ? VOID_REASONS : CONFIRM_REASONS)" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
          <el-input v-if="reasonPick === '其他'" v-model="reasonOther" :placeholder="t('production.pot_productionpotspanel.text_ac21602dca15')" style="margin-top: 6px" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="actionVisible = false">{{ t('production.pot_productionpotspanel.text_2cd0f3be8738') }}</el-button>
        <el-button :type="actionKind === 'void' ? 'danger' : 'primary'" :disabled="!reasonText || confirmTimesMissing" :loading="saving" @click="submitAction">
          {{ actionKind === 'void' ? t('production.pot_productionpotspanel.text_d1a61d663759') : t('production.pot_productionpotspanel.text_36f33adaf094') }}
        </el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<style scoped>
.pot-header { display: flex; align-items: center; gap: 12px; }
.pot-header .el-button { margin-left: auto; }
.pot-sub { color: var(--el-text-color-secondary); font-size: 12px; }
.pot-note { color: var(--el-text-color-secondary); font-size: 12px; margin: 0 0 8px; }
.pot-warn { color: var(--el-color-warning); }
.pot-chip { display: inline-block; margin-right: 12px; }
.pot-expand { padding: 4px 16px; line-height: 1.9; }
.pot-correction { font-size: 12px; color: var(--el-text-color-regular); }
.pot-alloc { margin-top: 10px; font-size: 13px; line-height: 2; }
.pot-links { width: 100%; }
.pot-link-row { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; flex-wrap: wrap; }
.pot-link-label { min-width: 140px; }
</style>
