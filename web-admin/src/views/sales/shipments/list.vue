<script setup lang="ts">
import { CompatTabPane, CompatTabs } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import FormalDeliveries from './FormalDeliveries.vue';
import LegacyShipments from './LegacyShipments.vue';
const activeTab = ref('formal');
const auth = useAuthStore();
</script>
<template>
  <div class="shipments-page">
    <h2>{{ t('sales.shipments_list.text_adada1b9e718') }}</h2>
    <CompatTabs data-tour="sales.deliveries" v-model="activeTab">
      <CompatTabPane name="formal">
        <template #label><span data-tour="sales.formal">{{ t('sales.shipments_list.label_f6ef92f88142') }}</span></template>
        <FormalDeliveries v-if="activeTab === 'formal'" />
      </CompatTabPane>
      <CompatTabPane :label="t('sales.shipments_list.label_21bb69ccca2d')" name="legacy"><LegacyShipments v-if="activeTab === 'legacy'" :key="auth.factoryId" /></CompatTabPane>
    </CompatTabs>
  </div>
</template>
<style scoped>
.shipments-page { padding: 20px; }
h2 { margin: 0 0 16px; }
</style>
