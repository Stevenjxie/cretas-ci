/**
 * useT 接到正式 vue-i18n 实例后的真实行为（真实 i18n 实例，不桩 vue-i18n）。
 * 守三件事：
 *   1. 当前语言读得到（it-IT 真读到意大利语，缺译文回退中文，固定中文 zh() 不随语言变）；
 *   2. 运行中切换语言，已挂载页面的标签和筛选项跟着变（setup 里存普通值的地方都改成了 computed）；
 *   3. 缺料异常页被质量/采购/销售三个路由复用、冷启动时目录还没加载，也不出现裸 key。
 * 这些断言都跑在真实页面组件和真实路由表上；useT 改回只读 zh-CN、或去掉某处 computed，对应用例必须变红。
 */
import { flushPromises, mount, shallowMount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { computed } from 'vue';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { i18n, loadLocaleModule, whenLocaleReady } from '@/i18n';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';
import { useT } from '../useT';

const io = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));
vi.mock('@/api/request', () => ({
  get: io.get, post: io.post, put: io.put, del: vi.fn(), default: { get: io.get, post: io.post },
}));
vi.mock('@/api/printApi', () => ({ safePrint: vi.fn() }));
vi.mock('@/api/shortageCases', () => ({
  listShortageCases: vi.fn().mockResolvedValue({ success: true, data: [] }),
  getShortageCase: vi.fn(), refreshShortageCase: vi.fn(),
  getProcurementProposals: vi.fn().mockResolvedValue({ success: true, data: [] }),
  createProcurementDraft: vi.fn(), decideShortageCase: vi.fn(), proposeReschedule: vi.fn(), applyReschedule: vi.fn(),
  getOutcomeChecks: vi.fn().mockResolvedValue({ success: true, data: [] }), recheckOutcome: vi.fn(),
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F006', user: { id: 1 }, currentRole: 'factory_super_admin' }),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canWrite: () => true, canRead: () => true, canAccess: () => true, hasPermission: () => true, canViewPrice: true,
  }),
}));
vi.mock('vue-router', async (original) => ({
  ...(await original<typeof import('vue-router')>()),
  useRoute: () => ({ path: '/x', query: {} }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}));

import BatchesList from '@/views/production/batches/list.vue';
import SalesOrderList from '@/views/sales/orders/list.vue';
import PurchaseOrderList from '@/views/procurement/orders/list.vue';
import StorageLocations from '@/views/warehouse/storage-locations/index.vue';
import ShortageCases from '@/views/production/shortage-cases/index.vue';

const BATCH_TITLE_KEY = 'production.batches_list.text_f5d7b262e90c';

beforeEach(() => {
  io.get.mockReset();
  io.get.mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } });
});

afterEach(() => {
  localStorage.clear();
  setLocaleContext();
});

describe('useT 读取正式 vue-i18n 实例', () => {
  it('跟随当前语言；缺译文回退中文；未知 key 原样返回；zh() 不随语言变', async () => {
    const { t, zh } = useT();
    await loadLocaleModule('production');
    expect(t(BATCH_TITLE_KEY)).toBe('生产批次列表');
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    expect(t(BATCH_TITLE_KEY)).toBe('Lotti di produzione');
    setExplicitLocale('en-US');
    await whenLocaleReady();
    expect(t(BATCH_TITLE_KEY)).toBe('Production batches');
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    await loadLocaleModule('warehouse');
    const storageZoneKey = 'warehouse.storage_locations_index.text_7541a72299e6';
    const translations = i18n.global.getLocaleMessage('it-IT');
    const messagesWithoutWarehouse = { ...translations };
    delete messagesWithoutWarehouse.warehouse;
    expect(t(storageZoneKey)).toBe('Zona di magazzino');
    i18n.global.setLocaleMessage('it-IT', messagesWithoutWarehouse);
    try {
      expect(t(storageZoneKey)).toBe('储存区域');
    } finally {
      i18n.global.setLocaleMessage('it-IT', translations);
    }
    expect(t('no.such.key')).toBe('no.such.key');
    expect(zh(BATCH_TITLE_KEY)).toBe('生产批次列表');
    // 含 "|" 的中文文案不能被当成复数语法截断
    const salesOrderPrefix = 'sales.payment_requests_list.text_77827f2b8b31';
    await loadLocaleModule('sales');
    expect(zh(salesOrderPrefix)).toBe('| 销售订单：');
    expect(t(salesOrderPrefix)).toBe('| Ordine di vendita:');
  });

  it('computed 里的译文随语言切换重算，目录懒加载完成后也重算', async () => {
    const { t } = useT();
    const title = computed(() => t('production.batches_list.text_f5d7b262e90c'));
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    // 目录可能还没加载：此时必须是中文底而不是裸 key
    expect(title.value).not.toBe(BATCH_TITLE_KEY);
    await loadLocaleModule('production');
    expect(title.value).toBe('Lotti di produzione');
    setExplicitLocale();
    await whenLocaleReady();
    expect(title.value).toBe('生产批次列表');
  });
});

