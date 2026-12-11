<script setup lang="ts">
import { CompatAlert, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInputNumber, CompatOption, CompatSelect, CompatTag, CompatText } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

/**
 * SP10: 报价任务详情/表单
 * - laborPerKg 输入 (元/kg 成品口径, 经验填写)
 * - BOM 材料成本自动带入展示 (bomMaterialCost)
 * - 预成本价实时展示 = bomMaterialCost + laborPerKg
 * - 提交报价 dialog 含 fool-proof context (样品名+编号)
 * - 跳转至三价对比 + 中报价汇算入口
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

const taskId = computed(() => route.params.taskId as string);

const loading = ref(false);
const task = ref<TableRow | null>(null);

// 预报价提交表单
const submitDialogVisible = ref(false);
const submitting = ref(false);
const submitForm = ref({
  materialCost: '' as string | number,
  laborCost: '' as string | number,
  overheadCost: '' as string | number,
  suggestedPrice: '' as string | number,
  laborPerKg: '' as string | number,
  costHighReason: '',
});

// 预成本价 = bomMaterialCost + laborPerKg (展示用, 不发送)
const estimatedCostPerKg = computed(() => {
  const mat = parseFloat(String(task.value?.bomMaterialCost || 0));
  const lab = parseFloat(String(submitForm.value.laborPerKg || 0));
  if (isNaN(mat) || isNaN(lab)) return null;
  return (mat + lab).toFixed(4);
});

const quoteStageMap: Record<string, { text: string; type: string }> = {
  PRE: { text: '预报价', type: 'info' },
  MID_PENDING: { text: '等待中试', type: 'warning' },
  MID: { text: '中报价已汇算', type: 'success' },
  FINAL: { text: '最终确认', type: 'success' },
};
const statusMap: Record<string, { text: string; type: string }> = {
  PENDING: { text: '待报价', type: 'warning' },
  IN_PROGRESS: { text: '报价中', type: '' },
  QUOTED: { text: '已报价', type: 'success' },
  CONFIRMED: { text: '已确认', type: 'success' },
};

async function loadTask() {
  if (!factoryId.value || !taskId.value) return;
  loading.value = true;
  try {
    const res = await get(`/${factoryId.value}/rd/quotations`, { params: { size: 200 } });
    if (res.success && res.data) {
      const list: TableRow[] = res.data.content || res.data || [];
      task.value = list.find((t) => String(t.id) === taskId.value) || null;
      if (task.value) {
        // Pre-fill form with existing values
        submitForm.value.materialCost = task.value.materialCost ?? '';
        submitForm.value.laborCost = task.value.laborCost ?? '';
        submitForm.value.overheadCost = task.value.overheadCost ?? '';
        submitForm.value.suggestedPrice = task.value.suggestedPrice ?? '';
        submitForm.value.laborPerKg = task.value.laborPerKg ?? '';
      }
    }
  } catch { /* interceptor handles */ }
  finally { loading.value = false; }
}

onMounted(loadTask);

function openSubmitDialog() {
  if (!task.value) return;
  submitDialogVisible.value = true;
}

async function handleSubmitQuotation() {
  const { suggestedPrice } = submitForm.value;
  if (!suggestedPrice) {
    ElMessage.warning('请填写建议售价');
    return;
  }
  submitting.value = true;
  try {
    const { materialCost, laborCost, overheadCost } = submitForm.value;
    const payload: Record<string, unknown> = {
      suggestedPrice: Number(suggestedPrice),
    };
    // 总额字段从任务数据带入（只读展示），有值则一并回传
    if (materialCost !== '' && materialCost != null) payload.materialCost = Number(materialCost);
    if (laborCost !== '' && laborCost != null) payload.laborCost = Number(laborCost);
    if (overheadCost !== '' && overheadCost != null) payload.overheadCost = Number(overheadCost);
    if (submitForm.value.laborPerKg) {
      payload.laborPerKg = Number(submitForm.value.laborPerKg);
    }
    if (submitForm.value.costHighReason) {
      payload.costHighReason = submitForm.value.costHighReason;
    }
    const res = await post(`/${factoryId.value}/rd/quotations/${taskId.value}/submit`, payload);
    if (res.success !== false) {
      ElMessage.success('预报价已提交');
      submitDialogVisible.value = false;
      await loadTask();
    } else {
      ElMessage({ message: res.message || '提交失败', type: 'error', duration: 0, showClose: true });
    }
  } catch { /* interceptor */ }
  finally { submitting.value = false; }
}

function goThreePrice() {
  router.push(`/rd/quotations/${taskId.value}/three-price`);
}

