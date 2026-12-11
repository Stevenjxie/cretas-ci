<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();
import { defineAsyncComponent, nextTick, watch } from 'vue';
import { useRoute } from 'vue-router';
import PageAiChatHost from './components/analysis/PageAiChatHost.vue';
import FixedBiSourcePage from './FixedBiSourcePage.vue';
import { useSmartBiSections } from './useSmartBiSections';

const Supply = defineAsyncComponent(() => import('@/views/analytics/SupplyChainOverview.vue'));
const Price = defineAsyncComponent(() => import('@/views/warehouse/MaterialPriceTrendView.vue'));
const route = useRoute();
const canSee = useSmartBiSections();
watch(() => route.query.section, async (section) => {
  if (section !== 'inventory' && section !== 'material-price') return;
  await nextTick();
  document.getElementById(section)?.scrollIntoView({ block: 'start' });
}, { immediate: true, flush: 'post' });
</script>

<template>
  <PageAiChatHost>
    <div>
      <h1>{{ t('nav.menu.smartbi_inventory_material') }}</h1>
      <section v-if="canSee('inventory')" id="inventory">
        <FixedBiSourcePage shared-ai-host page="supply"><Supply /></FixedBiSourcePage>
      </section>
      <section v-if="canSee('material-price')" id="material-price">
        <FixedBiSourcePage shared-ai-host page="price"><Price /></FixedBiSourcePage>
      </section>
    </div>
  </PageAiChatHost>
</template>
