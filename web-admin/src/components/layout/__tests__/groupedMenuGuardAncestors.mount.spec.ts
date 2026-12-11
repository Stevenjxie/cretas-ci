import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createRouter, createMemoryHistory } from 'vue-router';
import ElementPlus from 'element-plus';
import AppSidebar from '../AppSidebar.vue';
import AppHeader from '../AppHeader.vue';
import { i18n } from '@/i18n';
import { useNavigationVisibilityStore } from '@/store/modules/navigationVisibility';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import type { User } from '@/types/auth';
import { configurableMenuConfig } from '../menuConfig';
import { getFactoryModuleMenuOptions } from '../factoryMenuVisibility';
import { demoCapability, readDemoCapability } from '@/demo/demoCapability';

/**
 * P2 #1692 审查第 2 条：真挂载侧栏，守 canSeeMenuNode 里「搬出来的叶子要过原父组」这一步。
 * SKU 管理从「生产管理」搬到「设置 › 主数据」，带 guardAncestors=[/production]。
 * 工厂 feature-config 的 disabledMenuPaths 写父路径 /production 时，搬家前 SKU 跟着生产组一起消失；
 * 搬家后也必须消失。只关 /system/products 则只少 SKU（阴性对照：父组判据没有误伤别的项）。
 */
const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
const permissionApi = vi.hoisted(() => ({
  getCurrentModulePermissions: vi.fn(), getPlatformPermissions: vi.fn(),
  getFactoryOverride: vi.fn(), getUserModuleAccess: vi.fn(),
}));
vi.mock('@/api/request', () => ({ ...api, ApiError: class extends Error {} }));
vi.mock('@/api/permissionApi', () => permissionApi);

let pinia: ReturnType<typeof createPinia>;
let disabledMenuPaths: string[] = [];
let extraFeatures: Record<string, unknown>[] = [];

function identity(role: string, onlyModules?: string[], factoryType = 'FACTORY', factoryId = 'P2-UNIT', actorId = 87, username = 'local-test') {
  const user: User = {
    id: actorId, username, email: '', isActive: true, createdAt: '2026-11-13', updatedAt: '2026-11-13',
    userType: 'factory', factoryUser: { role, factoryId, factoryType, permissions: [] },
  } as User;
  useAuthStore().setUser(user);
  const p = usePermissionStore();
  p.setRole(role, factoryId, factoryType, actorId, { skipDbLoad: true });
  p.dbPermissions = onlyModules
    // 模拟库里只开了这几个模块的账号（与 prod 上 QA 销售主管实测一致：只看得到销售相关）
    ? Object.fromEntries(Object.keys(p.currentPermissions).map((m) => [m, onlyModules.includes(m) ? 'rw' : '-'])) as typeof p.currentPermissions
    : { ...p.currentPermissions };
  p.isDbLoaded = true;
  p.applyUserModuleAccess([]);
  permissionApi.getCurrentModulePermissions.mockResolvedValue({ ...p.currentPermissions });
}

async function mountSidebar() {
  const r = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/:p(.*)*', component: { template: '<div />' } },
  ] });
  await r.push('/dashboard');
  const w = mount(AppSidebar, { global: { plugins: [pinia, r, ElementPlus] } });
  await flushPromises();
  return w;
}

async function sidebarTitles(): Promise<string[]> {
  const r = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/:p(.*)*', component: { template: '<div />' } },
  ] });
  await r.push('/dashboard');
  const w = mount(AppSidebar, { global: { plugins: [pinia, r, ElementPlus] } });
  await flushPromises();
  return w.findAll('.menu-title-copy').map((n) => n.text());
}

beforeEach(() => {
  demoCapability.value = null;
  pinia = createPinia();
  setActivePinia(pinia);
  vi.clearAllMocks();
  disabledMenuPaths = [];
  extraFeatures = [];
  permissionApi.getPlatformPermissions.mockResolvedValue([]);
  permissionApi.getFactoryOverride.mockResolvedValue({});
  permissionApi.getUserModuleAccess.mockResolvedValue([]);
  api.get.mockImplementation(async (url: string) => {
    if (String(url).endsWith('/feature-config')) {
      return { success: true, message: '', data: [{ moduleId: 'p2_test', enabled: true, config: { disabledMenuPaths } }, ...extraFeatures] };
    }
    return { success: true, message: '', data: [] };
  });
});

