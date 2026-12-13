/**
 * 路由守卫
 * 注意：不在顶层导入 store，避免在 pinia 初始化前访问
 */
import type { RouteMeta, Router } from 'vue-router';
import { COST_PAGE_PATHS } from './costPagePaths';
import { isTourFrame } from '@/demo/tour/frame';
import type { ModuleName } from '@/store/modules/permission';
import type { User } from '@/types/auth';
import { isDemoFactoryId, resolveLogisticsDemoRoute } from '@/views/demo/demoRoute';
import { getFactoryAssemblyEnabled, isFactoryAssemblyPlatformUser } from '@/api/factoryAssemblyCapabilities';
import { platformWorkspacePaths } from '@/components/layout/menuConfig';
import { getFactorySecrecyFlags, isAnySecrecyOn, type SecrecyCode } from '@/api/factorySecrecy';
import { getFactoryExternalAuthorizations, isExternalAuthorized, type ExternalSystemCode } from '@/api/externalIntegrations';
import { isSmartBiTrial, isTrialSmartBiPath, legacySmartBiRedirect, normalizeBusinessQuery, smartBiDataMenuPaths, smartBiPaths, trialDataPaths } from './smartBiNavigation';
import { biSources, smartBiSourcesForRoute, type BiSource } from './smartBiSources';

export function isPlatformWorkspaceRoute(path: string): boolean {
  return platformWorkspacePaths.some((prefix) => path === prefix || path.startsWith(`${prefix}/`));
}

// 白名单路由 - 不需要登录
const whiteList = ['/login', '/403', '/404', '/mobile-only', '/demo'];

// 网页后台准入: 按权限, 不按岗位名 (2026-11-12 Steve 口径 B14「谁能做按权限、不按岗位名;
// 拦不拦由工厂配置」)。原来写死 MOBILE_ONLY_ROLES = operator/quality_inspector/warehouse_worker,
// 质检员明明有 quality 模块权限 (网页「质量管理」的处置/超时处置) 也被挡在外面。
//
// 现在: 工厂账号的**权威权限快照** (L4 用户覆盖 → L2 工厂 → L1 平台, 与后端 @RequirePermission
// 同一条链) 里只要有任一业务模块可用, 就能进网页; 菜单/路由照旧逐页按模块过滤 (下面那几道闸
// 一道没动)。要让某个岗位只用 App, 工厂把它的业务模块配成 '-' 即可 —— 那是配置, 不是代码。
//
// dashboard 不算: 每个角色都有 dashboard:'r' (工作台落地页), 把它算进来这道闸就恒真。
const LANDING_ONLY_MODULES: ReadonlySet<string> = new Set(['dashboard', '*']);

interface WebAccessPermissionView {
  currentPermissions: Record<string, unknown>;
  userModuleAccess?: Record<string, { override?: string | null } | undefined>;
  canAccess: (module: ModuleName) => boolean;
}

/**
 * 「这个工厂账号的权限里有没有任一网页业务模块」—— 网页后台准入的唯一判定。
 * 用 permission store 自己的 `canAccess` (含 L4 DENY/GRANT 覆盖), 不在这里另抄一份权限语义。
 */
export function hasAnyWebBusinessModule(perm: WebAccessPermissionView): boolean {
  const candidates = new Set<string>(Object.keys(perm.currentPermissions || {}));
  for (const [code, row] of Object.entries(perm.userModuleAccess || {})) {
    if (row?.override === 'GRANT') candidates.add(code);
  }
  for (const module of candidates) {
    if (LANDING_ONLY_MODULES.has(module)) continue;
    if (perm.canAccess(module as ModuleName)) return true;
  }
  return false;
}

