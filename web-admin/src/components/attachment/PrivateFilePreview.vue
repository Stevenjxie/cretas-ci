<template>
  <el-dialog v-model="visible" :title="name" width="min(680px, 90vw)" @close="reset">
    <p v-if="loading" role="status">{{ t('common.attachmentlist.previewLoading') }}</p>
    <el-alert v-else-if="error" type="warning" :title="error" :closable="false" />
    <template v-else-if="url">
      <el-image
        v-if="kind === 'image'"
        :src="url"
        :alt="name"
        fit="contain"
        :preview-src-list="[url]"
        preview-teleported
        class="private-file-media"
        @error="showMediaError"
      />
      <video v-else-if="kind === 'video'" :src="url" controls class="private-file-media" @error="showMediaError" />
      <audio v-else-if="kind === 'audio'" :src="url" controls class="private-file-media" @error="showMediaError" />
      <a v-else :href="url" target="_blank" rel="noopener noreferrer">{{ t('common.attachmentlist.previewOpen') }}</a>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue';
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();
const visible = ref(false);
const loading = ref(false);
const url = ref('');
const name = ref('');
const error = ref('');
const kind = ref<'image' | 'video' | 'audio' | 'document'>('document');
let requestVersion = 0;

function reset() {
  requestVersion += 1;
  url.value = '';
  error.value = '';
  loading.value = false;
}

function showMediaError() {
  url.value = '';
  error.value = t('common.attachmentlist.previewUnavailable');
}

async function open(fileName: string, fileKind: typeof kind.value, resolveUrl: () => Promise<string>) {
  reset();
  const version = requestVersion;
  name.value = fileName;
  kind.value = fileKind;
  loading.value = true;
  visible.value = true;
  try {
    const resolved = await resolveUrl();
    if (version !== requestVersion) return;
    if (!resolved) {
      showMediaError();
      return;
    }
    url.value = resolved;
  } catch (failure: unknown) {
    if (version !== requestVersion) return;
    error.value = failure instanceof Error && failure.message
      ? failure.message : t('common.attachmentlist.previewUnavailable');
  } finally {
    if (version === requestVersion) loading.value = false;
  }
}

onBeforeUnmount(reset);
defineExpose({ open });
</script>

<style scoped>
.private-file-media {
  display: block;
  width: 100%;
  max-height: 65vh;
}
</style>