describe('批发侧栏与顶栏同源、换租户不串布局（真挂载）', () => {
  async function chrome() {
    const router = createRouter({ history: createMemoryHistory(), routes: [
      { path: '/:p(.*)*', meta: { title: '客户管理' }, component: { template: '<div />' } },
    ] });
    await router.push('/sales/customers');
    const wrapper = mount({ components: { AppSidebar, AppHeader }, template: '<div><AppSidebar/><AppHeader/></div>' }, {
      global: { plugins: [pinia, router, ElementPlus, i18n], stubs: { AlertNotificationBell: true, ReminderBell: true, USelect: true } },
    });
    await flushPromises();
    return { wrapper, router };
  }

  it.each([
    ['F006', 1309, 'factory_super_admin', true],
    ['LSMDEMO', 1765, 'factory_super_admin', true],
    ['LIUSHANMEN', 9042, 'factory_super_admin', false],
    ['LSMDEMO', 9043, 'viewer', false],
  ] as const)('shows the flow entry only with capability for %s / %s / %s', async (factoryId, actorId, role, canStart) => {
    identity(role, undefined, 'FACTORY', factoryId, actorId);
    const { wrapper, router } = await chrome();
    expect(wrapper.find('.demo-flow-entry').exists()).toBe(false);
    const capabilityResponse = { get: vi.fn().mockResolvedValue({
      success: true, data: { canStart, canRecover: canStart, hasActiveSession: false },
    }) };
    demoCapability.value = await readDemoCapability(capabilityResponse, { factoryId, actorId });
    expect(capabilityResponse.get).toHaveBeenCalledWith(`/${factoryId}/demo-sandbox/capability`, { _silent: true });
    await flushPromises();
    const entry = wrapper.find('.demo-flow-entry');
    expect(entry.exists()).toBe(canStart);
    if (canStart) {
      await entry.trigger('click');
      await flushPromises();
      expect(router.currentRoute.value.path).toBe('/demo-flow');
    }
    wrapper.unmount();
  });

  it('在当前操作人的L4权限未就绪前不发布旧菜单，加载后再发布', async () => {
    identity('factory_super_admin');
    usePermissionStore().isUserModuleAccessLoaded = false;
    const { wrapper } = await chrome();
    expect(useNavigationVisibilityStore().snapshot).toBeNull();
    usePermissionStore().applyUserModuleAccess([]);
    await flushPromises();
    expect(useNavigationVisibilityStore().snapshot).toMatchObject({ factoryId: 'P2-UNIT', actorId: '87' });
    wrapper.unmount();
  });

  it('批发面包屑跟随销售/采购归属，商品仍在基础资料，常用星标可用', async () => {
    identity('factory_super_admin');
    extraFeatures = [{ moduleId: 'dashboard', config: { businessNavigationProfile: 'wholesale' } }];
    const { wrapper, router } = await chrome();
    expect(wrapper.find('.el-breadcrumb').text()).toContain('销售管理');
    expect(wrapper.find('.el-breadcrumb').text()).not.toContain('主数据');
    await wrapper.find('.pin-toggle').trigger('click');
    expect(wrapper.find('.pin-toggle').attributes('aria-pressed')).toBe('true');
    await router.push('/procurement/suppliers');
    await flushPromises();
    expect(wrapper.find('.el-breadcrumb').text()).toContain('采购管理');
    expect(wrapper.find('.el-breadcrumb').text()).toContain('供应商管理');
    await router.push('/system/products');
    await flushPromises();
    expect(wrapper.find('.el-breadcrumb').text()).toContain('基础资料');
    expect(wrapper.find('.el-breadcrumb').text()).toContain('SKU 管理');
    wrapper.unmount();
  });

  it('A的批发配置延迟返回时，已切换的B侧栏/快照/顶栏保持默认布局', async () => {
    type FeatureResponse = { success: boolean; data: Record<string, unknown>[] };
    let resolveA!: (response: FeatureResponse) => void;
    const pendingA = new Promise<FeatureResponse>((resolve) => { resolveA = resolve; });
    api.get.mockImplementation(async (url: string) => {
      if (url === '/F-A/feature-config') return pendingA;
      return { success: true, data: [] };
    });
    identity('factory_super_admin', undefined, 'FACTORY', 'F-A');
    const { wrapper } = await chrome();
    expect(useNavigationVisibilityStore().status).toBe('loading');
    identity('factory_super_admin', undefined, 'FACTORY', 'F-B');
    await flushPromises();
    expect(useNavigationVisibilityStore().snapshot?.factoryId).toBe('F-B');
    resolveA({ success: true, data: [{ moduleId: 'dashboard', config: { businessNavigationProfile: 'wholesale' } }] });
    await flushPromises();
    expect(useNavigationVisibilityStore().snapshot?.factoryId).toBe('F-B');
    expect(useNavigationVisibilityStore().snapshot?.menuProfile).toBeUndefined();
    expect(wrapper.find('.el-breadcrumb').text()).toContain('主数据');
    expect(wrapper.find('.el-breadcrumb').text()).not.toContain('销售管理');
    const titles = wrapper.findAll('.menu-title-copy').map((node) => node.text());
    expect(titles).toContain('主数据');
    expect(titles).not.toContain('基础资料');
    wrapper.unmount();
  });
});

