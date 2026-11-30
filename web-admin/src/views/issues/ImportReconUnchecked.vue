<script setup lang="ts">
import { ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import type { ReconUnchecked } from '@/api/importRecon';

const props = defineProps<{ items: ReconUnchecked[]; expandable?: boolean }>();
const shown = ref(10);
watch(() => props.items, () => { shown.value = 10; });
const { t } = useT();
const details = (item: ReconUnchecked) => [
  item.date, item.code, item.batch ? t('importRecon.lots', { lots: item.batch }) : null,
].filter(Boolean).join(' · ');
</script>

<template>
  <ul v-if="items.length" data-testid="import-recon-unchecked">
    <li v-for="(item, index) in items.slice(0, shown)" :key="index">
      <span v-if="details(item)">{{ details(item) }} · </span>
      <strong v-if="item.reason === 'MISSING_SOURCE'" data-testid="import-recon-missing-source">
        {{ t('importRecon.reason.MISSING_SOURCE') }}
      </strong>
      <span v-else>{{ t(`importRecon.reason.${item.reason}`) }}</span>
      <span v-if="item.sourceName || item.source">
        · {{ item.sourceName || t(`importRecon.source.${item.source}`) }}
      </span>
    </li>
    <li v-if="items.length > shown">
      <button v-if="expandable" type="button" @click="shown += 20">
        {{ t('importRecon.moreDays', { count: items.length - shown }) }}
      </button>
      <span v-else>{{ t('importRecon.moreDays', { count: items.length - shown }) }}</span>
    </li>
  </ul>
</template>

<style scoped>
ul { padding-inline-start: 1.25rem; overflow-wrap: anywhere; }
</style>