// 角色路由白名单 — 限制特定角色只能访问指定路径前缀
// 防止通过 URL 直接访问超出菜单范围的路由
export const ROLE_PATH_WHITELIST: Record<string, string[]> = {
  finance_manager: [
    '/procurement/orders',
    '/sales/reports/product-rank',
    '/production/batches',
    '/warehouse/inventory-query',
    '/warehouse/materials',
    ...COST_PAGE_PATHS,
    '/dashboard',
    // P3：顶层「今天」「待办」入口，只读聚合；各来源按自己的模块权限读，不放开其它路径
    '/today',
    '/todo',
    // Personal OA is the only write surface for finance approval actions.
    // Keep it inside the finance-manager path allowlist; task visibility and
    // action authority are still enforced by the workflow API per factory,
    // current node, role and explicit assignee.
    '/workflow',
    // 盘点审批详情是个人 OA 的下游只读入口。finance_manager 需要从
    // INVENTORY_ADJUSTMENT 待办查看盘点依据，但不能因此开放其它仓储页面。
    '/warehouse/stocktakes',
    // 2026-09-01 LIUSHANMEN IA 收拢: 盘点页合并进 /warehouse/stocktake-query
    // hub —— beforeEach 的 to.path 在 vue-router 里是**重定向后**的最终路径
    // (已用 scratch probe 验证: redirect 记录不会让 beforeEach 看到原始路径),
    // 所以旧路径 '/warehouse/stocktakes' 单独留着挡不住实际导航，必须把 hub
    // 落点也加进白名单。两条都保留 (与 /smart-bi/financial-dashboard +
    // /smart-bi/analysis-hub 同一形状，见下方 WS4 注释)。
    '/warehouse/stocktake-query',
    '/finance',
    '/analytics/ai-reports', // factory operating reports; server projects financial text by price permission
    '/analytics/indicators', // ongoing factory indicators, using existing analytics permission

    // 销售/采购审批统一在个人 OA；财务角色不再通过旧销售财审索引跨模块浏览。
    // 🔴 2026-08-22: 补上工作台。财务有 dashboard/finance 模块 ⇒ 菜单显示「工作台」,
    //   但路径不在本白名单里 ⇒ 点进去 403。owner 没点到, 是扫描器 B 类查出来的。
    '/workdesk',
    '/smart-bi/dashboard',
    '/smart-bi/analysis-hub',   // WS4: 经营分析合并模块 (财务/销售/趋势/KPI) — finance_manager 主入口
    '/smart-bi/finance',
    '/smart-bi/financial-dashboard',
    '/smart-bi/sales',
    '/smart-bi/query',
    '/smart-bi/query-templates',
    '/smart-bi/analysis',
    // 餐饮侧的财务口径页。2026-07-31 餐饮拆四部门后, finance_manager 在权限矩阵
    // 里有 `restaurantFinance: 'r'` —— 但那是**模块**闸, 本表是**路径**闸, 两者
    // 串联(见下方 beforeEach: 先过路径白名单再查模块权限)。
    // ⛔ 删掉这两行会让 finance_manager 直接吃 403, 即使模块权限是通的。
    //    要改访问范围, 两处都得改。
    '/restaurant/supplier-reconciliation',
    '/restaurant/cost-attribution',
    '/403',
    '/404',
  ],
};

/**
 * 角色路径白名单判定 —— 「这个角色的 URL 前缀白名单允不允许它去 `path`」。
 * 不在 {@link ROLE_PATH_WHITELIST} 里的角色不受这道闸约束, 返回 `true`。
 *
 * 🔴 **导出的理由**: 让跨模块入口按钮能按「点下去会不会 403」决定显不显示。
 * 缺陷 9 (2026-09-01, LIUSHANMEN 生产走查): 采购订单详情上「查看财务详情」和
 * 「前往仓储收货任务」两个按钮对采购主管是死链 —— 点了整页跳 `/403`, 上下文全丢。
 *
 * ⚠️ 调用方**必须与 beforeEach 用同一份判定**。⛔ 在组件里只写一句
 * `canAccess('finance')` 是不够的: 那只覆盖了下面的模块闸, 漏掉本白名单这一道。
 * 实例: `finance_manager` 的白名单有 `/warehouse/stocktakes` 但**没有**
 * `/warehouse/shipments` ⇒ 即使模块权限通, 路径闸照样 403。
 * 两道闸是**串联**的, 隐藏条件必须同时满足两道 (形态 D: 同一个判定有两份就会漂)。
 */
