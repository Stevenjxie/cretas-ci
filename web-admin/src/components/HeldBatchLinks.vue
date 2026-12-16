<script setup lang="ts">
import { releaseLink, type HeldBatch } from '@/utils/finishedGoodsDisplay';
import { useT } from '@/i18n-pilot/useT';
defineProps<{ rows?: HeldBatch[]; showReason?: boolean }>();
const { t } = useT();
</script>

<template>
  <template v-for="batch in rows" :key="batch.batchId">
    <p v-if="showReason">{{ batch.reason }}</p>
    <router-link v-if="releaseLink(batch)" :to="releaseLink(batch)!" class="text-primary underline">
      {{ t('warehouse.fgStock.release') }} · {{ batch.batchNumber }}
    </router-link>
  </template>
</template>
