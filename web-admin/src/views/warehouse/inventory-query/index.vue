<script setup lang="ts">
import { CompatEmpty, CompatTabPane, CompatTabs } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 库存查询 —— 仓储「库存盘点」菜单收拢 (owner 拍板, 2026-09-01, LIUSHANMEN)
 *
 * owner 原话:「这个分仓库存查询跟总库存查询还有库存批次查询我觉得可以放在一起，
 * 然后半成品库存也可以放在一起。」
 *
 * 合并此前 4 个各自独立的库存查询页为一个入口，用 el-tabs 承载:
 *   分仓库存查询 (跨仓 dropdown 查询) / 总库存查询 (按物料聚合) /
 *   库存批次查询 (批次级 + 工作流/AI摘要) / 半成品库存 (半成品重量快照)
 *
 * 每个 tab 内嵌的是**原样未改动**的页面组件 —— 本 hub 只做容器编排，不改任何一个
 * 子视图的查询逻辑/接口/字段。四个视角的行为与合并前逐字节相同 (仍是同一份源码，
 * 同一个组件实例)。
 *
 * 旧路径仍可直接访问 (redirect 保书签，见 router/index.ts + warehouseHubRedirect.ts):
 *   '/inventory/by-warehouse' '/warehouse/inventory-total'
 *   '/warehouse/inventory' '/warehouse/semi-finished'
 */
import { computed, defineAsyncComponent, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import InventoryByWarehouse from '@/views/inventory/by-warehouse/index.vue';
import WarehouseInventoryTotal from '@/views/warehouse/inventory-total/index.vue';
import WarehouseInventoryBatch from '@/views/warehouse/inventory/index.vue';
import WarehouseSemiFinished from '@/views/warehouse/semi-finished/list.vue';
import { INVENTORY_QUERY_TABS, resolveInventoryQueryTab, type InventoryQueryTab } from '../inventoryQueryTab';

// A lazy tab must also defer the child module and its chart dependencies.
const FinishedGoodsInventory = defineAsyncComponent(() => import('@/views/sales/finished-goods/list.vue'));
const WarehouseDocuments = defineAsyncComponent(() => import('./WarehouseDocuments.vue'));
const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const warehouseRead = computed(() => permissionStore.canRead('warehouse'));
const inventoryRead = computed(() => permissionStore.canRead('inventory'));
const showMaterialStock = computed(() => warehouseRead.value || inventoryRead.value);
const showSemiFinished = computed(() => warehouseRead.value || permissionStore.canRead('production'));
const showFinishedGoods = computed(() => authStore.factoryType !== 'RESTAURANT'
  && permissionStore.canAccess('sales')
  && (permissionStore.canRead('sales') || inventoryRead.value || permissionStore.canRead('quality')));
const tabOrder: InventoryQueryTab[] = [...INVENTORY_QUERY_TABS, 'finished-goods', 'documents'];
const visible = computed<Record<InventoryQueryTab, boolean>>(() => ({
  'by-warehouse': inventoryRead.value,
  total: showMaterialStock.value,
  batch: showMaterialStock.value,
  'semi-finished': showSemiFinished.value,
  'finished-goods': showFinishedGoods.value,
  documents: inventoryRead.value,
}));

function resolveVisibleTab(): InventoryQueryTab | undefined {
  const tab = resolveInventoryQueryTab(route.query);
  return visible.value[tab] ? tab : tabOrder.find(name => visible.value[name]);
}

const activeTab = ref(resolveVisibleTab());

// 外部 query 变化 (e.g. 旧路径 redirect 带入 ?tab=) → 同步激活 tab。
watch(
  () => [route.query.tab, visible.value],
  () => { activeTab.value = resolveVisibleTab(); },
);

function syncQuery(name: string | number) {
  // replace 而非 push — tab 切换不污染浏览器返回栈 (与 BusinessAnalysisHub 同模式)。
  router.replace({ query: { ...route.query, tab: String(name) } });
}
</script>

<template>
  <div class="inventory-query-hub">
    <CompatTabs v-if="activeTab" data-tour="inventory.tabs" v-model="activeTab" class="hub-tabs" @tab-change="syncQuery">
      <CompatTabPane v-if="visible['by-warehouse']" name="by-warehouse" lazy>
        <template #label><span data-tour="inventory.by-warehouse">{{ t('warehouse.inventory_query_index.label_fdb1ec4c51a0') }}</span></template>
        <InventoryByWarehouse />
      </CompatTabPane>
      <CompatTabPane v-if="visible.total" :label="t('warehouse.inventory_query_index.label_1670cdbff090')" name="total" lazy>
        <WarehouseInventoryTotal />
      </CompatTabPane>
      <CompatTabPane v-if="visible.batch" name="batch" lazy>
        <template #label><span data-tour="inventory.by-batch">{{ t('warehouse.inventory_query_index.label_d2fb7cf4a763') }}</span></template>
        <WarehouseInventoryBatch />
      </CompatTabPane>
      <CompatTabPane v-if="visible['semi-finished']" :label="t('warehouse.inventory_query_index.label_11a92203a71e')" name="semi-finished" lazy>
        <WarehouseSemiFinished />
      </CompatTabPane>
      <CompatTabPane v-if="visible['finished-goods']" :label="t('warehouse.inventory_query_index.label_ddd5c23f7b9e')" name="finished-goods" lazy>
        <FinishedGoodsInventory />
      </CompatTabPane>
      <CompatTabPane v-if="visible.documents" :label="t('warehouse.documents.title')" name="documents" lazy>
        <WarehouseDocuments />
      </CompatTabPane>
    </CompatTabs>
    <CompatEmpty v-else :description="t('errors.forbidden')" />
  </div>
</template>

<style scoped>
.inventory-query-hub {
  padding: 0;
}

.hub-tabs :deep([data-slot="list"]) {
  margin-bottom: 12px;
}

@media (max-width: 600px) {
  .hub-tabs :deep([data-slot="list"]) {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .hub-tabs :deep([data-slot="trigger"]) {
    justify-content: center;
    border-bottom: 2px solid transparent;
  }

  .hub-tabs :deep([data-slot="trigger"][data-state="active"]) {
    border-bottom-color: var(--ui-primary);
  }

  .hub-tabs :deep([data-slot="indicator"]) {
    display: none;
  }
}
</style>