describe('试点页真实挂载：标签和筛选项随语言切换', () => {
  it.each([
    ['sales', SalesOrderList, '销售订单', 'Sales order', 'Ordine di vendita', 'Finished product', 'Prodotto finito'],
    ['procurement', PurchaseOrderList, '采购订单', 'Purchase order', 'Ordine di acquisto', 'Raw materials', 'Materie prime'],
  ] as const)('%s order phrases follow the active locale', async (domain, page, zh, en, itLabel, enItem, itItem) => {
    await loadLocaleModule(domain);
    const wrapper = shallowMount(page, { global: { stubs: {
      CanvasAwareWrapper: { template: '<div><slot/></div>' },
      CompatForm: { template: '<div><slot/></div>' },
      UCard: { template: '<div><slot name="header"/><slot/></div>' },
      UButton: { template: '<button><slot/></button>' },
      CompatDialog: { template: '<div class="order-dialog"><slot/></div>' },
      USeparator: { template: '<strong class="separator"><slot/></strong>' },
      ElTable: true, ElTableColumn: true,
    } } });
    try {
      for (const [locale, title, create, details, edit] of [
        ['zh-CN', zh + '管理', '新建' + zh, domain === 'sales' ? '成品明细' : '原材料明细', '编辑草稿采购订单'],
        ['en-US', en + ' management', 'Create ' + en, enItem + ' details', 'Edit draft: Purchase order'],
        ['it-IT', 'Gestione: ' + itLabel, 'Crea ' + itLabel, 'Dettagli: ' + itItem, 'Modifica bozza: Ordine di acquisto'],
      ] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        expect(wrapper.get('.page-title').text()).toBe(title);
        expect(wrapper.get('button[icon="i-lucide-plus"]').text()).toBe(create);
        expect(wrapper.findAll('.separator').map(node => node.text())).toContain(details);
        if (domain === 'procurement') {
          const vm = wrapper.vm as unknown as { editingOrderId: string };
          const dialog = wrapper.get('.order-dialog[fullscreen]');
          expect(dialog.attributes('title')).toBe(create);
          vm.editingOrderId = 'draft';
          await flushPromises();
          expect(dialog.attributes('title')).toBe(edit);
          vm.editingOrderId = '';
        }
      }
    } finally {
      wrapper.unmount();
    }
  });

  it('生产批次页：zh-CN「生产批次列表」，it-IT「Lotti di produzione」，运行中切换即时更新', async () => {
    await loadLocaleModule('production');
    const wrapper = mount(BatchesList, {
      global: {
        plugins: [ElementPlus],
        stubs: { ...nuxtPilotStubs, teleport: true, transition: false, ConceptDisambiguationAlert: true, AiEntryDrawer: true, RowActionMenu: true },
      },
    });
    await flushPromises();
    expect(wrapper.get('.page-title').text()).toBe('生产批次列表');
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    await flushPromises();
    expect(wrapper.get('.page-title').text()).toBe('Lotti di produzione');
    setExplicitLocale('en-US');
    await whenLocaleReady();
    await flushPromises();
    expect(wrapper.get('.page-title').text()).toBe('Production batches');
    setExplicitLocale();
    await whenLocaleReady();
    await flushPromises();
    expect(wrapper.get('.page-title').text()).toBe('生产批次列表');
    wrapper.unmount();
  });

  it('销售订单页：setup 里的筛选项（出库/收款/订单状态）切换语言后更新，选项 value 不变', async () => {
    const wrapper = shallowMount(SalesOrderList, { global: { stubs: { ElTable: true, ElTableColumn: true } } });
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      SHIPMENT_FILTER_ITEMS: { label: string; value: string }[];
      PAYMENT_FILTER_ITEMS: { label: string; value: string }[];
      orderStatusFilterItems: { label: string; value: string }[];
    };
    const values = () => vm.SHIPMENT_FILTER_ITEMS.map(item => item.value);
    expect(vm.SHIPMENT_FILTER_ITEMS[1].label).toBe('未出库');
    expect(vm.PAYMENT_FILTER_ITEMS[3].label).toBe('已收款');
    const before = values();
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    await loadLocaleModule('sales');
    await flushPromises();
    expect(vm.SHIPMENT_FILTER_ITEMS[1].label).toBe('Non ancora uscito');
    expect(vm.PAYMENT_FILTER_ITEMS[3].label).toBe('Incassato');
    expect(vm.orderStatusFilterItems[0].label).toBe("Tutti gli stati dell'ordine");
    expect(values()).toEqual(before);
    expect(vm.SHIPMENT_FILTER_ITEMS[0].value).toBe('all');
    setExplicitLocale('en-US');
    await whenLocaleReady();
    await flushPromises();
    expect(vm.PAYMENT_FILTER_ITEMS[1].label).toBe('Unpaid');
    wrapper.unmount();
  });

  it('储存位置页：setup 里的页签切换语言后更新，id 不变', async () => {
    const wrapper = shallowMount(StorageLocations, { global: { stubs: { VueFlow: true } } });
    await flushPromises();
    const vm = wrapper.vm as unknown as { navigationTabs: { id: string; label: string }[] };
    expect(vm.navigationTabs.map(tab => tab.label)).toEqual(['储存位置', '现场盘点', '仓库平面图']);
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    await loadLocaleModule('warehouse');
    await flushPromises();
    expect(vm.navigationTabs.map(tab => tab.label)).toEqual(['Ubicazioni di stoccaggio', 'Inventario in loco', 'Planimetria del magazzino']);
    expect(vm.navigationTabs.map(tab => tab.id)).toEqual(['locations', 'check', 'map']);
    wrapper.unmount();
  });
});