describe('原型分组侧栏：搬出来的叶子仍受原父组判据约束（真挂载）', () => {
  it('批发配置：往来单位归各业务组，生产叶子关闭仍保留商品和数据分析', async () => {
    identity('factory_super_admin');
    disabledMenuPaths = getFactoryModuleMenuOptions(configurableMenuConfig, 'production')
      .map((item) => item.path).filter((path) => path !== '/system/products');
    extraFeatures = [{ moduleId: 'dashboard', config: { businessNavigationProfile: 'wholesale' } }];
    const w = await mountSidebar();
    const group = (label: string) => w.findAll('.el-sub-menu').find((node) => node.attributes('aria-label') === label)!;
    expect(group('采购管理').text()).toContain('供应商管理');
    expect(group('销售管理').text()).toContain('客户管理');
    expect(group('基础资料').text()).toContain('SKU 管理');
    expect(group('基础资料').text()).not.toContain('供应商管理');
    expect(group('基础资料').text()).not.toContain('客户管理');
    const titles = w.findAll('.menu-title-copy').map((node) => node.text());
    expect(titles).not.toContain('称重报工');
    expect(titles).not.toContain('生产管理');
    expect(titles).toContain('数据与分析');
    w.unmount();
  });

  it('阳性对照：不关任何路径时「主数据」里有 SKU 管理，「生产管理」组在', async () => {
    identity('factory_super_admin');
    const titles = await sidebarTitles();
    expect(titles).toContain('主数据');
    expect(titles).toContain('SKU 管理');
    expect(titles).toContain('生产管理');
    expect(titles).toContain('生产计划');
  });

  it('关原父路径 /production：生产组消失，已搬到主数据的 SKU 管理也消失', async () => {
    identity('factory_super_admin');
    disabledMenuPaths = ['/production'];
    const titles = await sidebarTitles();
    expect(titles).not.toContain('生产管理');
    expect(titles).not.toContain('SKU 管理');
    // 主数据里别的项不受影响
    expect(titles).toContain('主数据');
  });

  it('阴性对照：只关 /system/products：只少 SKU 管理，生产组照常', async () => {
    identity('factory_super_admin');
    disabledMenuPaths = ['/system/products'];
    const titles = await sidebarTitles();
    expect(titles).not.toContain('SKU 管理');
    expect(titles).toContain('生产管理');
    expect(titles).toContain('生产计划');
  });
});

describe('「全部铺开」按可见叶子数（审查 #1692 第 3 条，08-21 owner 口径）', () => {
  it('销售主管（单部门，叶子少）：所有分组含嵌套的「概览 › 工作台」都展开', async () => {
    identity('sales_manager', ['dashboard', 'sales']);
    const w = await mountSidebar();
    const subMenus = w.findAll('.el-sub-menu');
    expect(subMenus.length).toBeGreaterThan(2);
    const closed = subMenus.filter((n) => !n.classes().includes('is-opened')).map((n) => n.attributes('aria-label'));
    expect(closed).toEqual([]);
    expect(subMenus.map((n) => n.attributes('aria-label'))).toContain('工作台');
  });

  it('阴性对照：工厂超管（跨部门，叶子多）不铺开', async () => {
    identity('factory_super_admin');
    const w = await mountSidebar();
    const all = w.findAll('.el-sub-menu').length;
    const opened = w.findAll('.el-sub-menu.is-opened').length;
    expect(all).toBeGreaterThan(5);
    // 只展开当前所在组（/dashboard 在「概览」里），其余收起
    expect(opened).toBeLessThanOrEqual(1);
  });
});

