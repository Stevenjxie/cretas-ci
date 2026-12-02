<script setup lang="ts">
import { CompatAlert, CompatButton, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatRadio, CompatRadioGroup, CompatTabPane, CompatTable, CompatTableColumn, CompatTabs, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
/**
 * 质检放行 (缺口 11, owner 2026-10-25)。
 *
 * 「需检」产品 (产品管理里开关) 的生产产出、以及 CCP 偏离批次, 一律先进入「待检」:
 *   - 半成品待检 → 下道工序不能领用
 *   - 成品待检   → 不能分配批次、不能发货
 * 质检员在这里逐批「放行」或「不合格」, 必须写检验结论; 系统记录放行人和放行时间。
 *
 * 防呆:
 *   - Rule 1 事前告知: 每行写清楚「待检会挡住什么」; 有未处理 CCP 偏离的批次, 「放行」直接禁用并说明去哪处理
 *   - Rule 3 必填结论: 结论为空时提交按钮禁用, 按钮旁写明原因
 *   - 错误: 后端 409/400 由请求拦截器弹出常驻提示 (后端原话 + 下一步)
 */
import { computed, onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';

import { Refresh } from '@element-plus/icons-vue';
import { useAuthStore } from '@/store/modules/auth';
import { handleCatchError } from '@/utils/errorToast';
import {
  decideQcRelease,
  listQcPending,
  listQcReleaseRecords,
  QC_RELEASE_TARGET_LABELS,
  type QcPendingItem,
  type QcReleaseDecision,
  type QcReleaseRecord,
} from '@/api/qcRelease';
import ProcessTimeoutEventsTab from './ProcessTimeoutEventsTab.vue';

const authStore = useAuthStore();
const router = useRouter();
const factoryId = computed(() => authStore.factoryId || '');

const activeTab = ref<'pending' | 'records' | 'timeout'>('pending');
const timeoutTabRef = ref<InstanceType<typeof ProcessTimeoutEventsTab> | null>(null);
const timeoutCount = ref(0);
const loading = ref(false);
const loadError = ref<string | null>(null);
const pending = ref<QcPendingItem[]>([]);
const records = ref<QcReleaseRecord[]>([]);
const recordsLoading = ref(false);

const dialogVisible = ref(false);
const submitting = ref(false);
const current = ref<QcPendingItem | null>(null);
const decision = ref<QcReleaseDecision>('RELEASED');
const conclusion = ref('');

function blockedWhat(item: QcPendingItem): string {
  if (item.targetType === 'FINISHED_GOODS') return '不能分配、不能发货';
  if (item.targetType === 'RAW_MATERIAL_BATCH') return '原料不能领用投产';
  return '下道工序不能领用';
}

/** 放行之后这批能做什么 (对话框提示和成功提示共用) */
function afterRelease(item: QcPendingItem): string {
  if (item.targetType === 'FINISHED_GOODS') return '分配发货';
  if (item.targetType === 'RAW_MATERIAL_BATCH') return '领用投产';
  return '被下道领用';
}

function tagType(item: QcPendingItem): 'success' | 'warning' | 'info' {
  if (item.targetType === 'FINISHED_GOODS') return 'success';
  if (item.targetType === 'RAW_MATERIAL_BATCH') return 'warning';
  return 'info';
}

function qty(item: { quantity: number | null; unit: string | null }): string {
  return item.quantity == null ? '—' : `${Number(item.quantity)} ${item.unit ?? ''}`;
}

async function loadPending() {
  if (!factoryId.value) return;
  loading.value = true;
  loadError.value = null;
  try {
    const res = await listQcPending(factoryId.value);
    pending.value = res.success && Array.isArray(res.data) ? res.data : [];
    if (!res.success) loadError.value = res.message || '待检清单加载失败';
  } catch (e) {
    loadError.value = '待检清单加载失败，请点「刷新」重试';
    handleCatchError(e, '待检清单加载失败');
  } finally {
    loading.value = false;
  }
}

async function loadRecords() {
  if (!factoryId.value) return;
  recordsLoading.value = true;
  try {
    const res = await listQcReleaseRecords(factoryId.value);
    records.value = res.success && Array.isArray(res.data) ? res.data : [];
  } catch (e) {
    handleCatchError(e, '放行记录加载失败');
  } finally {
    recordsLoading.value = false;
  }
}

function openDecision(item: QcPendingItem) {
  current.value = item;
  decision.value = item.openDeviationCount > 0 ? 'REJECTED' : 'RELEASED';
  conclusion.value = '';
  dialogVisible.value = true;
}

// 防呆 Rule 3: 常用结论一点即填 (仍可补充文字), 不逼质检员每次手打
const RELEASE_PRESETS = ['感官检验合格', '理化指标合格', '微生物检验合格', '中心温度复测合格'];
const REJECT_PRESETS = ['感官异常（异味/变色）', '理化指标超标', '微生物超标', '发现异物', 'CCP 偏离未能纠正'];
const conclusionPresets = computed(() => (decision.value === 'RELEASED' ? RELEASE_PRESETS : REJECT_PRESETS));
function applyPreset(text: string) {
  const cur = conclusion.value.trim();
  if (cur.includes(text)) return;
  conclusion.value = cur ? `${cur}；${text}` : text;
}

const releaseBlocked = computed(() => (current.value?.openDeviationCount ?? 0) > 0);

const submitDisabledReason = computed(() => {
  if (!current.value) return '未选择批次';
  if (decision.value === 'RELEASED' && releaseBlocked.value) {
    return `还有 ${current.value.openDeviationCount} 条未处理的 CCP 偏离，不能放行`;
  }
  if (!conclusion.value.trim()) return '请填写检验结论';
  return null;
});

async function submitDecision() {
  if (!current.value || submitDisabledReason.value) return;
  submitting.value = true;
  try {
    const res = await decideQcRelease(factoryId.value, {
      targetType: current.value.targetType,
      targetId: current.value.targetId,
      decision: decision.value,
      conclusion: conclusion.value.trim(),
    });
    if (res.success) {
      ElMessage.success(decision.value === 'RELEASED'
        ? `已放行 ${current.value.batchNumber ?? ''}，现在可以${afterRelease(current.value)}`
        : `已判定不合格 ${current.value.batchNumber ?? ''}`);
      dialogVisible.value = false;
      await Promise.all([loadPending(), loadRecords()]);
    }
  } catch (e) {
    // 拦截器已弹常驻提示 (后端原话 + 下一步); 对话框保持打开, 让质检员看着提示改
    handleCatchError(e, '提交失败，请重试');
    await loadPending();
  } finally {
    submitting.value = false;
  }
}

function goCcp(item: QcPendingItem) {
  router.push({ path: '/quality/ccp', query: item.batchNumber ? { batchNumber: item.batchNumber } : {} });
}

onMounted(() => {
  loadPending();
  loadRecords();
});
</script>

<template>
  <div class="qc-release">
    <div class="page-header">
      <div>
        <h2 class="title">{{ t('quality.release_index.text_5c8740e1ee9b') }}</h2>
        <p class="subtitle">
          {{ t('quality.release_index.text_f2b775edce89') }}
        </p>
      </div>
      <CompatButton :icon="Refresh" :loading="loading || recordsLoading" @click="loadPending(); loadRecords(); timeoutTabRef?.reload()">{{ t('quality.release_index.action_aee887434131') }}</CompatButton>
    </div>

    <CompatTabs data-tour="quality.release" v-model="activeTab">
      <CompatTabPane :label="`待检 (${pending.length})`" name="pending">
        <CompatAlert v-if="loadError" :title="loadError" type="error" :closable="false" show-icon class="mb" />
        <CompatTable class="cs-table" v-loading="loading" :data="pending" stripe data-testid="qc-pending-table"
          data-tour="quality.pending-data" :data-tour-data="loading || loadError ? 'loading' : pending.length ? 'ready' : 'empty'">
          <template #empty><ListEmptyExplain empty-title="没有待检批次" empty-hint="批次入库或完工后需要质检放行的会出现在这里；没有待检批次说明都已处理。" /></template>
          <CompatTableColumn :label="t('quality.release_index.label_b81375e09f24')" width="110">
            <template #default="{ row }">
              <CompatTag :type="tagType(row)">{{ row.formLabel }}</CompatTag>
            </template>
          </CompatTableColumn>
          <CompatTableColumn prop="batchNumber" :label="t('quality.release_index.label_cb5386f1a98a')" min-width="200" show-overflow-tooltip />
          <CompatTableColumn :label="t('quality.release_index.label_9d483c00b0ee')" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.productName || row.productTypeId || row.materialTypeId || '—' }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('quality.release_index.label_5e29d121dda0')" width="130" align="right">
            <template #default="{ row }">{{ qty(row) }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('quality.release_index.label_80724becf84e')" min-width="150">
            <template #default="{ row }">
              <span class="muted">{{ blockedWhat(row) }}</span>
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('quality.release_index.label_c09a442084f1')" width="130" align="center">
            <template #default="{ row }">
              <UButton v-if="row.openDeviationCount > 0" variant="link" color="error" @click="goCcp(row)">
                {{ row.openDeviationCount }} {{ t('quality.release_index.action_3ba02c976a65') }}
              </UButton>
              <span v-else class="muted">{{ t('quality.release_index.text_484d55613910') }}</span>
            </template>
          </CompatTableColumn>
          <CompatTableColumn prop="producedAt" :label="t('quality.release_index.label_9e8b6ff85ff5')" min-width="160" />
          <CompatTableColumn :label="t('quality.release_index.label_ed31fbb483ee')" width="120" align="center" fixed="right">
            <template #default="{ row }">
              <UButton data-tour="quality.open-record" data-tour-action="click" color="primary" size="sm" :data-testid="`qc-decide-${row.targetId}`" @click="openDecision(row)">
                {{ t('quality.release_index.action_83aa2db6d043') }}
              </UButton>
            </template>
          </CompatTableColumn>
        </CompatTable>
      </CompatTabPane>

      <CompatTabPane name="records">
        <template #label><span data-tour="quality.release-records" data-tour-action="read-only-tab">{{ t('quality.release_index.label_749b6929ce12') }}</span></template>
        <CompatTable class="cs-table" v-loading="recordsLoading" :data="records" stripe>
          <template #empty><ListEmptyExplain empty-title="还没有放行记录" empty-hint="批次质检放行或拒绝后会在这里留下记录。" /></template>
          <CompatTableColumn :label="t('quality.release_index.label_14163a5df29f')" width="100">
            <template #default="{ row }">
              <CompatTag :type="row.decision === 'RELEASED' ? 'success' : 'danger'">
                {{ row.decision === 'RELEASED' ? t('quality.release_index.text_561817f02529') : t('quality.release_index.text_08f69e042710') }}
              </CompatTag>
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('quality.release_index.label_b81375e09f24')" width="110">
            <template #default="{ row }">{{ QC_RELEASE_TARGET_LABELS[row.targetType as keyof typeof QC_RELEASE_TARGET_LABELS] ?? row.targetType }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="batchNumber" :label="t('quality.release_index.label_cb5386f1a98a')" min-width="200" show-overflow-tooltip />
          <CompatTableColumn :label="t('quality.release_index.label_5e29d121dda0')" width="130" align="right">
            <template #default="{ row }">{{ qty(row) }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="conclusion" :label="t('quality.release_index.label_119c9d520e25')" min-width="220" show-overflow-tooltip />
          <CompatTableColumn :label="t('quality.release_index.label_019642cb1e00')" width="120">
            <template #default="{ row }">{{ row.releasedByName || `用户 ${row.releasedBy}` }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="releasedAt" :label="t('quality.release_index.label_073227a10d19')" min-width="170" />
        </CompatTable>
      </CompatTabPane>

      <CompatTabPane :label="`超时处置 (${timeoutCount})`" name="timeout">
        <ProcessTimeoutEventsTab ref="timeoutTabRef" :factory-id="factoryId" @count="timeoutCount = $event" />
      </CompatTabPane>
    </CompatTabs>

    <CompatDialog v-model="dialogVisible" :title="t('quality.release_index.title_5c8740e1ee9b')" width="520px" :close-on-click-modal="false">
      <template v-if="current">
        <CompatDescriptions :column="1" border size="small" class="mb">
          <CompatDescriptionsItem :label="t('quality.release_index.label_cb5386f1a98a')">{{ current.batchNumber || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.release_index.label_9d483c00b0ee')">{{ current.productName || current.productTypeId || current.materialTypeId || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.release_index.label_9c4156eb2617')">{{ current.formLabel }} · {{ qty(current) }}</CompatDescriptionsItem>
        </CompatDescriptions>
        <CompatAlert
          v-if="releaseBlocked"
          type="error"
          :closable="false"
          show-icon
          class="mb"
          :title="`这批还有 ${current.openDeviationCount} 条未处理的 CCP 偏离，不能放行`"
          :description="t('quality.release_index.description_130c2faee3f4')"
        />
        <CompatForm label-position="top">
          <CompatFormItem :label="t('quality.release_index.label_c59621c4d522')" required>
            <CompatRadioGroup v-model="decision">
              <CompatRadio value="RELEASED" :disabled="releaseBlocked" data-testid="qc-decision-released">{{ t('quality.release_index.text_561817f02529') }}</CompatRadio>
              <CompatRadio value="REJECTED" data-testid="qc-decision-rejected">{{ t('quality.release_index.text_08f69e042710') }}</CompatRadio>
            </CompatRadioGroup>
            <div class="form-tip">
              {{ decision === 'RELEASED'
                ? (current.targetType === 'FINISHED_GOODS' ? t('quality.release_index.text_bfa9e3860045')
                  : current.targetType === 'RAW_MATERIAL_BATCH' ? t('quality.release_index.text_93f5cd08e5a7')
                    : t('quality.release_index.text_0f07fe324e42'))
                : t('quality.release_index.text_3023010c6e3c') }}
            </div>
          </CompatFormItem>
          <CompatFormItem :label="t('quality.release_index.label_119c9d520e25')" required>
            <div class="presets">
              <CompatButton
                v-for="p in conclusionPresets"
                :key="p"
                class="preset"
                size="small"
                plain
                :type="decision === 'RELEASED' ? 'success' : 'danger'"
                @click="applyPreset(p)"
              >
                {{ p }}
              </CompatButton>
            </div>
            <CompatInput
              v-model="conclusion"
              type="textarea"
              class="w-full"
              :rows="3"
              maxlength="2000"
              show-word-limit
              :placeholder="t('quality.release_index.placeholder_ddc5587a9ae2')"
              data-testid="qc-conclusion"
            />
          </CompatFormItem>
        </CompatForm>
      </template>
      <template #footer>
        <span v-if="submitDisabledReason" class="disabled-reason">{{ submitDisabledReason }}</span>
        <UButton data-tour="quality.cancel-record" data-tour-action="click" color="neutral" variant="outline" @click="dialogVisible = false">{{ t('quality.release_index.action_2cd0f3be8738') }}</UButton>
        <UButton
          color="primary"
          :loading="submitting"
          :disabled="!!submitDisabledReason"
          data-testid="qc-decision-submit"
          @click="submitDecision"
        >
          {{ t('quality.release_index.action_36f33adaf094') }}{{ decision === 'RELEASED' ? t('quality.release_index.text_561817f02529') : t('quality.release_index.text_08f69e042710') }}
        </UButton>
      </template>
    </CompatDialog>
  </div>
</template>

<style scoped>
.qc-release {
  padding: 20px;
}
.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 12px;
  gap: 16px;
}
.page-header .title {
  font-size: 20px;
  font-weight: 600;
  margin: 0 0 4px;
  color: #303133;
}
.page-header .subtitle {
  font-size: 13px;
  color: #606266;
  margin: 0;
}
.muted {
  color: #909399;
  font-size: 13px;
}
.mb {
  margin-bottom: 12px;
}
.form-tip {
  font-size: 12px;
  color: #909399;
  line-height: 1.5;
  margin-top: 4px;
}
.presets {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}
.preset {
  margin-left: 0;
}
.disabled-reason {
  color: #f56c6c;
  font-size: 12px;
  margin-right: 12px;
}
</style>
