<script setup lang="ts">
import { CompatAlert, CompatButton, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatRadio, CompatRadioGroup, CompatTabPane, CompatTable, CompatTableColumn, CompatTabs, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { translateUnitLabel } from '@/i18n/unitLabels';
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
import { computed, nextTick, onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';

import { Refresh } from '@element-plus/icons-vue';
import { useAuthStore } from '@/store/modules/auth';
import { handleCatchError } from '@/utils/errorToast';
import {
  decideQcRelease,
  listQcPending,
  listQcReleaseRecords,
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
const QC_RELEASE_TARGET_LABELS = {
  get SEMI_FINISHED() { return t('quality.release.semi'); },
  get WIP_MATERIAL_BATCH() { return t('quality.release.wip'); },
  get FINISHED_GOODS() { return t('quality.release.finished'); },
  get RAW_MATERIAL_BATCH() { return t('quality.release.raw'); },
};
const pending = ref<QcPendingItem[]>([]);
const records = ref<QcReleaseRecord[]>([]);
const recordsLoading = ref(false);

const dialogVisible = ref(false);
const submitting = ref(false);
const current = ref<QcPendingItem | null>(null);
const decision = ref<QcReleaseDecision>('RELEASED');
const conclusion = ref('');

function blockedWhat(item: QcPendingItem): string {
  if (item.targetType === 'FINISHED_GOODS') return t('quality.release.allocationAndShipmentBlocked');
  if (item.targetType === 'RAW_MATERIAL_BATCH') return t('quality.release.materialCannotBeIssuedToProduction');
  return t('quality.release.nextProcessCannotUseThisBatch');
}

/** 放行之后这批能做什么 (对话框提示和成功提示共用) */
function afterRelease(item: QcPendingItem): string {
  if (item.targetType === 'FINISHED_GOODS') return t('quality.release.allocateAndShip');
  if (item.targetType === 'RAW_MATERIAL_BATCH') return t('quality.release.issueToProduction');
  return t('quality.release.issueToTheNextProcess');
}

function tagType(item: QcPendingItem): 'success' | 'warning' | 'info' {
  if (item.targetType === 'FINISHED_GOODS') return 'success';
  if (item.targetType === 'RAW_MATERIAL_BATCH') return 'warning';
  return 'info';
}

function qty(item: { quantity: number | null; unit: string | null }): string {
  return item.quantity == null ? '—' : `${Number(item.quantity)} ${translateUnitLabel(item.unit ?? '')}`;
}

async function loadPending() {
  if (!factoryId.value) return;
  loading.value = true;
  loadError.value = null;
  try {
    const res = await listQcPending(factoryId.value);
    pending.value = res.success && Array.isArray(res.data) ? res.data : [];
    const target = router.currentRoute?.value.query.batchId;
    if (typeof target === 'string') {
      const index = pending.value.findIndex(item => item.targetType === 'FINISHED_GOODS' && item.targetId === target);
      if (index >= 0) {
        pending.value.unshift(...pending.value.splice(index, 1));
        await nextTick();
        document.querySelector<HTMLElement>('[data-testid="qc-decide-' + CSS.escape(target) + '"]')?.focus();
      }
    }
    if (!res.success) loadError.value = res.message || t('quality.release.failedToLoadPendingInspections');
  } catch (e) {
    loadError.value = t('quality.release.failedToLoadPendingInspectionsSelect');
    handleCatchError(e, t('quality.release.failedToLoadPendingInspections'));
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
    handleCatchError(e, t('quality.release.failedToLoadReleaseRecords'));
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
const RELEASE_PRESETS = computed(() => [t('quality.release.sensoryInspectionPassed'), t('quality.release.physicalAndChemicalTestsPassed'), t('quality.release.microbiologicalInspectionPassed'), t('quality.release.coreTemperatureRecheckPassed')]);
const REJECT_PRESETS = computed(() => [t('quality.release.abnormalOdorOrColor'), t('quality.release.physicalOrChemicalLimitsExceeded'), t('quality.release.microbialLimitsExceeded'), t('quality.release.foreignObjectFound'), t('quality.release.uncorrectedCCPDeviation')]);
const conclusionPresets = computed(() => (decision.value === 'RELEASED' ? RELEASE_PRESETS.value : REJECT_PRESETS.value));
function applyPreset(text: string) {
  const cur = conclusion.value.trim();
  if (cur.includes(text)) return;
  conclusion.value = cur ? `${cur}；${text}` : text;
}

const releaseBlocked = computed(() => (current.value?.openDeviationCount ?? 0) > 0);

const submitDisabledReason = computed(() => {
  if (!current.value) return t('quality.release.noBatchSelected');
  if (decision.value === 'RELEASED' && releaseBlocked.value) {
    return t('quality.release.releaseBlockedByUnresolvedCCPDeviations', { v0: current.value.openDeviationCount });
  }
  if (!conclusion.value.trim()) return t('quality.release.enterTheInspectionResult');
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
        ? t('quality.release.releasedYouCanNow', { v0: current.value.batchNumber ?? '', v1: afterRelease(current.value) })
        : t('quality.release.rejected', { v0: current.value.batchNumber ?? '' }));
      dialogVisible.value = false;
      await Promise.all([loadPending(), loadRecords()]);
    }
  } catch (e) {
    // 拦截器已弹常驻提示 (后端原话 + 下一步); 对话框保持打开, 让质检员看着提示改
    handleCatchError(e, t('quality.release.submissionFailedTryAgain'));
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
      <CompatTabPane :label="t('quality.release.pendingInspection', { v0: pending.length })" name="pending">
        <CompatAlert v-if="loadError" :title="loadError" type="error" :closable="false" show-icon class="mb" />
        <CompatTable class="cs-table" v-loading="loading" :data="pending" stripe data-testid="qc-pending-table"
          data-tour="quality.pending-data" :data-tour-data="loading || loadError ? 'loading' : pending.length ? 'ready' : 'empty'">
          <template #empty><ListEmptyExplain :empty-title="t('quality.release.noBatchesAwaitingInspection')" :empty-hint="t('quality.release.batchesRequiringReleaseAppearHereAfter')" /></template>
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
          <template #empty><ListEmptyExplain :empty-title="t('quality.release.noReleaseRecordsYet')" :empty-hint="t('quality.release.batchReleasesAndRejectionsWillAppear')" /></template>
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
            <template #default="{ row }">{{ row.releasedByName || t('quality.release.user', { v0: row.releasedBy }) }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="releasedAt" :label="t('quality.release_index.label_073227a10d19')" min-width="170" />
        </CompatTable>
      </CompatTabPane>

      <CompatTabPane :label="t('quality.release.overdue', { v0: timeoutCount })" name="timeout">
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
          :title="t('quality.release.thisBatchCannotBeReleasedUntil', { v0: current.openDeviationCount })"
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