/**
 * P2b（迁移方案 M3）：「数据与分析」组对工厂默认显示，按厂可关（真挂载侧栏）。
 * 关的两档：只写 showInSidebar=false ⇒ 原 /smart-bi 组的叶子消失；
 * 平台「工厂菜单」页关 analytics（后端同时写 menuVisible=false + showInSidebar=false）⇒ 整组消失。
 */
const SMART_BI_LEAVES = ['总览', '生产与成本', '进销存与物料', '经营分析', '数据问答', '数据管理'];

describe('P2b「数据与分析」对工厂默认显示、按厂可关（真挂载）', () => {
  it('阳性：FACTORY 工厂超管，没有任何 analytics 配置时整组可见，含原 /smart-bi 的页', async () => {
    identity('factory_super_admin');
    const titles = await sidebarTitles();
    expect(titles).toContain('数据与分析');
    for (const t of SMART_BI_LEAVES) expect(titles, t).toContain(t);
    // 叶子自身的工厂隐藏不受影响
    expect(titles).not.toContain('收入管理报表');
  });

  it('阴性：该厂 showInSidebar=false ⇒ 原 /smart-bi 的页全部消失，别的组照常', async () => {
    identity('factory_super_admin');
    extraFeatures = [{ moduleId: 'analytics', enabled: true, config: { showInSidebar: false } }];
    const titles = await sidebarTitles();
    for (const t of SMART_BI_LEAVES) expect(titles, t).not.toContain(t);
    expect(titles).toContain('生产管理');
  });

  it('阴性：平台关掉该厂 analytics（menuVisible=false + showInSidebar=false）⇒「数据与分析」整组消失', async () => {
    identity('factory_super_admin');
    extraFeatures = [{ moduleId: 'analytics', enabled: true, config: { showInSidebar: false, menuVisible: false, disabledMenuPaths: [] } }];
    const titles = await sidebarTitles();
    expect(titles).not.toContain('数据与分析');
    for (const t of [...SMART_BI_LEAVES, 'AI经营报告']) expect(titles, t).not.toContain(t);
    expect(titles).toContain('生产管理');
    expect(titles).toContain('主数据');
  });

  it('P6 阳性：合并后的成本和物料入口可见，在制品仍挂在仓储管理', async () => {
    identity('factory_super_admin');
    const titles = await sidebarTitles();
    for (const t of ['生产与成本', '进销存与物料', '在制品']) expect(titles, t).toContain(t);
    for (const t of ['成本汇总', '成本损耗异常', '物料均价趋势']) expect(titles, t).not.toContain(t);
  });

  it('P6 阴性：该厂 showInSidebar=false ⇒ 搬进来的成本分析 / 物料均价跟着消失，在制品（仓储）不受影响', async () => {
    identity('factory_super_admin');
    extraFeatures = [{ moduleId: 'analytics', enabled: true, config: { showInSidebar: false } }];
    const titles = await sidebarTitles();
    expect(titles).not.toContain('数据与分析');
    for (const t of ['生产与成本', '进销存与物料']) expect(titles, t).not.toContain(t);
    expect(titles).toContain('在制品');
    expect(titles).toContain('生产管理');
  });

  it('旧别名 smartbi 行写 showInSidebar=false 也能关', async () => {
    identity('factory_super_admin');
    extraFeatures = [{ moduleId: 'smartbi', enabled: true, config: { showInSidebar: false } }];
    const titles = await sidebarTitles();
    for (const t of SMART_BI_LEAVES) expect(titles, t).not.toContain(t);
  });

  it('模块权限照旧：没有 analytics 模块的账号仍看不到这一组', async () => {
    identity('sales_manager', ['dashboard', 'sales']);
    const titles = await sidebarTitles();
    expect(titles).not.toContain('数据与分析');
    for (const t of SMART_BI_LEAVES) expect(titles, t).not.toContain(t);
  });

  for (const type of ['RESTAURANT', 'LOGISTICS']) {
    it(`${type}：这个开关只管工厂，showInSidebar=false 不改变它的侧栏`, async () => {
      identity('factory_super_admin', undefined, type);
      const plain = await sidebarTitles();
      extraFeatures = [{ moduleId: 'analytics', enabled: true, config: { showInSidebar: false } }];
      const withOff = await sidebarTitles();
      expect(plain.length).toBeGreaterThan(0);
      expect(withOff).toEqual(plain);
    });
  }
});

