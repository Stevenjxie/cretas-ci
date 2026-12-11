<script setup lang="ts">
import { computed, provide, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { explicitNativeBiSource, useFixedBiSource } from '@/composables/useFixedBiSource';
import { resolveProductionAnalysisTab, canSeeFactoryTypeGatedTabs } from '@/views/production/productionAnalysisTab';
import { businessKpiQuery, resolveBusinessAnalysisTab, resolveBusinessKpiSection } from './businessAnalysisTab';
import BlacklakeFixedBoard from './BlacklakeFixedBoard.vue';
import PageAiChatHost from './components/analysis/PageAiChatHost.vue';
import type { FixedBiModule } from './blacklakeFixedBi';
import { useT } from '@/i18n-pilot/useT';

const props = defineProps<{ page: FixedBiModule | 'business' | 'productionHub'; sharedAiHost?: boolean }>();
const { t } = useT();
const nativeHost = computed(() => props.sharedAiHost ? 'div' : PageAiChatHost);
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const permission = usePermissionStore();
// 黑湖页的统一「问 AI」按钮：无数据分析模块权限的账号不挂宿主，按钮就不出现
const blacklakeAiHost = computed(() => (!props.sharedAiHost && permission.canAccessSmartBI()) ? PageAiChatHost : 'div');
const factoryId = computed(() => auth.isFactoryViewReadOnly ? '' : auth.factoryId || '');
const { state, overview, period, reload } = useFixedBiSource(factoryId);
const nativeSelected = ref(false);
watch(factoryId, () => { nativeSelected.value = false; }, { flush: 'sync' });
provide(explicitNativeBiSource, computed(() => nativeSelected.value || state.value === 'native'));

const businessTabs = [
  { key: 'finance', labelKey: 'common.blacklakeFixed.module.finance' }, { key: 'sales', labelKey: 'common.blacklakeFixed.module.sales' },
  { key: 'trend', labelKey: 'common.blacklakeFixed.module.trend' }, { key: 'kpi', labelKey: 'common.blacklakeFixed.tab.kpi' },
];
const productionTabs = [
  { key: 'data-analysis', labelKey: 'common.blacklakeFixed.module.production', module: 'production' },
  { key: 'bom-achievement', labelKey: 'common.blacklakeFixed.module.bom', module: 'bom' },
  { key: 'process-io', labelKey: 'common.blacklakeFixed.module.process', module: 'process' },
  { key: 'labor-efficiency', labelKey: 'common.blacklakeFixed.module.labor', module: 'labor' },
  { key: 'workshop-report', labelKey: 'common.blacklakeFixed.module.workshop', module: 'workshop' },
  { key: 'yield-cost', labelKey: 'common.blacklakeFixed.tab.yieldCost', module: 'cost' },
] as const;
const visibleProductionTabs = computed(() => canSeeFactoryTypeGatedTabs(auth.factoryType)
  ? productionTabs : productionTabs.slice(0, 4));
const businessTab = computed(() => resolveBusinessAnalysisTab(route.query));
const productionTab = computed(() => resolveProductionAnalysisTab(
  { tab: route.query.tab || 'data-analysis' }, auth.factoryType, true,
));
const kpiSection = computed(() => resolveBusinessKpiSection(route.query));
const selectedModule = computed<FixedBiModule>(() => {
  if (props.page === 'business') return businessTab.value === 'kpi' ? kpiSection.value : businessTab.value;
  if (props.page === 'productionHub') return productionTabs.find(tab => tab.key === productionTab.value)?.module ?? 'production';
  return props.page;
});
function selectTab(tab: string | number) {
  void router.replace({ query: { ...route.query, tab: String(tab), section: undefined, sub: undefined }, hash: route.hash });
}
function selectKpi(sub: string | number) {
  void router.replace({ query: { ...route.query, ...businessKpiQuery(sub) }, hash: route.hash });
}
</script>

<template>
  <div v-if="state === 'pending'" role="status">{{ t('common.blacklakeFixed.source.checking') }}</div>
  <el-alert v-else-if="state === 'failed'" type="error" :closable="false" show-icon>
    <template #title>{{ t('common.blacklakeFixed.source.failed') }}</template>
    <el-button size="small" @click="reload">{{ t('common.blacklakeFixed.source.retry') }}</el-button>
  </el-alert>
  <!-- Keep the controls and board inside a single workspace content root. -->
  <component :is="blacklakeAiHost" v-else-if="state === 'blacklake'">
    <div class="bi-source-control" data-testid="fixed-bi-source">
      <el-radio-group v-model="nativeSelected" :aria-label="t('common.blacklakeFixed.source.label')">
        <el-radio-button :value="false">{{ t('common.blacklakeFixed.source.blacklake') }}</el-radio-button>
        <el-radio-button :value="true">{{ t('common.blacklakeFixed.source.native') }}</el-radio-button>
      </el-radio-group>
      <span v-if="nativeSelected">{{ t('common.blacklakeFixed.source.nativeHelp') }}</span>
      <span v-else>{{ t('common.blacklakeFixed.source.blacklakeHelp') }}</span>
    </div>
    <template v-if="!nativeSelected">
      <template v-if="page === 'business'">
        <el-tabs data-tour="business.tabs" :model-value="businessTab" @tab-change="selectTab">
          <el-tab-pane v-for="tab in businessTabs" :key="tab.key" :name="tab.key">
            <template #label>
              <span v-if="tab.key === 'trend'" data-tour="business.trend">{{ t(tab.labelKey) }}</span>
              <span v-else-if="tab.key === 'kpi'" data-tour="business.kpi">{{ t(tab.labelKey) }}</span>
              <span v-else>{{ t(tab.labelKey) }}</span>
            </template>
          </el-tab-pane>
        </el-tabs>
        <el-radio-group v-if="businessTab === 'kpi'" class="bi-source-control"
          :model-value="kpiSection" :aria-label="t('common.blacklakeFixed.source.kpiGroup')" @change="selectKpi">
          <el-radio-button value="kpi">{{ t('common.blacklakeFixed.module.kpi') }}</el-radio-button>
          <el-radio-button value="indicator">{{ t('common.blacklakeFixed.module.indicator') }}</el-radio-button>
          <el-radio-button value="factory">{{ t('common.blacklakeFixed.module.factory') }}</el-radio-button>
        </el-radio-group>
      </template>
      <el-tabs v-if="page === 'productionHub'" :model-value="productionTab" @tab-change="selectTab">
        <el-tab-pane v-for="tab in visibleProductionTabs" :key="tab.key" :name="tab.key" :label="t(tab.labelKey)" />
      </el-tabs>
      <!-- AI 存档报告按本系统的销售、财务、库存生成；黑湖厂在黑湖页签看黑湖报告板，存档留在「本系统」。 -->
      <p v-if="page === 'report'" class="bi-report-archive-note" data-testid="report-archive-note">{{ t('common.blacklakeFixed.source.reportArchiveNative') }}</p>
      <BlacklakeFixedBoard :factory-id="factoryId" :module="selectedModule" :default-period="period" :overview="overview" />
    </template>
    <!-- 本系统数据页统一挂「问 AI」抽屉 (B525)；黑湖固定看板自带对话分析，不重复挂 -->
    <component :is="nativeHost" v-else><slot :hasExternalSource="true" /></component>
  </component>
  <component :is="nativeHost" v-else><slot :hasExternalSource="false" /></component>
</template>

<style scoped>
.bi-source-control { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 16px; margin-bottom: 14px; }
.bi-source-control span { color: var(--el-text-color-secondary); font-size: 13px; }
.bi-report-archive-note { margin: 0 0 12px; color: var(--el-text-color-secondary); font-size: 13px; }
</style>
