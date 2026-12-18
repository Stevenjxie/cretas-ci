<script setup lang="ts">
/**
 * CreateReturnOrderDialog — 退货单创建对话框 (#860 follow-up).
 *
 * Wires the existing backend (ReturnOrderController, 7 endpoints +
 * V20260514_03 migration). Replaces the "(待接 returnOrder API)" stub
 * toast in procurement/orders/list.vue + sales/shipments/list.vue.
 *
 * Customer business rule (第四次:956-1037, T-RTA #571):
 *   withGoods=TRUE  → 有货退回 (销售: 入成品仓不良品区 / 采购: 从原料仓扣减; 完成时触发 AR/AP 冲减)
 *   withGoods=FALSE → 无食物退款 (审批立即触发 AR 冲减, 无库存动作)
 *
 * Defaults TRUE per customer's primary case (实物退货).
 *
 * Pattern reference: sales/orders/detail.vue:1349-1408 already implements
 * the same dialog inline for sales order detail page. This component
 * generalizes it for procurement list + shipments list contexts.
 *
 * 防呆 R2 (context): header shows source order # + counterparty name.
 * 防呆 R1 (max boundary): per-row max = source line qty, exceeding disables submit.
 * Source row limits are UI bounds, not a proof of cumulative return idempotency.
 */
import { ref, computed, watch, nextTick } from 'vue';
import { ElMessage, type FormInstance } from 'element-plus';
import {
  createReturnOrder,
  type CreateReturnOrderItemRequest,
  type ReturnOrder,
  type ReturnType,
} from '@/api/returnOrder';
import { toDateString } from '@/utils/dateFormat';
import { useT } from '@/i18n-pilot/useT';
import { returnQuantityInSourceUnit, returnQuantityLimitInSelectedUnit, returnUnitOptions, type SalesReturnUnitSnapshot } from '@/views/sales/orders/salesReturnUnit';

const { t } = useT();

interface ReturnSourceItem {
  /** Stable id for v-for key. */
  id?: string | number;
  /** Either materialTypeId (purchase) or productTypeId (sales). */
  materialTypeId?: string | null;
  productTypeId?: string | null;
  /** Display name for the item row. */
  itemName: string;
  /** Unit price from source order (used to compute lineAmount). */
  unitPrice?: number | null;
  /** Cap for return quantity (purchased qty / delivered qty). */
  maxQuantity: number;
  /** Inventory base unit supplied by purchase source normalization. */
  unit?: string;
  unitOptions?: string[];
  unitSnapshot?: SalesReturnUnitSnapshot;
  /** Batch (if known). */
  batchNumber?: string | null;
}

const props = defineProps<{
  modelValue: boolean;
  /** Required: factory id from auth store. */
  factoryId: string;
  /** PURCHASE_RETURN for 采购退货, SALES_RETURN for 销售退货. */
  returnType: ReturnType;
  /** Source order id (PO id or SO id or shipment id). Persisted to sourceOrderId. */
  sourceOrderId: string;
  /** Source order number for header display. */
  sourceOrderNumber?: string;
  /** Counterparty id (supplier for purchase, customer for sales). */
  counterpartyId: string;
  /** Counterparty display name for header. */
  counterpartyName?: string;
  /** Pre-populated source items (caller provides). */
  items: ReturnSourceItem[];
}>();

const emit = defineEmits<{
  (e: 'update:modelValue', open: boolean): void;
  (e: 'success', returnOrder: ReturnOrder): void;
}>();

interface DialogRow {
  materialTypeId?: string | null;
  productTypeId?: string | null;
  itemName: string;
  unitPrice?: number | null;
  maxQuantity: number;
  unit?: string;
  unitOptions: string[];
  unitSnapshot?: SalesReturnUnitSnapshot;
  selectedUnit: string;
  lastUnit: string;
  batchNumber?: string | null;
  selected: boolean;
  quantity: number;
  reason: string;
}

const formRef = ref<FormInstance>();
const submitting = ref(false);
const requestId = ref('');

