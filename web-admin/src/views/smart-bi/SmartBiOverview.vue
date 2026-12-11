<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { useFixedBiSource } from '@/composables/useFixedBiSource';
import { smartBiPaths } from '@/router/smartBiNavigation';
import PageAiChatHost from './components/analysis/PageAiChatHost.vue';
import FixedBiSourcePage from './FixedBiSourcePage.vue';
import { useSmartBiSections } from './useSmartBiSections';

const Dashboard = defineAsyncComponent(() => import('./Dashboard.vue'));
const AnalysisOverview = defineAsyncComponent(() => import('@/views/analytics/index.vue'));
const Indicators = defineAsyncComponent(() => import('@/views/indicator-center/IndicatorCenterDashboard.vue'));
const Alerts = defineAsyncComponent(() => import('@/views/analytics/AlertDashboard.vue'));
const Reports = defineAsyncComponent(() => import('@/views/analytics/ai-reports/index.vue'));
const route = useRoute();
const canSee = useSmartBiSections();
const auth = useAuthStore();
const factoryId = computed(() => auth.factoryId || '');
const { state } = useFixedBiSource(computed(() => auth.isFactoryViewReadOnly ? '' : factoryId.value));
const warningCount = ref<number | null>(null);
const warningLoading = ref(false);
watch([factoryId, state, () => canSee('warnings')], async ([id, source, allowed], _, onCleanup) => {
  warningCount.value = null;
  warningLoading.value = false;
  if (!id || !allowed || source !== 'native') return;
  let current = true;
  onCleanup(() => { current = false; });
  warningLoading.value = true;
  try {
    const response = await get<{ activeCount?: number }>(`/${id}/alerts/summary`);
    const count = response?.success ? response.data?.activeCount : undefined;
    if (current && typeof count === 'number' && Number.isSafeInteger(count) && count >= 0) {
      warningCount.value = count;
    }
  } catch {
    // The summary explicitly shows that the count was unavailable.
  } finally {
    if (current) warningLoading.value = false;
  }
}, { immediate: true });

watch(() => route.query.focus, async (focus) => {
  if (focus !== 'report' && focus !== 'warnings') return;
  await nextTick();
  document.getElementById(`bi-${focus}`)?.scrollIntoView({ block: 'start' });
}, { immediate: true, flush: 'post' });
</script>

<template>
  <PageAiChatHost>
    <div class="bi-overview">
      <h1>{{ t('nav.menu.smartbi_overview') }}</h1>
      <FixedBiSourcePage shared-ai-host v-if="canSee('dashboard') || canSee('overview') || canSee('indicators')"
        :page="canSee('dashboard') && canSee('overview') ? 'summary' : canSee('dashboard') ? 'dashboard' : canSee('overview') ? 'overview' : 'indicator'">
        <Dashboard v-if="canSee('dashboard')" />
        <AnalysisOverview v-if="canSee('overview')" />
        <Indicators v-if="canSee('indicators')" />
      </FixedBiSourcePage>
      <el-card v-if="canSee('warnings')" id="bi-warnings" shadow="never">
        <template #header>{{ t('common.smartBiNav.warningSummary') }}</template>
        <p>{{ t('common.smartBiNav.productionAlert') }} · {{ warningLoading ? t('common.smartBiNav.countLoading') : warningCount === null ? t('common.smartBiNav.countUnavailable') : t('common.smartBiNav.warningCount', { count: warningCount }) }}</p>
        <router-link v-if="route.query.focus !== 'warnings'"
          :to="{ path: smartBiPaths.overview, query: { ...route.query, focus: 'warnings' } }">{{ t('common.smartBiNav.warningDetails') }}</router-link>
        <FixedBiSourcePage shared-ai-host v-else page="alerts"><Alerts /></FixedBiSourcePage>
        <p v-if="canSee('quality')"><router-link
          :to="{ path: smartBiPaths.production, query: { ...route.query, tab: 'quality' } }">{{ t('common.smartBiNav.qualityAnalysis') }}</router-link> · {{ t('common.smartBiNav.countUnavailable') }}</p>
        <p v-if="canSee('cost-exceptions')"><router-link
          :to="{ path: smartBiPaths.production, query: { ...route.query, tab: 'cost-exceptions' } }">{{ t('common.smartBiNav.costExceptions') }}</router-link> · {{ t('common.smartBiNav.countUnavailable') }}</p>
      </el-card>
      <section v-if="canSee('report')" id="bi-report">
        <Reports v-if="route.query.reportId" />
        <FixedBiSourcePage shared-ai-host v-else page="report"><Reports /></FixedBiSourcePage>
      </section>
    </div>
  </PageAiChatHost>
</template>

<style scoped>
.bi-overview { display: grid; gap: 16px; }
.bi-overview :is(h1, p) { margin-block: 0 12px; }
</style>
