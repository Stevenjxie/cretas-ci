import { computed, reactive, ref } from 'vue';
import { defineStore } from 'pinia';
import { get } from '@/api/request';
import { getPendingWarehouseReceivingTasks } from '@/api/purchaseReceive';
import { canReadReceivingTasks } from '@/api/receivingAccess';
import { usePermissionStore, type ModuleName } from '@/store/modules/permission';

export type TaskBadgeKey = 'salesOrders' | 'warehouseReceiving' | 'unorderedInbound';

// 收货任务要求具体操作权限，库存只读或仓储仅写均不满足。
const BADGE_MODULES: Record<Exclude<TaskBadgeKey, 'warehouseReceiving'>, ModuleName[]> = {
  salesOrders: ['sales'],
  unorderedInbound: ['warehouse'],
};

interface BadgeState {
  count: number;
  available: boolean;
  /**
   * 请求过、但这次没算出来(接口失败 / 服务端说 UNKNOWN)。⇒ 角标显示「?」, 不是 0、也不是隐藏。
   * 没权限(根本没发请求)与还没加载都不算 unknown。
   */
  unknown: boolean;
}

/** 服务端 `GET /task-badges/*` 的返回: state=KNOWN 时 count 是授权范围内的真实总数。 */
interface ServerBadgeCount {
  state: 'KNOWN' | 'UNKNOWN';
  count: number | null;
  reason?: string | null;
}

/** 数字在服务端算(真正的 COUNT), 前端不再取第一页再数 —— 超过一页就会数错。 */
async function loadServerCount(currentFactoryId: string, path: string, label: string): Promise<number> {
  const response = await get<ServerBadgeCount>(`/${currentFactoryId}/task-badges/${path}`, {
    _silent: true,
  } as never);
  if (!response.success) throw new Error(response.message || `${label} task badge unavailable`);
  const data = response.data;
  if (!data || data.state !== 'KNOWN' || typeof data.count !== 'number' || !Number.isFinite(data.count)) {
    throw new Error(data?.reason || `${label} task badge count is unknown`);
  }
  return data.count;
}

export const useTaskBadgeStore = defineStore('taskBadges', () => {
  const REFRESH_INTERVAL_MS = 5 * 60_000;
  const factoryId = ref('');
  const loading = ref(false);
  let nextRefreshAt = 0;
  let loadingFactory = '';
  let refreshQueued = false;
  const states = reactive<Record<TaskBadgeKey, BadgeState>>({
    salesOrders: { count: 0, available: false, unknown: false },
    warehouseReceiving: { count: 0, available: false, unknown: false },
    unorderedInbound: { count: 0, available: false, unknown: false },
  });
  let loadToken = 0;

  const totalActionable = computed(() => Object.values(states)
    .filter((state) => state.available)
    .reduce((sum, state) => sum + state.count, 0));

  let cacheScope = '';
  function setFactory(nextFactoryId: string, scope = ''): void {
    const normalized = String(nextFactoryId || '').trim();
    if (factoryId.value === normalized && cacheScope === scope) return;
    cacheScope = scope;
    factoryId.value = normalized;
    nextRefreshAt = 0;
    refreshQueued = false;
    loading.value = false;
    loadingFactory = '';
    loadToken++;
    for (const state of Object.values(states)) {
      state.count = 0;
      state.available = false;
      state.unknown = false;
    }
  }

  function loadSales(currentFactoryId: string): Promise<number> {
    return loadServerCount(currentFactoryId, 'sales-orders', 'Sales order');
  }

  async function loadReceiving(currentFactoryId: string): Promise<number> {
    const response = await getPendingWarehouseReceivingTasks(currentFactoryId);
    if (!response.success) throw new Error(response.message || 'Warehouse receiving task badge unavailable');
    return Array.isArray(response.data) ? response.data.length : 0;
  }

  function loadUnorderedInbound(currentFactoryId: string): Promise<number> {
    return loadServerCount(currentFactoryId, 'unordered-inbound', 'Unordered inbound');
  }

  async function loadAll(force = false): Promise<void> {
    const currentFactoryId = factoryId.value;
    if (!currentFactoryId) return;
    if (!force && Date.now() < nextRefreshAt) return;
    if (loading.value && loadingFactory === currentFactoryId) {
      if (force) refreshQueued = true;
      return;
    }
    const token = ++loadToken;
    loading.value = true;
    loadingFactory = currentFactoryId;

    const permission = usePermissionStore();
    const runners: Record<TaskBadgeKey, (fid: string) => Promise<number>> = {
      salesOrders: loadSales,
      warehouseReceiving: loadReceiving,
      unorderedInbound: loadUnorderedInbound,
    };

    const loaders: Array<[TaskBadgeKey, Promise<number>]> = [];
    (Object.keys(runners) as TaskBadgeKey[]).forEach((key) => {
      const allowed = key === 'warehouseReceiving'
        ? canReadReceivingTasks(permission)
        : BADGE_MODULES[key].some(module => permission.canAccess(module));
      if (!allowed) {
        // 权限不足 ⇒ 【根本不发这个请求】。角标同样隐藏(与请求失败时一致),
        // 区别只在于不再制造一条 403。
        states[key].available = false;
        states[key].unknown = false;
        states[key].count = 0;
        return;
      }
      loaders.push([key, runners[key](currentFactoryId)]);
    });

    const results = await Promise.allSettled(loaders.map(([, promise]) => promise));
    if (token !== loadToken || currentFactoryId !== factoryId.value) return;
    results.forEach((result, index) => {
      const key = loaders[index][0];
      if (result.status === 'fulfilled') {
        states[key].count = Math.max(0, Number(result.value) || 0);
        states[key].available = true;
        states[key].unknown = false;
      } else {
        // 算不出来就明说「未知」: 既不显示 0, 也不悄悄隐藏(隐藏会让人以为没有待办)。
        states[key].available = false;
        states[key].unknown = true;
      }
    });
    nextRefreshAt = loaders.length === 0 ? 0 : Date.now()
      + (results.every((result) => result.status === 'fulfilled') ? REFRESH_INTERVAL_MS : 60_000);
    loading.value = false;
    loadingFactory = '';
    if (refreshQueued) {
      refreshQueued = false;
      void loadAll(true);
    }
  }

  function badge(key?: TaskBadgeKey): number | null {
    if (!key || !states[key].available || states[key].count <= 0) return null;
    return states[key].count;
  }

  /** 这个角标的数字这次没能算出来(区别于「没权限」「没有待办」)。 */
  function isUnknown(key?: TaskBadgeKey): boolean {
    return !!key && states[key].unknown;
  }

  return { states, loading, totalActionable, setFactory, loadAll, badge, isUnknown };
});