const form = ref<{
  returnDate: string;
  withGoods: boolean;
  // fool-proof-design Rule 3: reasonCategory must live on the el-form `:model` object
  // (not a sibling ref) — el-form-item's prop="reasonCategory" resolves against
  // `model.reasonCategory`; a standalone ref left the field's rule permanently
  // unresolved, so a stale "请选择退货原因" error never cleared after selecting.
  reasonCategory: string;
  reason: string;
  remark: string;
  items: DialogRow[];
}>({
  returnDate: toDateString(new Date()),
  withGoods: true, // default 实物退货 per customer's primary case
  reasonCategory: '',
  reason: '',
  remark: '',
  items: [],
});

const rules = {
  returnDate: [
    { required: true, get message() { return t('common.create_return.text_1607d4ba4eaf'); }, trigger: 'change' as const },
  ],
  reasonCategory: [
    { required: true, get message() { return t('common.create_return.text_4237a66da960'); }, trigger: 'change' as const },
  ],
  reason: [
    { required: true, get message() { return t('common.create_return.text_88c33593cedd'); }, trigger: 'blur' as const },
    { max: 1000, get message() { return t('common.create_return.text_117e4b80d657'); }, trigger: 'blur' as const },
  ],
  remark: [
    { max: 5000, get message() { return t('common.create_return.text_c79bda2674c6'); }, trigger: 'blur' as const },
  ],
};

// fool-proof-design Rule 3 (约束选择而非自由翻找): 退货原因改标准 enum 下拉, 选"其他"才展开
// textarea 补充说明. reasonCategory !== 其他 时, reasonCategory 本身就是提交的 reason 文本;
// 选"其他"时 form.reason 走独立 textarea (必填, 与原规则一致).
const OTHER_REASON = '其他';
function localizedReason(key: string, fallback: string): string {
  const value = t(key);
  // Keep the dialog usable while a newly introduced key is being integrated
  // into the shared locale bundles (the key itself is never user-facing).
  return value === key ? fallback : value;
}
const SALES_REASON_OPTIONS = [
  { value: '客户验收不合格', get label() { return localizedReason('common.create_return.customer_rejected_d0ab255c8037', '客户验收不合格'); } },
  { value: '包装破损', get label() { return localizedReason('common.create_return.damaged_packaging_85038944458c', '包装破损'); } },
  { value: '滞销退仓', get label() { return localizedReason('common.create_return.unsold_stock_4b3d86ab2ff7', '滞销退仓'); } },
  { value: '质量问题', get label() { return localizedReason('common.create_return.quality_issue_0f22786cfc73', '质量问题'); } },
  { value: OTHER_REASON, get label() { return localizedReason('common.create_return.other_d2909f1647e7', OTHER_REASON); } },
] as const;
// 采购退货是退回供应商；“客户验收不合格”会把责任方写反，不能复用销售原因。
const PURCHASE_REASON_OPTIONS = [
  { value: '我方验收不合格', get label() { return localizedReason('common.create_return.purchase_rejected_20261218', '我方验收不合格'); } },
  { value: '供应商质量问题', get label() { return localizedReason('common.create_return.supplier_quality_20261218', '供应商质量问题'); } },
  { value: '包装破损', get label() { return localizedReason('common.create_return.damaged_packaging_85038944458c', '包装破损'); } },
  { value: '数量或规格不符', get label() { return localizedReason('common.create_return.purchase_mismatch_20261218', '数量或规格不符'); } },
  { value: OTHER_REASON, get label() { return localizedReason('common.create_return.other_d2909f1647e7', OTHER_REASON); } },
] as const;
const reasonOptions = computed(() => isPurchaseReturn.value ? PURCHASE_REASON_OPTIONS : SALES_REASON_OPTIONS);
function onReasonCategoryChange(val: string): void {
  if (val && val !== OTHER_REASON) {
    form.value.reason = val;
  } else {
    form.value.reason = '';
  }
}