describe('P3 顶层入口「今天」「待办」（真挂载）', () => {
  it('工厂超管、一线单部门角色都看得到，且排在全部功能分组之前', async () => {
    for (const [role, mods] of [['factory_super_admin', undefined], ['sales_manager', ['dashboard', 'sales']], ['warehouse_worker', ['dashboard', 'warehouse']]] as const) {
      pinia = createPinia();
      setActivePinia(pinia);
      identity(role, mods as string[] | undefined);
      const titles = await sidebarTitles();
      expect(titles, role).toContain('今天');
      expect(titles, role).toContain('待办');
      expect(titles.indexOf('今天'), role).toBeLessThan(titles.indexOf('待办'));
      expect(titles.indexOf('待办'), role).toBeLessThan(titles.findIndex((t) => t === '概览'));
    }
  });

  it('阴性对照：餐饮 / 物流仍用原分组，没有这两个入口', async () => {
    const { factoryMenuForType } = await import('../menuConfig');
    const flat = (items: { title: string; children?: unknown[] }[]): string[] => items.flatMap((i) => [i.title, ...flat((i.children ?? []) as never)]);
    expect(flat(factoryMenuForType('RESTAURANT') as never)).not.toContain('今天');
    expect(flat(factoryMenuForType('LOGISTICS') as never)).not.toContain('待办');
    expect(flat(factoryMenuForType('FACTORY') as never)).toEqual(expect.arrayContaining(['今天', '待办']));
  });
});

describe('B504 SmartBI entry permissions in the mounted sidebar', () => {
  const entries = SMART_BI_LEAVES;

  it('renders exactly six entries for an authorized factory user', async () => {
    identity('factory_super_admin');
    const sidebar = await mountSidebar();
    const group = sidebar.findAll('.el-sub-menu')
      .find(node => node.attributes('aria-label') === '数据与分析');
    expect(group).toBeDefined();
    const nodes = group!.element.querySelector('.el-menu')?.children ?? [];
    expect(Array.from(nodes).map(node => node.querySelector('.menu-title-copy')?.textContent)).toEqual(entries);
    sidebar.unmount();
  });

  it('shows six trial entries and only its four permitted data tools', async () => {
    identity('factory_super_admin', undefined, 'FACTORY', 'LIUSHANMEN', 87, 'lsm_trial');
    extraFeatures = [{ moduleId: 'integrations', enabled: true, integrations: { blacklake: { authorized: true } } }];
    const sidebar = await mountSidebar();
    const menu = sidebar.get('.sidebar-menu');
    expect(Array.from(menu.element.children).filter(node => node.matches('.el-menu-item, .el-sub-menu'))
      .map(node => node.querySelector('.menu-title-copy')?.textContent)).toEqual(entries);
    expect(menu.findAll('.menu-title-copy').map(node => node.text()))
      .toEqual([...entries, '查询模板', '数据完整度', '字段映射复核', '外部软件对照']);
    const ask = menu.findAll('.el-menu-item').find(node => node.text() === '数据问答');
    expect(ask).toBeDefined();
    await ask!.trigger('click');
    await flushPromises();
    expect(sidebar.vm.$router.currentRoute.value.fullPath).toBe('/smart-bi/analysis?tab=query');
    sidebar.unmount();
  });

  it.each(entries)('hides %s from a sales-only role', async (title) => {
    identity('sales_manager', ['dashboard', 'sales']);
    const sidebar = await mountSidebar();
    const titles = sidebar.findAll('.menu-title-copy').map(node => node.text());
    expect(titles).toContain('销售管理');
    expect(titles).not.toContain(title);
    sidebar.unmount();
  });
});
