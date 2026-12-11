<script setup lang="ts">
import { CompatAlert, CompatDescriptions, CompatDescriptionsItem, CompatEmpty, CompatForm, CompatFormItem, CompatInputNumber, CompatOption, CompatSelect, CompatTag, CompatText } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * SP10: 中报价汇算卡
 * POST /api/mobile/{factoryId}/rd/quotations/{taskId}/calculate-mid-quote
 * 展示: 试制批次汇算结果 + 与预报价对比 + 超支预警
 */
import { ref, computed, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post } from '@/api/request';

import type { TableRow } from '@/types/api';

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('rd'));
const canViewPrice = computed(() => permissionStore.canViewPrice);

// taskId from route (task 与 mid-quote 同路由参数)
const taskId = computed(() => route.params.taskId as string);

const loading = ref(false);
const calculating = ref(false);
const midQuoteResult = ref<TableRow | null>(null);

// 汇算表单
const calcForm = ref({
  trialBatchId: '' as string | number,
  materialCostPerKg: null as number | null,
  laborCostPerKg: null as number | null,
  overheadCostPerKg: null as number | null,
  varianceThresholdPct: null as number | null,
});

// 试制批次列表 (isTrial=true)
const trialBatches = ref<TableRow[]>([]);

async function loadTrialBatches() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/processing/batches`, { params: { isTrial: true, size: 100 } });
    if (res.success && res.data) {
      trialBatches.value = res.data.content || res.data || [];
    }
  } catch { /* optional */ }
}

async function handleCalculate() {
  if (!calcForm.value.trialBatchId) {
    ElMessage.warning(t('rd.mid_quotes_detail.message_bb80fa694b36'));
    return;
  }
  if (calcForm.value.materialCostPerKg == null) {
    ElMessage.warning(t('rd.mid_quotes_detail.message_fb442765fdb0'));
    return;
  }
  calculating.value = true;
  try {
    const payload: Record<string, unknown> = {
      trialBatchId: String(calcForm.value.trialBatchId),
    };
    if (calcForm.value.materialCostPerKg != null) payload.materialCostPerKg = calcForm.value.materialCostPerKg;
    if (calcForm.value.laborCostPerKg != null) payload.laborCostPerKg = calcForm.value.laborCostPerKg;
    if (calcForm.value.overheadCostPerKg != null) payload.overheadCostPerKg = calcForm.value.overheadCostPerKg;
    if (calcForm.value.varianceThresholdPct != null) payload.varianceThresholdPct = calcForm.value.varianceThresholdPct;

    const res = await post(`/${factoryId.value}/rd/quotations/${taskId.value}/calculate-mid-quote`, payload);
    if (res.success !== false) {
      midQuoteResult.value = res.data as TableRow;
      ElMessage.success(t('rd.mid_quotes_detail.message_0a21420a5755'));
      // 超支预警 sticky
      if (res.data?.varianceAlert) {
        ElMessage({
          message: `⚠️ 中试成本超出预报价 ${res.data.costVariancePct?.toFixed(1)}%，超出设定阈值`,
          type: 'warning',
          duration: 0,
          showClose: true,
        });
      }
    } else {
      ElMessage({ message: res.message || '汇算失败', type: 'error', duration: 0, showClose: true });
    }
  } catch { /* interceptor */ }
  finally { calculating.value = false; }
}

onMounted(loadTrialBatches);
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <UCard >
      <template #header>
        <div style="display:flex;justify-content:space-between;align-items:center">
          <div style="display:flex;align-items:center;gap:12px">
            <UButton color="neutral" variant="link" @click="router.back()">{{ t('rd.mid_quotes_detail.action_3a14a3c2be4d') }}</UButton>
            <span style="font-size:16px;font-weight:600">{{ t('rd.mid_quotes_detail.text_08831ee3c123') }}</span>
          </div>
          <UButton @click="router.push(`/rd/quotations/${taskId}/three-price`)" color="info" variant="outline">
            {{ t('rd.mid_quotes_detail.action_ff42957ac008') }}
          </UButton>
        </div>
      </template>

      <!-- 无价格权限 -->
      <CompatAlert v-if="!canViewPrice" type="warning" :closable="false"
        :title="t('rd.mid_quotes_detail.title_91f7a85fff11')" style="margin-bottom:16px" />

      <!-- 汇算触发表单 -->
      <UCard v-if="canWrite"  style="margin-bottom:16px;background:#f8faff;border:1px solid #d9e7ff">
        <template #header><span style="font-weight:600">{{ t('rd.mid_quotes_detail.text_e603092428bf') }}</span></template>
        <CompatForm label-width="140px">
          <CompatFormItem :label="t('rd.mid_quotes_detail.label_176db66068b5')" required>
            <CompatSelect
              v-model="calcForm.trialBatchId"
              :placeholder="t('rd.mid_quotes_detail.placeholder_7e061c8c1b32')"
              filterable
              style="width:320px"
            >
              <CompatOption
                v-for="b in trialBatches"
                :key="b.id"
                :label="`${b.batchNumber || b.id} · ${b.productName || '未知产品'}${b.status ? ' [' + b.status + ']' : ''}`"
                :value="b.id"
              />
            </CompatSelect>
            <CompatText type="info" style="margin-left:8px;font-size:12px">
              {{ t('rd.mid_quotes_detail.text_463a6ec7d1e1') }} {{ taskId }}
            </CompatText>
          </CompatFormItem>
          <CompatFormItem :label="t('rd.mid_quotes_detail.label_77d2b53faaf1')" required>
            <CompatInputNumber v-model="calcForm.materialCostPerKg" :min="0" :precision="4" style="width:200px" />
            <CompatText type="info" style="margin-left:8px;font-size:12px">{{ t('rd.mid_quotes_detail.text_1fbba7be7371') }}</CompatText>
          </CompatFormItem>
          <CompatFormItem :label="t('rd.mid_quotes_detail.label_759a9e1fd793')">
            <CompatInputNumber v-model="calcForm.laborCostPerKg" :min="0" :precision="4" style="width:200px" />
          </CompatFormItem>
          <CompatFormItem :label="t('rd.mid_quotes_detail.label_3122b3ab6fb1')">
            <CompatInputNumber v-model="calcForm.overheadCostPerKg" :min="0" :precision="4" style="width:200px" />
          </CompatFormItem>
          <CompatFormItem :label="t('rd.mid_quotes_detail.label_79f529041c3d')">
            <CompatInputNumber v-model="calcForm.varianceThresholdPct" :min="0" :max="100" :precision="1" style="width:160px" />
            <CompatText type="info" style="margin-left:8px;font-size:12px">{{ t('rd.mid_quotes_detail.text_0785b34ff2c4') }}</CompatText>
          </CompatFormItem>
          <CompatFormItem>
            <UButton color="primary" :loading="calculating" @click="handleCalculate">{{ t('rd.mid_quotes_detail.action_69555be8ebf3') }}</UButton>
          </CompatFormItem>
        </CompatForm>
      </UCard>

      <!-- 汇算结果 -->
      <template v-if="midQuoteResult">
        <CompatAlert
          v-if="midQuoteResult.varianceAlert"
          type="error"
          :closable="false"
          style="margin-bottom:12px"
          :title="`⚠️ 中试成本超出预报价 ${midQuoteResult.costVariancePct?.toFixed ? midQuoteResult.costVariancePct.toFixed(1) : midQuoteResult.costVariancePct}%，仍可确认`"
        />
        <UCard  style="border:2px solid #e6a23c">
          <template #header><span style="font-weight:600;color:#e6a23c">{{ t('rd.mid_quotes_detail.text_8175cdeaa87e') }}</span></template>
          <CompatDescriptions :column="3" border>
            <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_fc3d2c6cb6e7')">{{ midQuoteResult.trialOutputKg ?? '—' }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_58e88cc24d77')">
              {{ midQuoteResult.actualYieldRate != null ? `${(Number(midQuoteResult.actualYieldRate) * 100).toFixed(1)}%` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_6320b4a8722a')">
              <CompatTag :type="midQuoteResult.status === 'CONFIRMED' ? 'success' : 'warning'" size="small">
                {{ ({ DRAFT: '草稿', CALCULATED: '已汇算', CONFIRMED: '已确认' } as Record<string, string>)[String(midQuoteResult.status)] || midQuoteResult.status }}
              </CompatTag>
            </CompatDescriptionsItem>
            <template v-if="canViewPrice">
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_77d2b53faaf1')">
                {{ midQuoteResult.materialCostPerKg != null ? `¥${midQuoteResult.materialCostPerKg}/kg` : t('rd.mid_quotes_detail.text_9d9cb0aeb716') }}
              </CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_4c9962e1128f')">
                {{ midQuoteResult.laborCostPerKg != null ? `¥${midQuoteResult.laborCostPerKg}/kg` : t('rd.mid_quotes_detail.text_c69ff0a8300b') }}
              </CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_10e9ed1e01ae')">
                {{ midQuoteResult.overheadCostPerKg != null ? `¥${midQuoteResult.overheadCostPerKg}/kg` : '—' }}
              </CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_4d548124ee50')">
                <span style="font-size:16px;font-weight:700;color:#e6a23c">
                  {{ midQuoteResult.totalCostPerKg != null ? `¥${midQuoteResult.totalCostPerKg}/kg` : '—' }}
                </span>
              </CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_7f357664445a')">
                <CompatTag :type="midQuoteResult.varianceAlert ? 'danger' : 'success'" size="small">
                  {{ midQuoteResult.costVariancePct != null ? `${Number(midQuoteResult.costVariancePct).toFixed(1)}%` : '—' }}
                </CompatTag>
              </CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('rd.mid_quotes_detail.label_4ee47fd926fe')">
                <CompatTag :type="midQuoteResult.varianceAlert ? 'danger' : 'success'" size="small">
                  {{ midQuoteResult.varianceAlert ? t('rd.mid_quotes_detail.text_0c38d8aae9db') : t('rd.mid_quotes_detail.text_9d5f43c5ca34') }}
                </CompatTag>
              </CompatDescriptionsItem>
            </template>
          </CompatDescriptions>
        </UCard>
      </template>

      <CompatEmpty v-if="!midQuoteResult && !loading" :description="t('rd.mid_quotes_detail.description_2920b8b7ead7')" :image-size="80" />
    </UCard>
  </div>
</template>
