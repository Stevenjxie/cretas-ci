<script setup lang="ts">
import { ref } from 'vue';
import { get } from '@/api/request';
import { ElMessage } from 'element-plus';
import PrivateFilePreview from '@/components/attachment/PrivateFilePreview.vue';
import { useT } from '@/i18n-pilot/useT';

const props = defineProps<{ factoryId: string; invoiceId: string; fileName?: string }>();
const { t } = useT();
const loading = ref(false);
const preview = ref<InstanceType<typeof PrivateFilePreview>>();

async function resolveUrl() {
  const factory = props.factoryId;
  const invoice = props.invoiceId;
  const result = await get<{ url: string }>(
    `/${encodeURIComponent(factory)}/finance/invoices/${encodeURIComponent(invoice)}/download-url`,
  );
  if (!result.success || !result.data?.url || factory !== props.factoryId || invoice !== props.invoiceId) {
    return '';
  }
  return result.data.url;
}

function openPreview() {
  void preview.value?.open(props.fileName || t('common.attachmentlist.previewOpen'), 'pdf', resolveUrl);
}

async function download() {
  if (loading.value) return;
  const target = window.open('about:blank', '_blank');
  if (!target) { ElMessage.error('请允许打开新窗口后重试下载'); return; }
  target.opener = null;
  loading.value = true;
  try {
    const url = await resolveUrl();
    if (!url) throw new Error('Invoice download unavailable');
    target.location.href = url;
  } catch {
    target.close();
    ElMessage.error('发票下载失败，请重试；仍失败时请联系管理员核对权限和附件');
  } finally { loading.value = false; }
}
</script>

<template>
  <el-button type="primary" link :loading="loading" @click="download">
    下载{{ fileName ? ` (${fileName})` : '发票PDF' }}
  </el-button>
  <el-button type="primary" link @click="openPreview">{{ t('common.attachmentlist.previewOpen') }}</el-button>
  <PrivateFilePreview :key="JSON.stringify([factoryId, invoiceId])" ref="preview" />
</template>
