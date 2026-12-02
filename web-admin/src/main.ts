/**
 * 应用入口
 * 使用异步引导模式，确保模块按正确顺序加载
 */

// 先同步导入 Vue 核心（无依赖）
import { createApp } from 'vue';
import App from './App.vue';
import './styles/nuxt-ui.css';
import './styles/tokens.css';
import './style.css';
import './styles/element-plus-theme.css';
import './styles/cs-theme/controls.css';
import './styles/cs-theme/data-display.css';
import './styles/cs-theme/overlays.css';
import { registerEChartsTheme } from './utils/echarts-theme';
import { installClientErrorReporter } from './utils/clientErrorReporter';
import { installPlatformFactoryViewNetworkGuard } from './utils/platformFactoryViewNetwork';
import { installSandboxNetworkBoundary } from './demo/f006SandboxNetwork';
import { installTourFrameNetworkGuard, isTourFrame, TOUR_PLAYER_PATH } from './demo/tour/frame';
import { i18n, loadLocaleModule } from './i18n';
import { installFetchLocale } from './i18n/network';
import { bindLocaleIdentity } from './i18n/factoryPreference';
import { setLocaleContext } from './i18n/preferences';
import { elementLocale } from './i18n/elementLocale';

// Install before async app bootstrap so pages that still use native fetch/XHR
// cannot issue an unscoped request during initial route/component effects.
installPlatformFactoryViewNetworkGuard();
installSandboxNetworkBoundary();
const tourFrame = isTourFrame();
if (tourFrame) installTourFrameNetworkGuard();
setLocaleContext();
installFetchLocale();

