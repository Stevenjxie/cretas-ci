import { describe, expect, it } from 'vitest';
import baseline from './fixtures/menuPermissionBaseline.json';
import {
  factoryMenuForType,
  groupedMenuConfig,
  menuConfig,
  menuTrail,
  type MenuItem,
} from '@/components/layout/menuConfig';

/**
 * P2（MIGRATION-PLAN 第一块 / 2.8 P2 行）：菜单换组不改权限。
 *
 * 改前快照 fixtures/menuPermissionBaseline.json = origin/main 994f2c0a3a（含 #1679 的
 * requiresDisposalApproval）里每个叶子「祖先链 + 自身」的权限字段。侧栏判可见是一层层过的
 * （父组被 roles/module/disabledMenuPaths 挡住 ⇒ 子项一起消失），所以只比叶子自身不够，
 * 要比整条链。新分组里一条叶子的链 = guardAncestors（搬家前的父组）+ 非展示分组的祖先 + 自身；
 * 纯展示分组（container）不带判据，不进链。
 *
 * ⛔ 不要为了让本闸变绿重新生成快照：快照就是「改前」，重生成等于把闸拆了。
 *    真要改某个菜单项的权限，是一个单独的、要说清理由的改动，在那个 PR 里更新快照并写明哪一条变了。
 */
const FIELDS = baseline.fields as readonly (keyof MenuItem)[];
type Guard = Record<string, unknown>;
interface LeafChain { path: string; chain: Guard[] }

function guardOf(node: MenuItem): Guard {
  const out: Guard = { path: node.path };
  for (const k of FIELDS) if (node[k] !== undefined) out[k] = node[k];
  return out;
}

function leafChains(items: readonly MenuItem[]): LeafChain[] {
  const out: LeafChain[] = [];
  const walk = (nodes: readonly MenuItem[], ancestors: MenuItem[]) => {
    for (const node of nodes) {
      const next = node.container ? ancestors : [...ancestors, node];
      if (node.children?.length) {
        walk(node.children, next);
        continue;
      }
      out.push({
        path: node.path,
        chain: [...(node.guardAncestors ?? []), ...ancestors].map(guardOf).concat(guardOf(node)),
      });
    }
  };
  walk(items, []);
  return out;
}

function byPath(chains: LeafChain[]): Map<string, Guard[]> {
  return new Map(chains.map((c) => [c.path, c.chain]));
}

const snapshot = byPath(baseline.leaves as LeafChain[]);

/**
 * P2b（迁移方案 M3）：快照之后**唯一**允许的权限字段变化 —— 逐条列出，不用通配。
 * 「数据与分析」原组 /smart-bi 去掉 hideForFactoryTypes: ['FACTORY']（对工厂默认显示，按厂可关
 * 改由 feature-config showInSidebar === false 判，见 factoryMenuVisibility.ts）。
 * 受影响的就是祖先链里带 /smart-bi 的这 14 个叶子；它们链上的 /smart-bi 一节去掉该字段，
 * 链上其它节（含叶子自身，如 revenue-report 自己的 FACTORY 隐藏）逐项不变。
 * 白名单外任何叶子有变化 ⇒ 红；白名单内叶子没按预期变（漏改）⇒ 也红。
 */
const SMARTBI_FACTORY_VISIBILITY_CHANGES = [
  '/smart-bi/dashboard',
  '/smart-bi/analysis',
  '/smart-bi/analysis-hub',
  '/smart-bi/revenue-report',
  '/analytics/alert-dashboard',
  '/analytics/supply-chain',
  '/smart-bi/upload',
  '/smart-bi/query-templates',
  '/smart-bi/data-completeness',
  '/smart-bi/mapping-review',
  '/analytics/overview',
  '/smart-bi/food-kb-feedback',
  '/smart-bi/fallback-log',
  '/smart-bi/calibration',
].map((leaf) => ({ leaf, ancestor: '/smart-bi', field: 'hideForFactoryTypes' as const, from: ['FACTORY'], to: undefined as undefined }));