export function isPathAllowedForRole(role: string, path: string): boolean {
  const roleWhitelist = ROLE_PATH_WHITELIST[role];
  if (!roleWhitelist) return true;
  return roleWhitelist.some(prefix => path === prefix || path.startsWith(prefix + '/'));
}

/**
 * 路由 `meta.roles` 判定。没写 roles 的路由不受这道闸约束, 返回 `true`。
 * 与 {@link isPathAllowedForRole} 一样由 beforeEach 与入口链接共用, 链接只在点得进去时显示。
 */
export function isRoleAllowedForRoute(role: string, meta: RouteMeta): boolean {
  const allowedRoles = meta.roles as string[] | undefined;
  return !allowedRoles?.length || allowedRoles.includes(role);
}

// 财务菜单按库存读进入这两个页面，其他角色沿用原路由模块。
export function pageModule(role: string, path: string, meta: RouteMeta): ModuleName | undefined {
  const page = path.endsWith('/') ? path.slice(0, -1) : path;
  if (role === 'finance_manager' && meta.module === 'warehouse'
      && (page === '/warehouse/materials' || page === '/warehouse/inventory-query')) return 'inventory';
  return meta.module as ModuleName | undefined;
}

interface PageAccess {
  role: string;
  factoryType: string | null | undefined;
  canAccess: (module: ModuleName) => boolean;
  factoryViewAllows?: (path: string) => boolean;
}

function canAccessPage(path: string, meta: RouteMeta, access: PageAccess): boolean {
  const { role, factoryType, canAccess, factoryViewAllows } = access;
  const module = pageModule(role, path, meta);
  const modulesAny = meta.modulesAny as ModuleName[] | undefined;
  const modulesAll = meta.modulesAll as ModuleName[] | undefined;
  const hideForTypes = meta.hideForFactoryTypes as string[] | undefined;
  const restaurantRoles = meta.restaurantRoles as string[] | undefined;
  return (!factoryViewAllows || factoryViewAllows(path))
    && isPathAllowedForRole(role, path)
    && isRoleAllowedForRoute(role, meta)
    && (modulesAny?.length ? modulesAny.some(canAccess) : !module || canAccess(module))
    && (!modulesAll?.length || modulesAll.every(canAccess))
    && (!factoryType || !hideForTypes?.includes(factoryType))
    && (factoryType !== 'RESTAURANT' || !restaurantRoles?.length || restaurantRoles.includes(role));
}

export function canAccessSmartBiSource(router: Router, source: BiSource, access: PageAccess): boolean {
  return biSources[source].some(path => {
    const resolved = router.resolve(path);
    return resolved.matched.at(-1)?.path === path && canAccessPage(path, resolved.meta, access);
  });
}

