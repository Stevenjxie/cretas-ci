<script setup lang="ts">
import { CompatAlert, CompatButton, CompatEmpty, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * SP10: 三价对比看板
 * GET /api/mobile/{factoryId}/rd/quotations/{taskId}/three-price-comparison
 * 展示: 预报价 / 中报价 / 实际成本  + 超支百分比 badge
 */
import { ref, computed, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';

import { Refresh, ArrowRight, Money } from '@element-plus/icons-vue';

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canViewPrice = computed(() => permissionStore.canViewPrice);

const taskId = computed(() => route.params.taskId as string);

const loading = ref(false);

// 字段契约对齐后端 ThreePriceComparisonDTO (stage: PRE_TO_MID / MID_TO_ACTUAL, variancePct, alert)
interface VarianceAlert {
  stage: string;
  variancePct: number | null;
  alert: boolean;
}

interface ThreePriceData {
  preQuote: number | null;
  midQuote: number | null;
  actualCost: number | null;
  varianceAlerts: VarianceAlert[];
  [key: string]: unknown;
}

const threePrice = ref<ThreePriceData | null>(null);

async function loadData() {
  if (!factoryId.value || !taskId.value) return;
  // Guard: if taskId looks like a keyword (not a UUID/numeric ID), redirect to list
  if (taskId.value === 'three-price' || taskId.value === 'new') {
    ElMessage({ message: t('rd.quotations_three_price.message_4eef839cec5b'), type: 'warning', duration: 4000, showClose: true });
    router.replace('/rd/samples');
    return;
  }
  loading.value = true;
  try {
    const res = await get(`/${factoryId.value}/rd/quotations/${taskId.value}/three-price-comparison`);
    if (res.success && res.data) {
      threePrice.value = res.data as ThreePriceData;
    }
  } catch { /* interceptor */ }
  finally { loading.value = false; }
}

onMounted(loadData);

function formatPrice(val: number | null | undefined): string {
  if (val == null) return '—';
  return `¥${Number(val).toFixed(4)}/kg`;
}

function getVarianceAlert(stage: string): VarianceAlert | undefined {
  return threePrice.value?.varianceAlerts?.find((a) => a.stage === stage);
}
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <UCard >
      <template #header>
        <div style="display:flex;justify-content:space-between;align-items:center">
          <div style="display:flex;align-items:center;gap:12px">
            <UButton color="neutral" variant="link" @click="router.back()">{{ t('rd.quotations_three_price.action_3a14a3c2be4d') }}</UButton>
            <span style="font-size:16px;font-weight:600">{{ t('rd.quotations_three_price.text_b7ad17cc7457') }}</span>
          </div>
          <CompatButton @click="loadData" :icon="Refresh">{{ t('rd.quotations_three_price.action_aee887434131') }}</CompatButton>
        </div>
      </template>

      <!-- 无价格权限 -->
      <CompatAlert v-if="!canViewPrice" type="warning" :closable="false"
        :title="t('rd.quotations_three_price.title_69d77f3472b4')" style="margin-bottom:16px" />

      <div v-if="threePrice" style="display:flex;gap:16px;flex-wrap:wrap">
        <!-- 预报价 -->
        <UCard style="flex:1;min-width:240px;border:2px solid var(--el-color-primary)" >
          <template #header>
            <div style="display:flex;align-items:center;gap:8px">
              <span style="color:var(--el-color-primary);font-size:18px"><Money /></span>
              <span style="font-weight:600;color:var(--el-color-primary)">{{ t('rd.quotations_three_price.text_971dacc11032') }}</span>
              <UBadge variant="soft" color="info" size="sm">PRE</UBadge>
            </div>
          </template>
          <div style="text-align:center;padding:16px 0">
            <div style="font-size:28px;font-weight:700;color:var(--el-color-primary)">
              {{ formatPrice(threePrice.preQuote) }}
            </div>
            <div style="color:#909399;font-size:12px;margin-top:8px">{{ t('rd.quotations_three_price.text_9ab1ef988e82') }}</div>
          </div>
        </UCard>

        <!-- 预→中 差异 -->
        <div style="display:flex;align-items:center;padding:0 8px">
          <div style="text-align:center">
            <div v-if="getVarianceAlert('PRE_TO_MID')">
              <CompatTag
                :type="getVarianceAlert('PRE_TO_MID')?.alert ? 'danger' : 'success'"
                size="large"
              >
                {{ getVarianceAlert('PRE_TO_MID')?.variancePct != null ? `${Number(getVarianceAlert('PRE_TO_MID')!.variancePct).toFixed(1)}%` : '—' }}
              </CompatTag>
              <div style="font-size:11px;color:#909399;margin-top:4px">{{ t('rd.quotations_three_price.text_c2cecd1d09ac') }}</div>
            </div>
            <span style="font-size:24px;color:#c0c4cc"><ArrowRight /></span>
          </div>
        </div>

        <!-- 中报价 -->
        <UCard style="flex:1;min-width:240px;border:2px solid #e6a23c" >
          <template #header>
            <div style="display:flex;align-items:center;gap:8px">
              <span style="color:#e6a23c;font-size:18px"><Money /></span>
              <span style="font-weight:600;color:#e6a23c">{{ t('rd.quotations_three_price.text_a18b80581d03') }}</span>
              <UBadge variant="soft" color="warning" size="sm">MID</UBadge>
            </div>
          </template>
          <div style="text-align:center;padding:16px 0">
            <template v-if="threePrice.midQuote != null">
              <div style="font-size:28px;font-weight:700;color:#e6a23c">
                {{ formatPrice(threePrice.midQuote) }}
              </div>
              <div style="color:#909399;font-size:12px;margin-top:8px">{{ t('rd.quotations_three_price.text_ae7f18f5b626') }}</div>
            </template>
            <template v-else>
              <UBadge variant="soft" color="info" size="lg">{{ t('rd.quotations_three_price.text_42deda8bc22a') }}</UBadge>
              <div style="color:#909399;font-size:12px;margin-top:8px">{{ t('rd.quotations_three_price.text_d3a228c5b763') }}</div>
            </template>
            <!-- 超支预警 -->
            <CompatAlert
              v-if="getVarianceAlert('PRE_TO_MID')?.alert"
              type="error"
              :closable="false"
              style="margin-top:8px;text-align:left"
              :title="`⚠️ 中试成本超出预报价 ${Number(getVarianceAlert('PRE_TO_MID')?.variancePct ?? 0).toFixed(1)}%，已超出设定阈值`"
            />
          </div>
        </UCard>

        <!-- 中→实际 差异 -->
        <div style="display:flex;align-items:center;padding:0 8px">
          <div style="text-align:center">
            <div v-if="getVarianceAlert('MID_TO_ACTUAL')">
              <CompatTag
                :type="getVarianceAlert('MID_TO_ACTUAL')?.alert ? 'danger' : 'success'"
                size="large"
              >
                {{ getVarianceAlert('MID_TO_ACTUAL')?.variancePct != null ? `${Number(getVarianceAlert('MID_TO_ACTUAL')!.variancePct).toFixed(1)}%` : '—' }}
              </CompatTag>
              <div style="font-size:11px;color:#909399;margin-top:4px">{{ t('rd.quotations_three_price.text_c0cc87d8462a') }}</div>
            </div>
            <span style="font-size:24px;color:#c0c4cc"><ArrowRight /></span>
          </div>
        </div>

        <!-- 实际成本 -->
        <UCard style="flex:1;min-width:240px;border:2px solid #67c23a" >
          <template #header>
            <div style="display:flex;align-items:center;gap:8px">
              <span style="color:#67c23a;font-size:18px"><Money /></span>
              <span style="font-weight:600;color:#67c23a">{{ t('rd.quotations_three_price.text_c8e1c8527a47') }}</span>
              <UBadge variant="soft" color="success" size="sm">ACTUAL</UBadge>
            </div>
          </template>
          <div style="text-align:center;padding:16px 0">
            <template v-if="threePrice.actualCost != null">
              <div style="font-size:28px;font-weight:700;color:#67c23a">
                {{ formatPrice(threePrice.actualCost) }}
              </div>
              <div style="color:#909399;font-size:12px;margin-top:8px">{{ t('rd.quotations_three_price.text_46f6a7d5b5bf') }}</div>
            </template>
            <template v-else>
              <UBadge variant="soft" color="info" size="lg">{{ t('rd.quotations_three_price.text_11adcaf240e5') }}</UBadge>
              <div style="color:#909399;font-size:12px;margin-top:8px">{{ t('rd.quotations_three_price.text_af4a73f1c478') }}</div>
            </template>
            <!-- 超支预警 -->
            <CompatAlert
              v-if="getVarianceAlert('MID_TO_ACTUAL')?.alert"
              type="error"
              :closable="false"
              style="margin-top:8px;text-align:left"
              :title="`⚠️ 实际成本超出中报价 ${Number(getVarianceAlert('MID_TO_ACTUAL')?.variancePct ?? 0).toFixed(1)}%，已超出设定阈值`"
            />
          </div>
        </UCard>
      </div>

      <CompatEmpty v-if="!threePrice && !loading" :description="t('rd.quotations_three_price.description_0554198ed974')" :image-size="80" />

      <!-- 阈值说明 -->
      <div v-if="threePrice" style="margin-top:16px;color:#909399;font-size:12px">
        {{ t('rd.quotations_three_price.text_4868e79431a3') }}
      </div>
    </UCard>
  </div>
</template>