const typeLabel = computed(() =>
  props.returnType === 'PURCHASE_RETURN' ? t('common.create_return.text_efbdd19252f4') : t('common.create_return.text_08e6ba1e5529'),
);
const counterpartyLabel = computed(() =>
  props.returnType === 'PURCHASE_RETURN' ? t('common.create_return.text_033ed5945254') : t('common.create_return.text_ad4af312dbc2'),
);
// 有货退货的库存动作两个方向完全相反 (采购=扣减出厂 / 销售=入成品仓不良品区),
// 文案必须分开说, 见下方 withGoods 单选组的注释。
const isPurchaseReturn = computed(() => props.returnType === 'PURCHASE_RETURN');
// 🟡 F006 采购 audit fix (Bug 1): 之前提示"请到退货管理菜单"但侧边栏根本没有这个菜单项
// (采购侧只有 PO 行内"更多→退货"入口, 用户无处可去). 现改为指向真实存在的菜单路径
// (采购管理→采购退货 / 销售管理→销售退货, 见 menuConfig.ts). 采购侧同时补了缺失的
// 侧边栏入口 (镜像销售退货已有的入口, 见 T-RTA fix 注释).
const menuPathLabel = computed(() =>
  props.returnType === 'PURCHASE_RETURN' ? t('common.create_return.text_eeee52841572') : t('common.create_return.text_0a7a55cdf4be'),
);

const selectedRows = computed(() =>
  form.value.items.filter((i) => i.selected && i.quantity > 0),
);
const hasUnresolvedSalesUnit = computed(() =>
  !isPurchaseReturn.value && form.value.items.some((item) => !item.unit?.trim()),
);

// fool-proof-design Rule 1: 逐行判断是否超出源单数量 — 供 :class 红框/红字 + 页面级提交禁用共用.
function isRowOverflow(row: DialogRow): boolean {
  return row.selected && (isPurchaseReturn.value || row.maxQuantity > 0) && row.quantity > row.maxQuantity;
}

const hasOverflow = computed(() =>
  form.value.items.some((i) => isRowOverflow(i)),
);

const canSubmit = computed(
  () =>
    !!form.value.returnDate &&
    !!form.value.reason.trim() &&
    selectedRows.value.length > 0 &&
    !hasOverflow.value,
);

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      requestId.value = props.returnType === 'PURCHASE_RETURN' ? crypto.randomUUID() : '';
      // Reset form on open; populate items from props.
      form.value = {
        returnDate: toDateString(new Date()),
        withGoods: true,
        reasonCategory: '',
        reason: '',
        remark: '',
        items: props.items.map((it) => ({
          materialTypeId: it.materialTypeId ?? null,
          productTypeId: it.productTypeId ?? null,
          itemName: it.itemName,
          unitPrice: it.unitPrice ?? null,
          maxQuantity: it.unitSnapshot
            ? returnQuantityLimitInSelectedUnit(it.maxQuantity, it.unit || it.unitSnapshot.sourceUnit, it.unitSnapshot)
            : it.maxQuantity,
          unit: it.unit,
          unitOptions: it.unitOptions?.length ? it.unitOptions : (it.unit ? [it.unit] : []),
          unitSnapshot: it.unitSnapshot,
          selectedUnit: it.unit || '',
          lastUnit: it.unit || '',
          batchNumber: it.batchNumber ?? null,
          // Default: all rows with positive max are pre-selected at full qty
          selected: it.maxQuantity > 0,
          quantity: it.maxQuantity,
          reason: '',
        })),
      };
      void nextTick(() => formRef.value?.clearValidate());
    }
  },
  { immediate: true },
);

function close(): void {
  if (submitting.value) return;
  emit('update:modelValue', false);
}

