<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
/**
 * ForwardShareDialog — 转发 / 分享链接对话框 (PR #872 follow-up to #860).
 *
 * Steve 2026-05-18 decision: NO email service. Backend generates the URL,
 * frontend copies it to clipboard via navigator.clipboard.writeText.
 *
 * Two-stage UX:
 *   1. Configure stage — pick expiry (radio: 7/30/90/permanent, default 30)
 *      + toggle 价格 (switch, default ON) → "生成链接" button.
 *   2. Result stage — show readonly URL + copy button + expiry display.
 *
 * Props are typed and reactive; v-model:visible drives ElDialog open state.
 *
 * 防呆 Rule 2 (context): dialog header shows entity type + label (order #).
 * 防呆 Rule 4 (idempotent-friendly): each click of "生成链接" creates a new
 *   token row (intentional — admin may want multiple shares with different
 *   expiry / price settings). 后端会写 N 行但不报错.
 */
import { ref, computed, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { CopyDocument, Link } from '@element-plus/icons-vue';
import {
  createShareLink,
  type ShareLinkEntityType,
  type ShareLinkResponse,
} from '@/api/shareLink';

const { t: localize } = useT();

const props = defineProps<{
  visible: boolean;
  factoryId: string;
  entityType: ShareLinkEntityType;
  entityId: string;
  /** Display label, e.g. 订单编号. */
  entityLabel?: string;
  /** Friendly type name e.g. "采购单" / "销售订单". */
  entityTypeLabel?: string;
}>();

const emit = defineEmits<{
  (e: 'update:visible', open: boolean): void;
}>();

const dialogVisible = computed({
  get: () => props.visible,
  set: (v: boolean) => emit('update:visible', v),
});

const headerLabel = computed(() => {
  const t = props.entityTypeLabel || (props.entityType === 'PurchaseOrder' ? localize('common.forwardsharedialog.text_d38021f36b77') : localize('common.forwardsharedialog.text_68bd4b5a1bf2'));
  return props.entityLabel ? localize('common.forwardsharedialog.text_2a67b5a1634a', { type: t, label: props.entityLabel }) : localize('common.forwardsharedialog.text_b798359eedf0', { type: t });
});

// Configure stage state
type ExpiryPreset = 7 | 30 | 90 | 0; // 0 = 永久
const expiryDays = ref<ExpiryPreset>(30);
const includePrice = ref(true);
const submitting = ref(false);

// Result stage state
const result = ref<ShareLinkResponse | null>(null);

function resetState(): void {
  expiryDays.value = 30;
  includePrice.value = true;
  submitting.value = false;
  result.value = null;
}

// Reset state whenever dialog re-opens (so a 2nd share doesn't show stale URL).
watch(
  () => props.visible,
  (open) => {
    if (open) {
      resetState();
    }
  }
);

async function generateLink(): Promise<void> {
  if (!props.factoryId || !props.entityId) {
    ElMessage.error(localize('common.forwardsharedialog.text_82fce1d54e73'));
    return;
  }
  submitting.value = true;
  try {
    const res = await createShareLink(props.factoryId, {
      entityType: props.entityType,
      entityId: props.entityId,
      expiresDays: expiryDays.value,
      includePrice: includePrice.value,
    });
    result.value = res;
    ElMessage.success(localize('common.forwardsharedialog.text_225ea2f598aa'));
  } catch (e: unknown) {
    const msg = e instanceof Error ? e.message : localize('common.forwardsharedialog.text_598c0cd36b0f');
    ElMessage.error(msg);
  } finally {
    submitting.value = false;
  }
}

async function copyUrl(): Promise<void> {
  if (!result.value?.url) return;
  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(result.value.url);
      ElMessage.success(localize('common.forwardsharedialog.text_2f7602ddf50b'));
    } else {
      // Fallback: legacy approach for non-secure / older browsers
      const ta = document.createElement('textarea');
      ta.value = result.value.url;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
      ElMessage.success(localize('common.forwardsharedialog.text_2f7602ddf50b'));
    }
  } catch (e: unknown) {
    const msg = e instanceof Error ? e.message : localize('common.forwardsharedialog.text_e26f03b0e822');
    ElMessage.warning(msg);
  }
}