const EXPECTED_CHANGES: Array<{ leaf: string; ancestor: string; field: keyof MenuItem; from: unknown; to: unknown }> = [
  ...SMARTBI_FACTORY_VISIBILITY_CHANGES,
];

/**
 * #1872 (PROTO-DEMO-PERM)：权限矩阵收成平台专属 —— 叶子自身新增 roles: ['platform_admin']（改前无 roles），
 * 与后端 @RequireRole({"platform_admin"}) 同名单。只此一条，不动别的菜单。
 */
const PERMISSION_MATRIX_LEAF = '/system/permission-matrix';
const PERMISSION_MATRIX_CHANGE = { leaf: PERMISSION_MATRIX_LEAF, ancestor: PERMISSION_MATRIX_LEAF, field: 'roles' as const, from: undefined as undefined, to: ['platform_admin'] };
EXPECTED_CHANGES.push(PERMISSION_MATRIX_CHANGE);

// SEC-C-PR6：AI 追问日志读取跟随平台管理员权限。
EXPECTED_CHANGES.push({
  leaf: '/smart-bi/fallback-log',
  ancestor: '/smart-bi/fallback-log',
  field: 'roles',
  from: ['platform_admin', 'permission_admin', 'factory_super_admin'],
  to: ['platform_admin'],
});

/** 快照 + 白名单 = 这次之后应有的链。白名单里写的「改前」值必须与快照一致，否则白名单本身写错了。 */
function applyExpectedChanges(base: Map<string, Guard[]>): Map<string, Guard[]> {
  const out = new Map([...base.entries()].map(([k, chain]) => [k, chain.map((g) => ({ ...g }))]));
  for (const c of EXPECTED_CHANGES) {
    const chain = out.get(c.leaf);
    if (!chain) throw new Error(`EXPECTED_CHANGES: 快照里没有叶子 ${c.leaf}`);
    const node = chain.find((g) => g.path === c.ancestor);
    if (!node) throw new Error(`EXPECTED_CHANGES: ${c.leaf} 的链上没有 ${c.ancestor}`);
    if (JSON.stringify(node[c.field]) !== JSON.stringify(c.from)) {
      throw new Error(`EXPECTED_CHANGES: ${c.leaf} › ${c.ancestor}.${String(c.field)} 改前应为 ${JSON.stringify(c.from)}，快照是 ${JSON.stringify(node[c.field])}`);
    }
    if (c.to === undefined) delete node[c.field];
    else node[c.field] = c.to;
  }
  return out;
}

const before = applyExpectedChanges(snapshot);
// WEB-B168-F1: cost summary follows its analytics route, without a production parent gate.
const summaryChain = before.get('/production-analytics/cost-summary');
if (summaryChain?.[0]?.path !== '/production' || summaryChain[1]?.module !== 'analytics') {
  throw new Error('cost summary snapshot no longer has the expected production ancestor');
}
before.set('/production-analytics/cost-summary', summaryChain.slice(1));

// PROTO-PROCESS-IO-NO-QC：两种菜单都挂在质量管理下，叶子的岗位名单与只读接口一致。
const SHARED_ADDITIONS: Record<string, Guard[]> = {
  '/production-analytics/cost-by-product': [
    { path: '/production-analytics/cost-by-product', module: 'analytics' },
  ],
  '/quality/process-checks': [
    snapshot.get('/quality/inspections')![0],
    {
      path: '/quality/process-checks',
      module: 'quality',
      roles: ['quality_inspector', 'quality_manager', 'factory_super_admin'],
    },
  ],
  // PROTO-QC-SAMPLE-CONSUMPTION：抽样消耗，同一判据
  '/quality/sample-consumptions': [
    snapshot.get('/quality/inspections')![0],
    {
      path: '/quality/sample-consumptions',
      module: 'quality',
      roles: ['quality_inspector', 'quality_manager', 'factory_super_admin'],
    },
  ],
};