function onSalesUnitChange(row: DialogRow, previousUnit: string): void {
  if (!row.unitSnapshot || !row.selectedUnit || row.selectedUnit === previousUnit) return;
  const sourceMax = previousUnit === row.unitSnapshot.sourceUnit
    ? row.maxQuantity
    : returnQuantityInSourceUnit(row.maxQuantity, previousUnit, row.unitSnapshot);
  if (sourceMax == null) return;
  row.maxQuantity = returnQuantityLimitInSelectedUnit(sourceMax, row.selectedUnit, row.unitSnapshot);
  const sourceQuantity = previousUnit === row.unitSnapshot.sourceUnit
    ? row.quantity
    : returnQuantityInSourceUnit(row.quantity, previousUnit, row.unitSnapshot);
  row.quantity = sourceQuantity == null
    ? row.maxQuantity
    : Math.min(returnQuantityLimitInSelectedUnit(sourceQuantity, row.selectedUnit, row.unitSnapshot), row.maxQuantity);
  row.lastUnit = row.selectedUnit;
}

async function handleSubmit(): Promise<void> {
  if (!canSubmit.value || submitting.value) return;
  if (formRef.value) {
    try {
      await formRef.value.validate();
    } catch {
      return;
    }
  }

  // R1 boundary check (defense-in-depth — UI already disables submit).
  // sticky (duration:0 + showClose): 别让绕开 UI 的最后防线消息一闪而过.
  for (const it of selectedRows.value) {
    if ((isPurchaseReturn.value || it.maxQuantity > 0) && it.quantity > it.maxQuantity) {
      ElMessage({
        type: 'error',
        duration: 0,
        showClose: true,
        message: t('common.create_return.text_b0f9fa9cd4fa', { itemName: it.itemName, quantity: it.quantity, maxQuantity: it.maxQuantity }),
      });
      return;
    }
  }

  // Validation is asynchronous: a second click may have entered before it resolved.
  if (submitting.value || !props.modelValue) return;
  submitting.value = true;
  try {
    const itemsPayload: CreateReturnOrderItemRequest[] = selectedRows.value.map(
      (it) => ({
        materialTypeId: it.materialTypeId || undefined,
        productTypeId: it.productTypeId || undefined,
        itemName: it.itemName,
        quantity: it.unitSnapshot && it.selectedUnit !== it.unitSnapshot.sourceUnit
          ? (returnQuantityInSourceUnit(it.quantity, it.selectedUnit, it.unitSnapshot) ?? it.quantity)
          : it.quantity,
        unitPrice: it.unitPrice ?? undefined,
        batchNumber: it.batchNumber || undefined,
        reason: it.reason || undefined,
      }),
    );

    const created = await createReturnOrder(props.factoryId, {
      ...(isPurchaseReturn.value ? { requestId: requestId.value } : {}),
      returnType: props.returnType,
      counterpartyId: props.counterpartyId,
      sourceOrderId: props.sourceOrderId,
      returnDate: form.value.returnDate,
      reason: form.value.reason,
      remark: form.value.remark,
      withGoods: form.value.withGoods,
      items: itemsPayload,
    });

    ElMessage.success(created.status === 'DRAFT'
      ? t('common.create_return.text_66bc7eda53d6', { returnNumber: created.returnNumber, menuPath: menuPathLabel.value })
      : t('common.create_return.text_68c693d88560', { returnNumber: created.returnNumber, menuPath: menuPathLabel.value }));
    emit('success', created);
    emit('update:modelValue', false);
  } catch (e: unknown) {
    // axios interceptor already shows error toast; only swallow + log
    // unexpected throws (e.g. network) so we don't pop a duplicate.
    const msg = e instanceof Error ? e.message : '创建退货单失败';
    // Don't double-toast — interceptor handles ApiError; only fall back if
    // the message looks like a generic Error (e.g. network).
    if (!msg.includes('退货')) {
      ElMessage.error(msg);
    }
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="t('common.create_return.text_db4dee3f7345', { type: typeLabel })"
    width="820px"
    :close-on-click-modal="false"
    :show-close="!submitting"
    destroy-on-close
    @update:model-value="close"
  >
    <!-- 防呆 R2: header shows source + counterparty context. -->
    <el-alert
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="t('common.create_return.text_c401b0541759', { order: sourceOrderNumber || sourceOrderId, counterpartyLabel: counterpartyLabel, counterparty: counterpartyName || counterpartyId })"
      :description="isPurchaseReturn ? t('common.create_return.text_4d32c4647371', { menuPath: menuPathLabel }) : t('common.create_return.text_7eda7fce0eb3', { menuPath: menuPathLabel })"
    />

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-width="100px"
    >
      <!-- T-RTA #571: withGoods 分支决定后端 AR 冲减 + 库存动作时机.
           🔴 2026-08-19: 原文案两处都写「库存入库总仓」, 而实际行为与它不一致 ——
           销售退货落的是成品仓的【不良品】(status=DEFECTIVE, 所有 `status='AVAILABLE'`
           的销售/调拨/生产选择器都查不到它), 采购退货则是从原料仓【扣减】(货离厂退供应商)。
           说「入库总仓」会让用户去成品可用库存里找那批货, 找不到就报「说会退回却没有」。
           ⇒ 两个分支分别说实话, 并且把「不能直接再卖」这一层讲出来。 -->
      <el-form-item :label="t('common.create_return.text_14692eb1e9db')" required>
        <el-radio-group v-model="form.withGoods">
          <el-radio :value="true">
            {{ isPurchaseReturn ? t('common.create_return.text_bcc76a74148b')
              : t('common.create_return.text_c13e37b8acbe') }}
          </el-radio>
          <el-radio :value="false">{{ t('common.create_return.refund_without_goods_20261218') }}</el-radio>
        </el-radio-group>
        <div class="hint-text">
          <span v-if="form.withGoods && isPurchaseReturn">
            {{ t('common.create_return.text_4d29d13eefd2') }}
          </span>
          <span v-else-if="form.withGoods">
            {{ t('common.create_return.text_627bc207eaab') }}
          </span>
          <span v-else>{{ t('common.create_return.text_2af35d6a6ac3') }}</span>
        </div>
      </el-form-item>

      <el-row :gutter="16">
        <el-col :span="12">
          <el-form-item :label="t('common.create_return.text_2934964f31bf')" prop="returnDate">
            <el-date-picker
              v-model="form.returnDate"
              type="date"
              value-format="YYYY-MM-DD"
              style="width: 100%"
            />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item :label="t('common.create_return.text_a71b520d3f49')" prop="reasonCategory">
            <el-select
              v-model="form.reasonCategory"
              :placeholder="t('common.create_return.text_4237a66da960')"
              style="width: 100%"
              @change="onReasonCategoryChange"
            >
              <el-option v-for="opt in reasonOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
            </el-select>
          </el-form-item>
        </el-col>
      </el-row>

      <!-- fool-proof-design Rule 3: 选"其他"才展开自由文本, 其余标准分类不产生无统计价值的自由文本 -->
      <el-form-item v-if="form.reasonCategory === OTHER_REASON" :label="t('common.create_return.text_2df494d504aa')" prop="reason">
        <el-input
          v-model="form.reason"
          type="textarea"
          :rows="2"
          :placeholder="t('common.create_return.text_ef79a248861c')"
          maxlength="500"
          show-word-limit
        />
      </el-form-item>

      <el-form-item :label="t('common.create_return.text_daede9881787')" prop="remark">
        <el-input
          v-model="form.remark"
          type="textarea"
          :rows="2"
          maxlength="1000"
          show-word-limit
        />
      </el-form-item>

      <el-divider content-position="left">{{ t('common.create_return.text_4c97d2b42172') }}</el-divider>

      <el-alert
        v-if="hasUnresolvedSalesUnit"
        type="warning"
        show-icon
        :closable="false"
        :title="t('common.create_return.sales_unit_pending_20261218')"
        style="margin-bottom: 12px"
      />

      <el-table
        :data="form.items"
        border
        size="small"
        :empty-text="t('common.create_return.text_ffac956d8c97')"
      >
        <el-table-column width="50" align="center">
          <template #default="{ row }">
            <el-checkbox v-model="row.selected" />
          </template>
        </el-table-column>
        <el-table-column
          :label="t('common.create_return.text_7d432cf3863b')"
          min-width="180"
          show-overflow-tooltip
        >
          <template #default="{ row }">{{ row.itemName }}</template>
        </el-table-column>
        <el-table-column :label="t('common.create_return.text_95688379f417')" width="125">
          <template #default="{ row }">
            <el-select v-if="row.unitOptions.length > 1" v-model="row.selectedUnit" size="small" style="width: 110px" @change="() => onSalesUnitChange(row, row.lastUnit)">
              <el-option v-for="unit in row.unitOptions" :key="unit" :label="unit" :value="unit" />
            </el-select>
            <span v-else>{{ row.selectedUnit || t('common.create_return.sales_unit_pending_short_20261218') }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="isPurchaseReturn ? t('common.create_return.text_56eb0ea57338') : t('common.create_return.text_e9ecf43da506')" width="110" align="right">
          <template #default="{ row }">{{ row.maxQuantity }}</template>
        </el-table-column>
        <el-table-column :label="t('common.create_return.text_81df29c6599f')" width="160">
          <template #default="{ row }">
            <!-- fool-proof-design Rule 1 (block-not-clamp fix): 不绑定 el-input-number 的 :max —
                 ElementPlus InputNumber 会在每次按键时把 modelValue 静默 clamp 回 max (见
                 procurement/receives/list.vue 同款修复的注释), 用户输入 15 会在还没看到红字前就被
                 悄悄吞成 10. 改为只用 :min="0" 硬下限, 超限判断交给 isRowOverflow, 真实触发红框 +
                 红字 + 页面级禁用提交 (canSubmit 已含 !hasOverflow). -->
            <el-input-number
              v-model="row.quantity"
              :min="0"
              :precision="isPurchaseReturn ? 2 : 3"
              :controls="false"
              size="small"
              style="width: 100%"
              :disabled="!row.selected"
              :class="{ 'over-limit-input': isRowOverflow(row) }"
            />
            <div v-if="row.selected && (isPurchaseReturn || row.maxQuantity > 0)" class="over-limit-hint" :class="{ 'over-limit-hint--danger': isRowOverflow(row) }">
              {{ t('common.create_return.text_00752d9c39c4', { quantity: row.maxQuantity }) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('common.create_return.text_73ea3bb32a2d')" min-width="180">
          <template #default="{ row }">
            <el-input
              v-model="row.reason"
              size="small"
              :placeholder="t('common.create_return.text_4dc0652b94e5')"
              maxlength="500"
              :disabled="!row.selected"
            />
          </template>
        </el-table-column>
      </el-table>

      <div v-if="hasOverflow" class="overflow-hint">
        {{ t('common.create_return.text_54e35f31d449') }}
      </div>
      <div v-else-if="selectedRows.length === 0" class="overflow-hint">
        {{ t('common.create_return.text_f51955294558') }}
      </div>
    </el-form>

    <template #footer>
      <el-button :disabled="submitting" @click="close">{{ t('common.create_return.text_2cd0f3be8738') }}</el-button>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="!canSubmit"
        @click="handleSubmit"
      >
        {{ t('common.create_return.text_414909797108') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint-text {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 4px;
}
.overflow-hint {
  margin-top: 8px;
  padding: 6px 10px;
  font-size: 12px;
  color: var(--el-color-warning);
  background: var(--el-color-warning-light-9);
  border-radius: 4px;
}
/* fool-proof-design Rule 1: 退货数量灰字上限提示 (正常) / 超限变红 (与 :class 前置拦截 +
   提交禁用二重防御, 无 :max 静默 clamp) */
.over-limit-hint {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  line-height: 1.4;
  margin-top: 2px;
}
.over-limit-hint--danger {
  color: var(--el-color-danger);
}
:deep(.over-limit-input .el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--el-color-danger) inset;
}
</style>