function formatExpiry(iso: string | null, permanent: boolean): string {
  if (permanent || !iso) return localize('common.forwardsharedialog.text_2c60316d5ea6');
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    const hh = String(d.getHours()).padStart(2, '0');
    const mm = String(d.getMinutes()).padStart(2, '0');
    return `${y}-${m}-${day} ${hh}:${mm}`;
  } catch {
    return iso;
  }
}
</script>

<template>
  <el-dialog
    v-model="dialogVisible"
    :title="headerLabel"
    width="520px"
    :close-on-click-modal="false"
    append-to-body
    destroy-on-close
  >
    <!-- Stage 1: configure -->
    <div v-if="!result" class="forward-config">
      <el-form label-width="100px">
        <el-form-item :label="localize('common.forwardsharedialog.label_2a8f59e6c737')">
          <el-radio-group v-model="expiryDays">
            <el-radio :value="7">{{ localize('common.forwardsharedialog.text_38eefacbb326') }}</el-radio>
            <el-radio :value="30">{{ localize('common.forwardsharedialog.text_84ad2952a308') }}</el-radio>
            <el-radio :value="90">{{ localize('common.forwardsharedialog.text_cb82f419192b') }}</el-radio>
            <el-radio :value="0">{{ localize('common.forwardsharedialog.text_3e71ccc89a43') }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item :label="localize('common.forwardsharedialog.label_7ecfb1893e9b')">
          <el-switch v-model="includePrice" active-text="显示" inactive-text="隐藏" />
          <div class="hint-text">
            {{ localize('common.forwardsharedialog.text_878b6d41a5f1') }}
          </div>
        </el-form-item>
      </el-form>
    </div>

    <!-- Stage 2: result -->
    <div v-else class="forward-result">
      <div class="success-banner">
        <el-icon><Link /></el-icon>
        <span>{{ localize('common.forwardsharedialog.text_b799836bf57e') }}</span>
      </div>
      <el-form label-width="100px">
        <el-form-item :label="localize('common.forwardsharedialog.label_10ba647975fe')">
          <el-input
            v-model="result.url"
            readonly
            class="url-input"
          >
            <template #append>
              <el-button :icon="CopyDocument" @click="copyUrl">{{ localize('common.forwardsharedialog.text_63d90d977348') }}</el-button>
            </template>
          </el-input>
        </el-form-item>
        <el-form-item :label="localize('common.forwardsharedialog.label_a8e5f1716600')">
          <span>{{ formatExpiry(result.expiresAt, result.permanent) }}</span>
        </el-form-item>
        <el-form-item :label="localize('common.forwardsharedialog.label_043248e6e05d')">
          <el-tag :type="includePrice ? 'success' : 'info'" size="small">
            {{ includePrice ? localize('common.forwardsharedialog.text_4e1449e7d5e5') : localize('common.forwardsharedialog.text_145219e726b8') }}
          </el-tag>
        </el-form-item>
      </el-form>
    </div>

    <template #footer>
      <div class="dialog-footer">
        <el-button @click="dialogVisible = false">
          {{ result ? localize('common.forwardsharedialog.text_3fd47edce45b') : localize('common.forwardsharedialog.text_2cd0f3be8738') }}
        </el-button>
        <el-button
          v-if="!result"
          type="primary"
          :loading="submitting"
          @click="generateLink"
        >
          {{ localize('common.forwardsharedialog.text_07cec66c22c3') }}
        </el-button>
        <el-button v-else type="primary" @click="copyUrl">
          {{ localize('common.forwardsharedialog.text_214cd7a9f55e') }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style lang="scss" scoped>
.forward-config {
  padding: 8px 0;
  .hint-text {
    font-size: 12px;
    color: #909399;
    margin-top: 4px;
    line-height: 1.4;
  }
}

.forward-result {
  padding: 8px 0;
  .success-banner {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 10px 12px;
    background: #f0f9ff;
    border-left: 3px solid #67c23a;
    border-radius: 4px;
    margin-bottom: 16px;
    font-size: 13px;
    color: #67c23a;
  }
  .url-input :deep(.el-input__inner) {
    font-family: monospace;
    font-size: 12px;
  }
}

.dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