function goMidQuote() {
  router.push(`/rd/mid-quotes/${taskId.value}`);
}
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <UCard >
      <template #header>
        <div style="display:flex;justify-content:space-between;align-items:center">
          <div style="display:flex;align-items:center;gap:12px">
            <UButton color="neutral" variant="link" @click="router.back()">← 返回</UButton>
            <span style="font-size:16px;font-weight:600">报价任务详情</span>
            <CompatTag v-if="task?.quoteStage" :type="quoteStageMap[task.quoteStage]?.type || 'info'" size="small">
              {{ quoteStageMap[task?.quoteStage]?.text || task.quoteStage }}
            </CompatTag>
            <CompatTag v-if="task?.status" :type="statusMap[task.status]?.type || 'info'" size="small">
              {{ statusMap[task?.status]?.text || task.status }}
            </CompatTag>
          </div>
          <div style="display:flex;gap:8px" v-if="task && canWrite">
            <UButton @click="goThreePrice" color="info" variant="outline">三价对比</UButton>
            <UButton @click="goMidQuote" color="warning" variant="outline">中报价汇算</UButton>
            <UButton
              v-if="['PENDING','IN_PROGRESS'].includes(String(task?.status))"
              color="primary"
              @click="openSubmitDialog"
            >提交预报价</UButton>
          </div>
        </div>
      </template>

      <UEmpty v-if="!task && !loading" description="报价任务未找到" />

      <template v-if="task">
        <CompatDescriptions :column="3" border>
          <CompatDescriptionsItem label="任务编号">{{ task.taskNumber || task.id }}</CompatDescriptionsItem>
          <CompatDescriptionsItem label="状态">
            <CompatTag :type="statusMap[task.status]?.type || 'info'" size="small">
              {{ statusMap[task.status]?.text || task.status }}
            </CompatTag>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem label="报价阶段">
            <CompatTag :type="quoteStageMap[task.quoteStage]?.type || 'info'" size="small">
              {{ quoteStageMap[task.quoteStage]?.text || task.quoteStage || 'PRE' }}
            </CompatTag>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem label="样品名称">{{ task.sampleName || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem label="样品编号">{{ task.sampleCode || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem label="创建时间">{{ task.createdAt ? String(task.createdAt).slice(0, 10) : '-' }}</CompatDescriptionsItem>
        </CompatDescriptions>

        <!-- 成本信息 (PriceSensitive: canViewPrice) -->
        <UCard  style="margin-top:16px" v-if="canViewPrice">
          <template #header>
            <span style="font-weight:600">成本与报价信息</span>
          </template>
          <CompatDescriptions :column="3" border>
            <CompatDescriptionsItem label="BOM 材料成本 (自动)">
              <span v-if="task.bomMaterialCost != null">¥{{ task.bomMaterialCost }}/kg</span>
              <CompatText v-else type="info">BOM 尚未完成，材料成本待填</CompatText>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="人工成本 元/kg (SP10)">
              <span v-if="task.laborPerKg != null">¥{{ task.laborPerKg }}/kg</span>
              <CompatText v-else type="warning">—（待填写）</CompatText>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="预估成本价/kg">
              <span v-if="task.bomMaterialCost != null && task.laborPerKg != null" style="color:#e6a23c;font-weight:600">
                ¥{{ (parseFloat(String(task.bomMaterialCost)) + parseFloat(String(task.laborPerKg))).toFixed(4) }}/kg
              </span>
              <CompatText v-else type="info">—（需 BOM 成本 + 人工）</CompatText>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="材料成本（总）">
              {{ task.materialCost != null ? `¥${task.materialCost}` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="人工成本（总）">
              {{ task.laborCost != null ? `¥${task.laborCost}` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="间接成本（总）">
              {{ task.overheadCost != null ? `¥${task.overheadCost}` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="建议售价">
              {{ task.suggestedPrice != null ? `¥${task.suggestedPrice}` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="最终报价">
              {{ task.finalPrice != null ? `¥${task.finalPrice}` : '—' }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="毛利率">
              {{ task.profitMargin != null ? `${task.profitMargin}%` : '—' }}
            </CompatDescriptionsItem>
          </CompatDescriptions>
        </UCard>

        <!-- 无价格权限时 -->
        <CompatAlert v-if="!canViewPrice" type="info" :closable="false" style="margin-top:16px" title="您的角色无成本查看权限，成本字段已隐藏" />

        <!-- BOM 未完成提示 -->
        <CompatAlert
          v-if="task.bomMaterialCost == null && canViewPrice"
          type="warning"
          :closable="false"
          style="margin-top:12px"
          title="BOM 尚未完成，材料成本暂无法自动带入"
        >
          <template #default>
            BOM 尚未完成，材料成本由您手填。
            <UButton color="primary" variant="link" size="sm" @click="router.push('/production/bom')">前往 BOM 配置</UButton>
          </template>
        </CompatAlert>
      </template>
    </UCard>

    <!-- 提交预报价 Dialog (Fool-Proof Rule 1+2+3+4) -->
    <CompatDialog
      v-model="submitDialogVisible"
      :title="`提交预报价 — ${task?.sampleName || ''} ${task?.sampleCode ? '(' + task.sampleCode + ')' : ''}`"
      width="560px"
      destroy-on-close
      :close-on-click-modal="false"
    >
      <!-- Rule 1: 预先显示边界 (BOM 成本) -->
      <CompatAlert
        v-if="task?.bomMaterialCost != null"
        type="success"
        :closable="false"
        style="margin-bottom:16px"
        :title="`本产品 BOM 材料成本: ¥${task.bomMaterialCost}/kg（已自动带入）`"
      />
      <CompatAlert
        v-else
        type="warning"
        :closable="false"
        style="margin-bottom:16px"
        title="BOM 尚未完成，材料成本请手填"
      />

      <CompatForm label-width="120px">
        <!-- SP10 核心新字段: laborPerKg -->
        <CompatFormItem label="人工 元/kg成品" required>
          <CompatInputNumber
            :model-value="submitForm.laborPerKg as number" @update:model-value="submitForm.laborPerKg = $event ?? ''"
            :min="0"
            :precision="4"
            style="width:200px"
            placeholder="经验值填写"
          />
          <CompatText type="info" style="margin-left:8px;font-size:12px">元/kg 成品（R&D 经验估算）</CompatText>
        </CompatFormItem>

        <!-- 实时显示预估总成本 -->
        <CompatFormItem label="预估成本/kg">
          <span v-if="estimatedCostPerKg" style="color:#e6a23c;font-weight:600">
            ¥{{ estimatedCostPerKg }}/kg（BOM 材料 + 人工）
          </span>
          <CompatText v-else type="info">填写人工成本后自动计算</CompatText>
        </CompatFormItem>

        <!-- 总额三项：从任务数据带入只读展示，不可手动录入（批量尺寸换算引擎待 R13 上线） -->
        <CompatFormItem label="材料成本（总）">
          <span v-if="submitForm.materialCost !== '' && submitForm.materialCost != null" style="font-weight:600">
            ¥{{ submitForm.materialCost }}
          </span>
          <CompatText v-else type="info">—（待 R13 批量换算引擎）</CompatText>
          <CompatText type="info" style="margin-left:8px;font-size:12px">元（总金额，只读）</CompatText>
        </CompatFormItem>
        <CompatFormItem label="人工成本（总）">
          <span v-if="submitForm.laborCost !== '' && submitForm.laborCost != null" style="font-weight:600">
            ¥{{ submitForm.laborCost }}
          </span>
          <CompatText v-else type="info">—（待 R13 批量换算引擎）</CompatText>
        </CompatFormItem>
        <CompatFormItem label="间接成本（总）">
          <span v-if="submitForm.overheadCost !== '' && submitForm.overheadCost != null" style="font-weight:600">
            ¥{{ submitForm.overheadCost }}
          </span>
          <CompatText v-else type="info">—（待 R13 批量换算引擎）</CompatText>
        </CompatFormItem>
        <CompatFormItem label="建议售价" required>
          <CompatInputNumber :model-value="submitForm.suggestedPrice as number" @update:model-value="submitForm.suggestedPrice = $event ?? ''" :min="0" :precision="2" style="width:200px" />
        </CompatFormItem>
        <!-- Rule 3: 成本偏高原因 dropdown -->
        <CompatFormItem label="成本说明">
          <CompatSelect v-model="submitForm.costHighReason" clearable placeholder="成本偏高原因（可选）" style="width:100%">
            <CompatOption label="原料价格波动" value="原料价格波动" />
            <CompatOption label="季节性供应紧张" value="季节性供应紧张" />
            <CompatOption label="新工艺学习期" value="新工艺学习期" />
            <CompatOption label="小批量试制成本高" value="小批量试制成本高" />
            <CompatOption label="其他" value="其他" />
          </CompatSelect>
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="submitDialogVisible = false">取消</UButton>
        <UButton color="primary" :loading="submitting" @click="handleSubmitQuotation">提交预报价</UButton>
      </template>
    </CompatDialog>
  </div>
</template>
