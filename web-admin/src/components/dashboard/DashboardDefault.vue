<script setup lang="ts">
withDefaults(defineProps<{ showNativeProduction?: boolean }>(), { showNativeProduction: true });
import { CS_TOKENS } from '@/styles/csTokens'
/**
 * 默认 Dashboard
 * 适用角色: viewer, quality_manager, procurement_manager, sales_manager, equipment_admin 等
 * 特点: 通用简洁版，根据权限显示可访问模块
 */
import { ref, onMounted, computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';
import type { DashboardOverview } from '@/types/api';
import ClayIllustration from '@/components/common/ClayIllustration.vue';
import { i18n } from '@/i18n';
import { roleDisplayName } from '@/utils/roleDisplay';
import {
  House, TrendCharts, Box, Checked, ShoppingCart,
  Goods, User, Monitor, Money, Setting
} from '@element-plus/icons-vue';

const { t } = i18n.global;
const router = useRouter();
const authStore = useAuthStore();
const roleName = computed(() => roleDisplayName(authStore.currentRole, authStore.roleMetadata?.displayName));
const permissionStore = usePermissionStore();

const loading = ref(false);
const overview = ref<DashboardOverview | null>(null);
const factoryId = computed(() => authStore.factoryId);

// 模块配置
const moduleConfig = [
  { key: 'dashboard', title: () => t('common.homeDash.module.dashboard'), icon: House, route: '/dashboard', color: CS_TOKENS.primary },
  { key: 'production', title: () => t('common.homeDash.module.production'), icon: TrendCharts, route: '/production/batches', color: '#67c23a' },
  { key: 'warehouse', title: () => t('common.homeDash.module.warehouse'), icon: Box, route: '/warehouse/materials', color: '#e6a23c' },
  { key: 'quality', title: () => t('common.homeDash.module.quality'), icon: Checked, route: '/quality/inspections?view=records', color: '#f56c6c' },
  { key: 'procurement', title: () => t('common.homeDash.module.procurement'), icon: ShoppingCart, route: '/procurement/suppliers', color: '#909399' },
  { key: 'sales', title: () => t('common.homeDash.module.sales'), icon: Goods, route: '/sales/customers', color: '#b88230' },
  { key: 'hr', title: () => t('common.homeDash.module.hr'), icon: User, route: '/hr/employees', color: '#7b5ba6' },
  { key: 'equipment', title: () => t('common.homeDash.module.equipment'), icon: Monitor, route: '/equipment/list', color: '#5b8ff9' },
  { key: 'finance', title: () => t('common.homeDash.module.finance'), icon: Money, route: '/finance/costs', color: '#5ad8a6' },
  { key: 'system', title: () => t('common.homeDash.module.system'), icon: Setting, route: '/system/users', color: '#5d7092' }
];

// 可访问的模块
const accessibleModules = computed(() => {
  return moduleConfig.filter(m => {
    if (m.key === 'dashboard') return false; // 排除首页本身
    return permissionStore.canAccess(m.key as import('@/store/modules/permission').ModuleName);
  });
});

const illustratedModules = new Set(['production', 'warehouse', 'quality', 'procurement', 'sales', 'finance']);

onMounted(async () => {
  await loadOverviewData();
});

async function loadOverviewData() {
  if (!factoryId.value) return;

  loading.value = true;
  try {
    const response = await get<DashboardOverview>(`/${factoryId.value}/reports/dashboard/overview`);
    if (response.success) {
      overview.value = response.data;
    }
  } catch (error) {
    console.error('Failed to load overview:', error);
  } finally {
    loading.value = false;
  }
}

function navigateTo(route: string) {
  router.push(route);
}

function isReadOnly(module: string): boolean {
  return permissionStore.getPermissionLevel(module as import('@/store/modules/permission').ModuleName) === 'r';
}

// 获取权限标签
function getPermissionLabel(module: string): string {
  const permission = permissionStore.getPermissionLevel(module as import('@/store/modules/permission').ModuleName);
  if (permission === 'rw') return t('common.homeDash.perm.rw');
  if (permission === 'r') return t('common.homeDash.perm.r');
  if (permission === 'w') return t('common.homeDash.perm.w');
  return '-';
}
</script>

<template>
  <div class="dashboard-default" v-loading="loading">
    <!-- 欢迎区 -->
    <div class="welcome-section">
      <div class="welcome-info">
        <h1>{{ t('common.homeDash.welcome', { name: authStore.user?.fullName || authStore.user?.username }) }}</h1>
        <p>
          <el-tag :type="authStore.userLevel <= 10 ? 'danger' : 'info'" size="small">
            {{ roleName }}
          </el-tag>
          <span class="factory-info">{{ t('common.homeDash.factoryLabel', { id: factoryId }) }}</span>
        </p>
      </div>
    </div>

    <!-- 可访问模块 -->
    <el-card class="modules-card">
      <template #header>
        <span>{{ t('common.homeDash.modulesTitle') }}</span>
      </template>
      <div class="modules-grid">
        <div
          v-for="module in accessibleModules"
          :key="module.key"
          class="module-item"
          @click="navigateTo(module.route)"
        >
          <ClayIllustration v-if="authStore.factoryType === 'FACTORY' && illustratedModules.has(module.key)"
            :name="`module-${module.key}`" :width="96" :height="72" />
          <el-icon v-else :size="36" :style="{ color: module.color }">
            <component :is="module.icon" />
          </el-icon>
          <span class="module-title">{{ module.title() }}</span>
          <el-tag size="small" :type="isReadOnly(module.key) ? 'info' : 'success'">
            {{ getPermissionLabel(module.key) }}
          </el-tag>
        </div>
      </div>
      <el-empty v-if="accessibleModules.length === 0" :description="t('common.homeDash.noModules')" />
    </el-card>

    <!-- 概览数据 (如果有权限) -->
    <el-row :gutter="20" v-if="overview">
      <el-col :xs="24" :md="12">
        <el-card>
          <template #header>
            <span>{{ t('common.homeDash.todayOverview') }}</span>
          </template>
          <div class="overview-content">
            <div class="overview-item" v-if="showNativeProduction && permissionStore.canAccess('production')">
              <span class="label">{{ t('common.homeDash.todayOutput') }}</span>
              <span class="value">{{ overview.todayOutput ?? '-' }} kg</span>
            </div>
            <div class="overview-item" v-if="showNativeProduction && permissionStore.canAccess('production')">
              <span class="label">{{ t('common.homeDash.completedBatches') }}</span>
              <span class="value">{{ overview.completedBatches ?? '-' }} {{ t('common.homeDash.unit.batch') }}</span>
            </div>
            <div class="overview-item" v-if="showNativeProduction && permissionStore.canAccess('production')">
              <span class="label">{{ t('common.homeDash.completionRate') }}</span>
              <span class="value">{{ overview.completionRate ?? '-' }}%</span>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :md="12">
        <el-card>
          <template #header>
            <span>{{ t('common.homeDash.permTitle') }}</span>
          </template>
          <div class="permission-info">
            <p>{{ t('common.homeDash.roleIs') }} <strong>{{ roleName }}</strong></p>
            <p>{{ t('common.homeDash.permLevel', { level: authStore.userLevel }) }}</p>
            <p>{{ t('common.homeDash.moduleCount', { count: accessibleModules.length }) }}</p>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<style lang="scss" scoped>
.dashboard-default {
  min-height: calc(100vh - 144px);
}

.welcome-section {
  margin-bottom: 24px;

  h1 {
    font-size: 24px;
    color: #333;
    margin: 0 0 8px;
  }

  p {
    display: flex;
    align-items: center;
    gap: 12px;
    margin: 0;
    color: #999;
    font-size: 14px;
  }
}

.modules-card {
  margin-bottom: 24px;

  .modules-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 16px;
  }

  .module-item {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 8px;
    padding: 20px 16px;
    border: 1px solid #ebeef5;
    border-radius: 8px;
    cursor: pointer;
    transition: all 0.2s;

    &:hover {
      border-color: var(--cs-primary);
      box-shadow: 0 2px 12px rgba(64, 158, 255, 0.1);
      transform: translateY(-2px);
    }

    .module-title {
      font-size: 14px;
      color: #303133;
      font-weight: 500;
    }
  }
}

:global(html[data-theme='dark']) .modules-card {
  --cs-surface: var(--el-bg-color);
  --cs-border: var(--el-border-color);
  --cs-text: var(--el-text-color-primary);
  .module-item { border-color: var(--cs-border); }
  .module-title { color: var(--cs-text); }
}

.overview-content {
  display: flex;
  flex-direction: column;
  gap: 16px;

  .overview-item {
    display: flex;
    justify-content: space-between;
    align-items: center;
    padding: 8px 0;
    border-bottom: 1px dashed #ebeef5;

    &:last-child {
      border-bottom: none;
    }

    .label {
      color: #909399;
      font-size: 14px;
    }

    .value {
      font-size: 16px;
      font-weight: 500;
      color: #303133;
    }
  }
}

.permission-info {
  p {
    margin: 0 0 12px;
    font-size: 14px;
    color: #606266;

    &:last-child {
      margin-bottom: 0;
    }

    strong {
      color: var(--cs-primary);
    }
  }
}

.el-card {
  margin-bottom: 20px;
}
</style>