export function setupRouterGuards(router: Router) {
  // 前置守卫
  router.beforeEach(async (to, _from, next) => {
    // 设置页面标题
    document.title = to.meta.title ? `${to.meta.title} - 白垩纪AI Agent` : '白垩纪AI Agent';

    // R40 BUG-7 fix: ElMessage.error patched to sticky (Bug #312, 2026-04-18)
    // means toasts persist across navigation. On route change, dismiss any
    // visible error/notification toasts so they don't accumulate (R40 audit
    // saw 4+ stale toasts visible simultaneously after a few clicks).
    if (typeof document !== 'undefined') {
      document.querySelectorAll('.el-message, .el-notification').forEach((el) => el.remove());
    }

    // 白名单路由直接放行
    if (whiteList.includes(to.path)) {
      next();
      return;
    }

    // 路由 meta 标记不需要认证的也直接放行 (如分享页)
    if (to.meta.requiresAuth === false) {
      next();
      return;
    }

    // 动态导入 store，确保 pinia 已初始化
    const { useAuthStore } = await import('@/store/modules/auth');
    const { usePermissionStore } = await import('@/store/modules/permission');

    // 检查是否登录
    const authStore = useAuthStore();

    if (!authStore.isAuthenticated) {
      // 未登录，跳转登录页（避免重复跳转）
      if (to.path !== '/login') {
        next({ path: '/login', query: { redirect: to.fullPath } });
      } else {
        next();
      }
      return;
    }

    // A platform identity has no implicit factory tenant. The sidebar is not
    // the security boundary: direct factory URLs are blocked unless the user
    // explicitly entered a server-issued, read-only factory view context.
    let isFactoryView = false;
    if (authStore.isPlatform) {
      const { usePlatformFactoryContextStore } = await import('@/store/modules/platformFactoryContext');
      isFactoryView = usePlatformFactoryContextStore().isViewingFactory;
    }
    if (authStore.isPlatform && !isFactoryView && !isPlatformWorkspaceRoute(to.path)) {
      next(to.path === '/dashboard' ? '/platform/factories' : '/403');
      return;
    }

    // Factory view uses the same page allowlist as its sidebar, including for platform URLs.
    const biSections = smartBiSourcesForRoute(to.path, to.query);
    let factoryViewAllows: PageAccess['factoryViewAllows'];
    if (authStore.isPlatform && isFactoryView) {
      const { isFactoryViewPageRoute } = await import('@/store/modules/platformFactoryContext');
      factoryViewAllows = isFactoryViewPageRoute;
      if (!biSections.length && !isFactoryViewPageRoute(to.path)) {
        next('/403');
        return;
      }
    }

    const logisticsLanding = resolveLogisticsDemoRoute(to.path, authStore.factoryType, authStore.factoryId);
    if (logisticsLanding) {
      next(logisticsLanding);
      return;
    }

    // 🔴 2026-08-25 安全修复: `meta.mockDemo` 曾经在这里 early-return, 位置在**所有**
    // 权限闸之前, 于是 12 条 scheduling 路由的 ROLE_PATH_WHITELIST / module /
    // modulesAll / hideForFactoryTypes / restaurantRoles / roles 全部成了死代码 ——
    // 任何已登录用户手输 URL 就能进, 而且它是**静态 route meta**, 没有任何 env /
    // query / localStorage 开关, 生产构建里恒定生效。
    //
    // 原注释给的理由是「演示页为纯前端 mock、无真实数据」—— 这条**已经过期**:
    // 11 个页面全部 onMounted 打真后端 (@/api/scheduling 与 @/api/logistics),
    // 其中 useLogisticsScheduling.ts 明确写着「API 失败不静默回退 mock」。
    //
    // ⇒ 不是删掉这个演示开关, 而是把它收窄到它**真正需要**的那一项:
    //    注释里点名的问题是 `canAccess('scheduling')` 把演示看板误判成无权限,
    //    那就只豁免 module 那一道闸, 且只对演示租户 (DEMO_* factoryId) 豁免。
    //    其余每一道闸对所有人照跑, 包括演示租户。
    const demoModuleExempt = !!to.meta.mockDemo && isDemoFactoryId(authStore.factoryId);

    // 同步角色、工厂ID、工厂类型到权限 store
    const permissionStore = usePermissionStore();
    permissionStore.setRole(
      authStore.currentRole,
      authStore.factoryId,
      authStore.factoryType,
      authStore.user?.id,
      { skipDbLoad: demoModuleExempt },
    );
    if (!demoModuleExempt) {
      // 非演示租户进这些页面时必须有真实权限数据 —— 之前跟着 mockDemo 一起跳过,
      // 等于拿 hardcoded 矩阵去判一条本来就没在判的路。loadFromDb 内部吞异常,
      // 失败只会把 dbPermissions 置空回落 hardcoded, 不会让导航挂掉。
      await permissionStore.loadFromDb();
    }

    // 网页后台准入 (按权限, 见 hasAnyWebBusinessModule)。只在**权威快照读到了**时判:
    // 读失败时快照是空的 (fail-closed), 那时把人踢去「请用 App」等于把一次网络抖动说成
    // 「你没有网页权限」—— 读失败照旧由下面逐页的模块闸 403, 不在这里替它下结论。
    // 平台账号不走这里 (上面已按平台工作区/只读查看分流); 演示租户跳过 DB 读, 同样不判。
    if (!authStore.isPlatform && permissionStore.isDbLoaded
        && !hasAnyWebBusinessModule(permissionStore)) {
      // 先把角色取出来再清登录态 —— clearAuth() 之后 currentRole 恒为
      // 'unactivated' (auth.ts: `if (!u) return 'unactivated'`), 而
      // mobile-only.vue 的「移动端支持的功能」整张清单是按 query.role 分支的,
      // 拿不到真实角色就只剩两条无条件项。守卫见 guards.mobileOnlyRole.spec.ts。
      const blockedRole = authStore.currentRole;
      if (!isTourFrame()) authStore.clearAuth();
      next({ path: '/mobile-only', query: { role: blockedRole } });
      return;
    }

    const trial = !authStore.isPlatform && isSmartBiTrial(authStore.factoryId, authStore.user?.username);
    if (trial && !isTrialSmartBiPath(to.path) && to.path !== '/quality/inspections') {
      next(['/', '/dashboard', '/today'].includes(to.path) ? smartBiPaths.overview : '/403');
      return;
    }
    const access: PageAccess = {
      role: authStore.currentRole, factoryType: authStore.factoryType,
      canAccess: permissionStore.canAccess, factoryViewAllows,
    };
    if (to.path === smartBiPaths.data) {
      const paths = trial ? trialDataPaths : smartBiDataMenuPaths;
      const allowed = paths.filter(path => canAccessPage(path, router.resolve(path).meta, access));
      const target = allowed.find(path => path === '/smart-bi/query-templates') ?? allowed[0];
      next(target ? { path: target, query: to.query, hash: to.hash, replace: true } : '/403');
      return;
    }
    const original = to.redirectedFrom;
    if (original && original.matched.at(-1)?.components && biSections.length
        && !canAccessPage(original.path, original.meta, access)) {
      next('/403');
      return;
    }
    if (biSections.length && !biSections.some(source => canAccessSmartBiSource(router, source, access))) {
      next('/403');
      return;
    }

    // 工厂级保密配置 (平台设置, 只读): 依赖保密配置的页面 (工艺保密) 只在所列任一项明确开启 (=== true) 时可进;
    // 读不到 / 没有这一行一律当没开。平台进入工厂只读查看时按被查看的工厂判。
    const secrecyFeature = to.meta.secrecyFeature as readonly SecrecyCode[] | undefined;
    if (secrecyFeature?.length) {
      const { usePlatformFactoryContextStore } = await import('@/store/modules/platformFactoryContext');
      const factoryId = usePlatformFactoryContextStore().factoryId || authStore.factoryId;
      if (!isAnySecrecyOn(await getFactorySecrecyFlags(factoryId), secrecyFeature)) {
        next('/404');
        return;
      }
    }

    // P10 外部软件接口授权 (平台设置, 只读): 外部数据页只在 feature-config integrations 行里该系统明确
    // authorized === true 时可进; 读不到 / 没有这一行一律当没授权 (阴性: 没授权的工厂直接访问也是 404)。
    const externalIntegration = to.meta.externalIntegration as ExternalSystemCode | undefined;
    if (externalIntegration) {
      const { usePlatformFactoryContextStore } = await import('@/store/modules/platformFactoryContext');
      const factoryId = usePlatformFactoryContextStore().factoryId || authStore.factoryId;
      if (!isExternalAuthorized(await getFactoryExternalAuthorizations(factoryId), externalIntegration)) {
        next('/404');
        return;
      }
    }

    // Assembly is platform-only and backend-controlled. Direct URLs stay
    // blocked for factory roles and while the capability endpoint is off.
    if (to.meta.assemblyFeature === true) {
      const roles = to.meta.roles as string[] | undefined;
      if (!roles?.includes(authStore.currentRole)
        || !isFactoryAssemblyPlatformUser(authStore.user as User | null)
        || !(await getFactoryAssemblyEnabled())) {
        next('/404');
        return;
      }
    }

    // 403 只需路径来解析岗位名单，不转发业务查询参数和锚点。
    const forbidden = { path: '/403', query: { from: to.path } };
    // 检查角色路由白名单 (判定抽在 isPathAllowedForRole, 与跨模块入口按钮共用同一份)
    if (!biSections.length && !isPathAllowedForRole(authStore.currentRole, to.path)) {
      next(forbidden);
      return;
    }

    // 检查模块权限
    // demoModuleExempt: 演示租户进演示页时豁免这一道 (且**只有**这一道) —— 见上方说明。
    const module = pageModule(authStore.currentRole, to.path, to.meta);
    const modulesAny = to.meta.modulesAny as ModuleName[] | undefined;
    if (module && !modulesAny?.length && !demoModuleExempt) {
      if (!permissionStore.canAccess(module)) {
        next(forbidden);
        return;
      }
    }

    // modulesAny —— 页面由多个职责域共同使用，但只需拥有其中之一。
    // 例如盘点由仓储执行、财务审批；两者都必须能查看同一张盘点依据。
    // 保留 meta.module 作为菜单/工作区的权威分类，导航守卫则按 any-of 判定。
    if (modulesAny?.length && !demoModuleExempt
        && !modulesAny.some((m) => permissionStore.canAccess(m))) {
      next('/403');
      return;
    }

    // 🔴 2026-08-22: modulesAll —— 「这一页需要**不止一个**模块」。
    //
    // meta.module 只能写一个值, 而有些页面**天然跨两个模块**:
    //   · 财务的「SKU 毛利率分析」  归 finance, 但它读 /processing/batches(要 production)
    //   · 研发的「中报价汇算」      归 rd,      同样读 /processing/batches
    // 后端那道 @RequireModule 是**与**关系(缺任一就 403), 而路由只判了其中一个
    // ⇒ 只有 finance / 只有 rd 的角色(cashier、sales_manager)看得见入口, 点进去必 403。
    //
    // ⛔ 不能靠改 meta.module 解决: 改成 production 就把页面暴露给没有 finance 的生产角色,
    //    那只是把漂移挪个方向。⇒ 需要能表达「两个都要」。
    // ⚠️ 这是**补齐表达能力**, 不是放宽或收紧任何一个角色的权限。
    const modulesAll = to.meta.modulesAll as ModuleName[] | undefined;
    if (modulesAll?.length && !modulesAll.every((m) => permissionStore.canAccess(m))) {
      next('/403');
      return;
    }

    // Apr 24 UX: 工厂类型黑名单 (sidebar hideForFactoryTypes 的 route-level 对应)
    // 防止餐饮租户手输 URL 绕过侧边栏访问 manufacturing-only 页面
    const hideForTypes = to.meta.hideForFactoryTypes as string[] | undefined;
    if (hideForTypes && authStore.factoryType && hideForTypes.includes(authStore.factoryType)) {
      next('/403');
      return;
    }

    // 餐饮角色专属白名单：同一路由在工厂端继续按 module/roles 原规则运行，
    // 只在 RESTAURANT 租户收口老板、店长、采购、厨师长的职责边界。
    const restaurantRoles = to.meta.restaurantRoles as string[] | undefined;
    if (
      authStore.factoryType === 'RESTAURANT'
      && restaurantRoles?.length
      && !restaurantRoles.includes(authStore.currentRole)
    ) {
      next('/403');
      return;
    }

    // 报废审批资格 (disposal:approve): 与后端 approve/reject 守卫同一份判断; 读不到按没有处理。
    if (to.meta.requiresDisposalApproval === true) {
      const { useDisposalApprovalStore } = await import('@/store/modules/disposalApproval');
      const approval = useDisposalApprovalStore();
      await approval.ensureLoaded(authStore.factoryId || '', String(authStore.user?.id ?? ''));
      if (!approval.canApprove) {
        next('/403');
        return;
      }
    }

    // 检查角色权限（如果路由指定了 roles）
    if (!isRoleAllowedForRoute(authStore.currentRole, to.meta)) {
      next(forbidden);
      return;
    }

    if (to.path === '/quality/inspections') {
      const target = legacySmartBiRedirect(to.path, to);
      if (target || trial) {
        next(target ?? '/403');
        return;
      }
    }
    if (to.path === smartBiPaths.business) {
      const query = normalizeBusinessQuery(to.query);
      if (query) {
        next({ path: to.path, query, hash: to.hash, replace: true });
        return;
      }
    }
    next();
  });
}
