<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { restoreAppScroll } from '@/utils/returnNavigation';
import { clearTourProgress } from '@/demo/tour/storage';
import type { Progress } from '@/demo/tour/model';
import TourPlayer from './TourPlayer.vue';

const router = useRouter();
const dialog = ref<HTMLDialogElement>();

onMounted(() => dialog.value?.showModal());
onUnmounted(() => dialog.value?.close());

async function exit(origin: Pick<Progress, 'returnTo' | 'scrollTop'>): Promise<void> {
  clearTourProgress();
  await router.replace(origin.returnTo);
  await nextTick();
  if (origin.scrollTop) await restoreAppScroll(origin.scrollTop);
}
</script>

<template>
  <dialog ref="dialog" class="module-preview" aria-labelledby="module-preview-title" @cancel.prevent>
    <TourPlayer @exit="exit" />
  </dialog>
</template>

<style scoped>
.module-preview {
  position: fixed;
  inset: 0;
  width: 100%;
  height: 100%;
  max-width: none;
  max-height: none;
  margin: 0;
  padding: 0;
  border: 0;
  overflow: hidden;
  color: var(--cs-text);
  background: var(--cs-surface);
}
</style>