/**
 * P3 预期新增的叶子（改前快照里没有）：顶层「今天」「待办」。权限字段逐字列在这里——
 * 两页只读聚合，入口与个人 OA 同判据（module: 'dashboard'，无 roles / 工厂类型限制）。
 * 其余叶子仍要和快照逐项相等；新增叶子多一个、少一个、字段多一项（比如手滑加了 roles）都会红。
 */
const EXPECTED_ADDITIONS: Record<string, Guard[]> = {
  ...SHARED_ADDITIONS,
  '/today': [{ path: '/today', module: 'dashboard' }],
  '/todo': [{ path: '/todo', module: 'dashboard' }],
  // P4：顶层「发现的问题」，同判据
  '/issues': [{ path: '/issues', module: 'dashboard', hideForFactoryTypes: ['RESTAURANT', 'LOGISTICS'] }],
  // P5：生产管理下「称重报工」，与「报工审批」同判据（父组 生产管理 + module: 'production'）
  '/production/weigh': [{ path: '/production', module: 'production' }, { path: '/production/weigh', module: 'production' }],
  // P6：「在制品」路由早已存在、原菜单无入口；原型分组侧栏挂在「仓储管理」下。
  // 链 = 「仓储管理」父组（取自改前快照，不手写）+ 叶子自身 module:'warehouse'（取自路由 meta，不加 roles）。
  '/warehouse/wip-batches': [snapshot.get('/warehouse/materials')![0], { path: '/warehouse/wip-batches', module: 'warehouse' }],
  // 委外（DECISIONS 第十九节）：生产管理下「委外单」，与「交付风险」同判据（父组 生产管理 + module: 'production'），不加 roles
  '/production/outsource': [{ path: '/production', module: 'production' }, { path: '/production/outsource', module: 'production' }],
  // 工序首检（E 线 BL17）：质量管理下「工序首检」，与「质检记录」同判据（父组 质量管理 取自改前快照 + module: 'quality'），不加 roles
  '/quality/first-article': [snapshot.get('/quality/inspections')![0], { path: '/quality/first-article', module: 'quality' }],
  // P8 数字班组（M4）：组是 container 不带判据；两个叶子同「发现的问题」判据，配置页同系统管理模块。数据接口按登录人逐件判
  '/crew': [{ path: '/crew', module: 'dashboard', hideForFactoryTypes: ['RESTAURANT', 'LOGISTICS'] }],
  '/crew/ledger': [{ path: '/crew/ledger', module: 'dashboard', hideForFactoryTypes: ['RESTAURANT', 'LOGISTICS'] }],
  '/crew/settings': [{ path: '/crew/settings', module: 'system', hideForFactoryTypes: ['RESTAURANT', 'LOGISTICS'] }],
  // P10：「数据与分析」末尾「外部软件对照」（容器纯展示不带判据），与后端 production:read 同判据，不加 roles；
  // 没有外部授权的工厂由 AppSidebar 按 feature-config integrations 行隐藏（不在本闸）。
  '/external-software': [{ path: '/external-software', module: 'production' }],
};
const ADDED = new Set(Object.keys(EXPECTED_ADDITIONS));

/**
 * P4 预期从原型分组侧栏拿掉的叶子（快照里有）：「异常中心」由顶层「发现的问题」取代，旧路由跳到 /issues。
 * 只从 groupedMenuConfig 拿掉；原分组 menuConfig（餐饮 / 物流在用）仍保留该叶子。
 */
const SHORTAGE_REMOVALS: string[] = [];
const EXPECTED_REMOVALS = new Set<string>(['/workspaces/exceptions', ...SHORTAGE_REMOVALS]);