// 异步引导函数
async function bootstrap() {
  // 1. 创建 Vue 应用
  const app = createApp(App);
  app.use(i18n);

  // 2. 加载并注册 Element Plus（必须在其他依赖之前）
  const ElementPlus = await import('element-plus');
  await import('element-plus/dist/index.css');
  app.use(ElementPlus.default, {
    get locale() { return elementLocale.value; },
  });

  // Nuxt UI 4（外壳与新页面用；Element 继续负责高密度业务表格/表单）
  const nuxtUi = await import('@nuxt/ui/vue-plugin');
  app.use(nuxtUi.default);
  // Keep app-level locale available to programmatically mounted components.
  const nuxtUiLocale = await import('./plugins/nuxtUiLocale');
  app.use(nuxtUiLocale.default);

  // Bug #312 fix (2026-04-18): monkey-patch ElMessage.error / ElMessage({type:'error'})
  // so all 608 call-sites across 114 files get sticky (duration:0 + showClose:true)
  // by default. Rationale: 业务依赖错误 (库存不足/批次未分配/并发冲突) 3s 闪过用户
  // 错过关键信息. 方案 A 仅覆盖 axios interceptor; 组件级直接 ElMessage.error 也需同样
  // 行为. Global override 避免 114 文件逐一改.
  //
  // 允许调用方显式传 duration 覆盖本默认, 不影响 success/warning/info 默认 3s.
  // See QA prompt v2.2 Rule 8 + 专章.
  try {
    const EM = ElementPlus.ElMessage as unknown as {
      (options: unknown): unknown;
      error: (options: unknown) => unknown;
    };
    if (EM && typeof EM.error === 'function' && !(EM as unknown as { __cretasErrorPatched?: boolean }).__cretasErrorPatched) {
      const origError = EM.error.bind(EM);
      EM.error = function(options: unknown) {
        if (typeof options === 'string') {
          return origError({ message: options, duration: 0, showClose: true });
        }
        const opts = options as Record<string, unknown>;
        return origError({ duration: 0, showClose: true, ...opts });
      };
      // Also wrap the plain ElMessage(...) fn when called with type:'error'
      const origFn = EM as unknown as (options: unknown) => unknown;
      const wrappedFn = function(options: unknown) {
        const opts = typeof options === 'string' ? { message: options } : (options as Record<string, unknown>);
        if (opts.type === 'error') {
          return origFn({ duration: 0, showClose: true, ...opts });
        }
        return origFn(opts);
      };
      // Preserve sub-methods (success/warning/info/error) on wrapped fn
      Object.assign(wrappedFn, EM);
      (wrappedFn as unknown as { error: typeof EM.error }).error = EM.error;
      // Re-export — note: direct assignment to ElementPlus.ElMessage is cosmetic;
      // component imports already bound at module load time.
      (EM as unknown as { __cretasErrorPatched: boolean }).__cretasErrorPatched = true;
      console.info('[cretas] ElMessage.error patched: duration=0 + showClose=true default');
    }
  } catch (e) {
    console.warn('[cretas] ElMessage.error monkey-patch failed:', e);
  }

  // 2.4 修 el-input-number 的 aria-disabled 陈旧 (EP 只在 onMounted 写一次, 升级到
  // 2.14.3 仍如此)。不修则 :disabled 挂载后翻 false 时读屏仍报「已禁用」, 且
  // Playwright 据此拒绝一切 click/fill。同 ElMessage 补丁的取舍: 一处覆盖全仓
  // 436 个 el-input-number (其中 32 处 :disabled 动态), 不逐处改。
  // 详见 plugins/ariaDisabledSync.ts + 同名单测里的阳性对照。
  const ariaDisabledSync = await import('./plugins/ariaDisabledSync');
  app.use(ariaDisabledSync.default);

  // 2.45 指针停在横向滚动条上时, 滚轮横向滚动 (客户 2026-07-21 复测原话:
  // 「下滑到底—横移—下滑到底—横移不断重复」)。EP 自带的那半只绑表头/表尾, 且要求
  // 手势本身已是横向的, 普通鼠标滚轮一律不管 —— 详见 plugins/horizontalScrollbarWheel.ts。
  // 同 ariaDisabledSync 的取舍: 322 个用 el-table 的 .vue, 不逐页加指令。
  const horizontalScrollbarWheel = await import('./plugins/horizontalScrollbarWheel');
  app.use(horizontalScrollbarWheel.default);

  // 2.5 注册全局拼音首字母搜索指令 (v-pinyin)。当前在实测环境下探测私有 el-plus
  // 内部结构会静默降级 (见 directives/pinyin.ts 头部说明 + 单测)，本轮实际业务
  // select 改走同文件导出的 usePinyinFilter composable，此处仍注册以便未来
  // el-plus 升级后重新验证可用性、以及给简单静态 select 场景保留零改动接入选项。
  const { pinyin } = await import('./directives/pinyin');
  app.directive('pinyin', pinyin);

  // 3. 注册 Element Plus 图标
  const ElementPlusIconsVue = await import('@element-plus/icons-vue');
  for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
    if (key !== 'default') {
      app.component(key, component as ReturnType<typeof import('vue')['defineComponent']>);
    }
  }

  // 4. 注册 Pinia（必须在路由守卫之前）
  const pinia = await import('./store');
  app.use(pinia.default);

  // Diagnostics are enabled only after Pinia is ready, so the reporter can use the
  // current authenticated factory getter and never accept anonymous browser intake.
  const { useAuthStore } = await import('./store/modules/auth');
  const authStore = useAuthStore();
  const waitForLocale = bindLocaleIdentity(authStore);
  if (!tourFrame) installClientErrorReporter(app, () => ({
    factoryId: authStore.factoryId,
    isAuthenticated: authStore.isAuthenticated && window.location.pathname !== TOUR_PLAYER_PATH,
    accessToken: localStorage.getItem('cretas_access_token'),
  }));

  // 5. 加载路由并设置守卫（pinia 已就绪）
  const routerModule = await import('./router');
  const router = routerModule.default;
  const { setupRouterGuards } = routerModule;

  const { installActivityTracker } = await import('./utils/activityTracker');
  if (!tourFrame) installActivityTracker(router, () => ({
    factoryId: authStore.factoryId,
    userId: authStore.user?.id,
    isAuthenticated: authStore.isAuthenticated,
    readOnly: router.currentRoute.value.path === TOUR_PLAYER_PATH,
    accessToken: localStorage.getItem('cretas_access_token'),
  }));

  router.beforeEach(waitForLocale);
  setupRouterGuards(router);
  router.beforeResolve(to => loadLocaleModule(to.path.split('/')[1]));
  if (tourFrame) {
    router.afterEach((to, _from, failure) => {
      if (!failure) document.documentElement.dataset.tourRoute = to.path;
    });
    router.onError(() => { document.documentElement.dataset.tourRouteError = 'true'; });
  }
  app.use(router);

  // 6. Register ECharts theme (fire-and-forget, lazy loads echarts off the critical path)
  registerEChartsTheme();

  // 7. 挂载应用
  app.mount('#app');
}

// 启动应用
bootstrap().catch((err) => {
  if (tourFrame) document.documentElement.dataset.tourRouteError = 'true';
  console.error('Failed to bootstrap application:', err);
});