describe('缺料异常页被三个路由复用：冷启动不出裸 key', () => {
  const ROUTES = ['/quality/shortage-cases', '/procurement/shortage-cases', '/sales/shortage-cases'];
  const BARE_KEY = /production\.shortage_cases_index\.[a-z]+_[0-9a-f]{12}/;

  for (const path of ROUTES) {
    it(`${path} 冷启动（目录未加载）首屏和加载后都没有裸 key`, async () => {
      vi.resetModules();
      const freshPreferences = await import('@/i18n/preferences');
      const freshI18n = await import('@/i18n');
      const { default: officialRouter } = await import('@/router');
      const { default: Page } = await import('@/views/production/shortage-cases/index.vue');
      // 旧链接保留为重定向，统一入口加载同一页面。
      const record = officialRouter.getRoutes().find(route => route.path === path);
      expect(record, `真实路由表里没有 ${path}`).toBeDefined();
      expect(record!.redirect).toBe('/production/shortage-cases');
      const canonical = officialRouter.getRoutes().find(route => route.path === '/production/shortage-cases');
      const loaded = await (canonical!.components!.default as () => Promise<{ default: unknown }>)();
      expect(loaded.default).toBe(Page);
      freshPreferences.setExplicitLocale('it-IT');
      // 冷启动：守卫按 URL 首段预载（quality/procurement/sales），不含 production 目录
      await freshI18n.loadLocaleModule(path.split('/')[1]);
      expect(freshI18n.i18n.global.te('production.shortage_cases_index.confirmbuttontext_fac2a67ad878', 'zh-CN')).toBe(false);
      const wrapper = mount(Page, { global: { stubs: { ...nuxtPilotStubs, 'el-table-column': true } } });
      expect(wrapper.html()).not.toMatch(BARE_KEY);
      expect(wrapper.text()).toMatch(/[一-鿿]/);
      await flushPromises();
      expect(wrapper.html()).not.toMatch(BARE_KEY);
      // 页面自己按 key 前缀把目录拉了进来
      await vi.waitFor(() => expect(freshI18n.i18n.global.te('production.shortage_cases_index.confirmbuttontext_fac2a67ad878', 'zh-CN')).toBe(true));
      expect(wrapper.html()).not.toMatch(BARE_KEY);
      wrapper.unmount();
    });
  }

  it('真实缺料异常页（it-IT）首屏不含任何 production.* 裸 key', async () => {
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    const wrapper = mount(ShortageCases, { global: { stubs: { ...nuxtPilotStubs, 'el-table-column': true } } });
    expect(wrapper.html()).not.toMatch(BARE_KEY);
    await flushPromises();
    expect(wrapper.html()).not.toMatch(BARE_KEY);
    wrapper.unmount();
  });
});