describe('P2 菜单改组：每个菜单 path 的权限字段改前改后逐项相等（P2b 只多出 EXPECTED_CHANGES 列的那几条；P3/P4 只多出 EXPECTED_ADDITIONS 的 今天/待办/发现的问题，P4 只少 EXPECTED_REMOVALS 的异常中心）', () => {
  it('阳性对照：快照真的读到了（否则下面是空集上的恒真式）', () => {
    expect(baseline.leafCount).toBeGreaterThan(150);
    expect(snapshot.size).toBe(baseline.leafCount);
    expect(before.size).toBe(baseline.leafCount);
    // #1679 的字段在快照里
    expect(snapshot.get('/finance/disposal-approvals')?.at(-1)).toMatchObject({ requiresDisposalApproval: true });
    // 被搬家的叶子在快照里带着原父组
    expect(snapshot.get('/system/products')?.map((g) => g.path)).toEqual(['/production', '/system/products']);
  });

  it('P2b 白名单恰好覆盖快照里所有「祖先链带 /smart-bi FACTORY 隐藏」的叶子，且只动这一个字段', () => {
    const affected = [...snapshot.entries()]
      .filter(([, chain]) => chain.some((g) => g.path === '/smart-bi' && JSON.stringify(g.hideForFactoryTypes) === '["FACTORY"]'))
      .map(([path]) => path).sort();
    expect(affected).toHaveLength(14);
    expect(SMARTBI_FACTORY_VISIBILITY_CHANGES.map((c) => c.leaf).sort()).toEqual(affected);
    // 权限矩阵是唯一额外受影响的叶子。追问日志原已在这 14 条链里。
    const changed = [...snapshot.entries()]
      .filter(([path, chain]) => JSON.stringify(before.get(path)) !== JSON.stringify(chain))
      .map(([path]) => path).sort();
    expect(changed).toEqual([...affected, PERMISSION_MATRIX_LEAF, '/production-analytics/cost-summary'].sort());
    expect(before.get('/smart-bi/fallback-log')?.at(-1)?.roles).toEqual(['platform_admin']);
    // 叶子自身的工厂隐藏不在白名单里：收入管理报表仍对工厂隐藏
    expect(before.get('/smart-bi/revenue-report')?.at(-1)).toMatchObject({ hideForFactoryTypes: ['FACTORY'] });
    // 物流调度的 FACTORY 隐藏不受影响
    expect(before.get('/scheduling/logistics/workbench')?.at(-1)).toMatchObject({ hideForFactoryTypes: ['FACTORY'] });
  });

  it('原型分组侧栏（groupedMenuConfig）：除预期新增外，叶子数量相等、path 集合相等、每条链逐项相等', () => {
    const all = leafChains(groupedMenuConfig);
    const after = all.filter((c) => !ADDED.has(c.path));
    expect(all.length - after.length, '预期新增的叶子都在（缺一个也算红）').toBe(ADDED.size);
    for (const p of EXPECTED_REMOVALS) {
      expect(before.has(p), `${p} 应在改前快照里`).toBe(true);
      expect(after.some((c) => c.path === p), `${p} 应已从原型分组侧栏拿掉`).toBe(false);
    }
    expect(after.length, '叶子数量（同一 path 出现两次也会被这里抓到）').toBe(baseline.leafCount - EXPECTED_REMOVALS.size);
    const afterMap = byPath(after);
    const kept = new Map([...before.entries()].filter(([p]) => !EXPECTED_REMOVALS.has(p)));
    expect([...afterMap.keys()].sort()).toEqual([...kept.keys()].sort());
    const diffs = [...kept.entries()]
      .filter(([path, chain]) => JSON.stringify(afterMap.get(path)) !== JSON.stringify(chain))
      .map(([path, chain]) => `${path}\n  改前 ${JSON.stringify(chain)}\n  改后 ${JSON.stringify(afterMap.get(path))}`);
    expect(diffs, diffs.join('\n')).toEqual([]);
  });

  it('P3 预期新增项：权限字段与登记的完全一致，且不与快照里已有的 path 重名', () => {
    const added = byPath(leafChains(groupedMenuConfig).filter((c) => ADDED.has(c.path)));
    for (const [path, chain] of Object.entries(EXPECTED_ADDITIONS)) {
      expect(before.has(path), `${path} 不应在改前快照里`).toBe(false);
      expect(added.get(path), path).toEqual(chain);
    }
  });

  it('原分组（餐饮/物流仍在用的 menuConfig）与快照和显式新增逐项相同', () => {
    const leaves = leafChains(menuConfig);
    const now = byPath(leaves);
    const expected = new Map([...before, ...Object.entries(SHARED_ADDITIONS)]);
    for (const path of SHORTAGE_REMOVALS) expected.delete(path);
    expect(leaves).toHaveLength(expected.size);
    expect(JSON.stringify([...now.entries()].sort())).toBe(JSON.stringify([...expected.entries()].sort()));
  });

  it('展示分组（container）本身不带任何权限判据', () => {
    const containers: MenuItem[] = [];
    const walk = (nodes: readonly MenuItem[]) => nodes.forEach((n) => { if (n.container) containers.push(n); if (n.children) walk(n.children); });
    walk(groupedMenuConfig);
    expect(containers.map((c) => c.title)).toEqual(['概览', '数据与分析', '数字班组', '主数据']);
    for (const c of containers) {
      expect(c.roles, c.title).toBeUndefined();
      expect(c.hideForFactoryTypes, c.title).toBeUndefined();
      expect(c.allowedFactoryTypes, c.title).toBeUndefined();
      expect(c.requiresFactoryContext, c.title).toBeUndefined();
      expect(c.requiresDisposalApproval, c.title).toBeUndefined();
      expect(c.path.startsWith('#group/'), c.title).toBe(true);
    }
  });

  it('分区与组顺序按原型：今天/待办/发现的问题 → 全部功能（概览→个人 OA→采购→销售→生产→仓储→质量→数据与分析→保留模块）→ 设置', () => {
    expect(groupedMenuConfig.map((m) => `${m.section}:${m.title}`)).toEqual([
      'top:今天', 'top:待办', 'top:发现的问题',
      'all:概览', 'all:个人 OA', 'all:采购管理', 'all:销售管理', 'all:生产管理', 'all:仓储管理', 'all:质量管理', 'all:数据与分析', 'all:数字班组',
      'all:研发管理', 'all:人事管理', 'all:设备管理', 'all:财务管理', 'all:智能调度',
      'settings:主数据', 'settings:视觉质检训练', 'settings:数字班组配置', 'settings:系统管理',
    ]);
  });

  it('不出现的入口：M7 四页、数字班组入职（未做）；概览里不再有异常中心（P4 由发现的问题取代）；P8 起数字班组三项出现', () => {
    const paths = leafChains(groupedMenuConfig).map((c) => c.path);
    expect(paths).toContain('/issues');
    for (const p of ['/crew', '/crew/ledger', '/crew/settings']) expect(paths, p).toContain(p);
    for (const p of ['/workspaces/exceptions', '/crew/onboard', '/crew/inbox',
      '/lsm/outsource', '/lsm/customer-prices', '/warehouse/inventory-adjustments', '/collab/tasks']) {
      expect(paths, p).not.toContain(p);
    }
  });

  it('餐饮/物流用原分组，工厂/中央厨房/未知类型用原型分组', () => {
    expect(factoryMenuForType('RESTAURANT')).toBe(menuConfig);
    expect(factoryMenuForType('LOGISTICS')).toBe(menuConfig);
    expect(factoryMenuForType('FACTORY')).toBe(groupedMenuConfig);
    expect(factoryMenuForType('CENTRAL_KITCHEN')).toBe(groupedMenuConfig);
    expect(factoryMenuForType(undefined)).toBe(groupedMenuConfig);
  });

  it('面包屑按菜单树取「组 › 项」，最长匹配', () => {
    expect(menuTrail(groupedMenuConfig, '/system/products')?.map((n) => n.title)).toEqual(['主数据', 'SKU 管理']);
    expect(menuTrail(groupedMenuConfig, '/production/plans?x=1')?.map((n) => n.title)).toEqual(['生产管理', '生产计划']);
    expect(menuTrail(groupedMenuConfig, '/workdesk/purchaser')?.map((n) => n.title)).toEqual(['概览', '工作台', '采购数字专员工作台']);
    expect(menuTrail(groupedMenuConfig, '/no/such/page')).toBeNull();
  });
});
