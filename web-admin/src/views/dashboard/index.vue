<script setup lang="ts">
/**
 * Dashboard 主页面
 * 根据用户角色动态加载对应的 Dashboard 组件
 *
 * 角色映射:
 * - factory_super_admin → DashboardAdmin (全功能)
 * - hr_admin → DashboardHR (人事管理)
 * - dispatcher, production_manager, workshop_supervisor → DashboardProduction (生产管理)
 * - warehouse_manager → DashboardWarehouse (仓储管理)
 * - finance_manager → DashboardFinance (财务管理)
 * - 其他角色 → DashboardDefault (通用版)
 */
import { computed, defineAsyncComponent, defineComponent, h } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { navigationPermissionsReady } from '@/store/modules/navigationVisibility';
import { getDashboardComponent } from '@/components/dashboard';
import PendingApprovalsWidget from '@/components/dashboard/PendingApprovalsWidget.vue';
import PendingTransferConfirmWidget from '@/components/dashboard/PendingTransferConfirmWidget.vue';
import BlacklakeProductionOverview from '@/components/dashboard/BlacklakeProductionOverview.vue';
import { useBlacklakeOverview } from '@/composables/useBlacklakeOverview';

const authStore = useAuthStore();
const permission = usePermissionStore();
// A same-factory login can leave both factoryId and analytics access unchanged.
// Suspend the overview (and cancel its previous watch) until the snapshot matches.
const overviewFactory = computed(() => {
  if (authStore.isFactoryViewReadOnly) return '';
  const factoryId = authStore.factoryId;
  return navigationPermissionsReady({
    actorId: String(authStore.user?.id || ''),
    factoryId,
    factoryType: authStore.factoryType,
    role: authStore.currentRole,
    isPlatform: authStore.isPlatform,
  }, permission) ? factoryId : null;
});
const accountScope = computed(() => JSON.stringify([authStore.user?.id, authStore.currentRole]));
const pendingScope = computed(() => JSON.stringify([authStore.factoryId, accountScope.value]));
const { data, cost, error, costError, costLoading, showNative } = useBlacklakeOverview(
  overviewFactory,
  computed(() => permission.canRead('analytics')),
  accountScope,
);

// 获取当前角色对应的 Dashboard 组件名称（含工厂类型覆盖）
const dashboardComponentName = computed(() => {
  return getDashboardComponent(authStore.currentRole, authStore.factoryType);
});

const asyncOpts = (loader: () => Promise<{ default: ReturnType<typeof defineComponent> }>) => defineAsyncComponent({
  loader,
  loadingComponent: { render: () => h('div', { style: 'text-align:center;padding:60px;color:#7A8599' }, '加载中...') },
  errorComponent: { render: () => h('div', { style: 'text-align:center;padding:60px;color:#FF5630' }, '加载失败，请刷新页面') },
  delay: 200,
  timeout: 15000,
});

// 动态组件映射
const dashboardComponents = {
  DashboardAdmin: asyncOpts(() => import('@/components/dashboard/DashboardAdmin.vue')),
  DashboardHR: asyncOpts(() => import('@/components/dashboard/DashboardHR.vue')),
  DashboardProduction: asyncOpts(() => import('@/components/dashboard/DashboardProduction.vue')),
  DashboardWarehouse: asyncOpts(() => import('@/components/dashboard/DashboardWarehouse.vue')),
  DashboardFinance: asyncOpts(() => import('@/components/dashboard/DashboardFinance.vue')),
  DashboardDefault: asyncOpts(() => import('@/components/dashboard/DashboardDefault.vue')),
};

// 获取当前角色对应的组件
const CurrentDashboard = computed(() => {
  const componentName = dashboardComponentName.value as keyof typeof dashboardComponents;
  return dashboardComponents[componentName] || dashboardComponents.DashboardDefault;
});

const displaysProduction = computed(() => ['DashboardAdmin', 'DashboardProduction', 'DashboardDefault']
  .includes(dashboardComponentName.value));
const requiresAccountScope = computed(() => displaysProduction.value
  || ['DashboardFinance', 'DashboardWarehouse'].includes(dashboardComponentName.value));
const productionDashboardProps = computed(() => displaysProduction.value ? { showNativeProduction: showNative.value } : {});
</script>

<template>
  <div class="dashboard-container">
    <BlacklakeProductionOverview v-bind="{ data, cost, error, costError, costLoading }" />
    <!-- 两个待办组件仅在挂载时加载，切换身份时一起重建，避免旧响应写入新账号的视图。 -->
    <template v-if="overviewFactory !== null">
      <PendingApprovalsWidget :key="'approvals-' + pendingScope" />
      <!-- 同厂调拨审批通过后还需确认入库，组件内部按仓储角色和超管权限显示。 -->
      <PendingTransferConfirmWidget :key="'transfers-' + pendingScope" />
    </template>
    <!-- Native dashboards fetch on mount and retain their own account data. -->
    <component
      v-if="!requiresAccountScope || overviewFactory !== null"
      :is="CurrentDashboard"
      :key="requiresAccountScope ? accountScope : undefined"
      v-bind="productionDashboardProps"
    />
  </div>
</template>

<style lang="scss" scoped>
.dashboard-container {
  min-height: calc(100vh - 144px);
}
</style>
