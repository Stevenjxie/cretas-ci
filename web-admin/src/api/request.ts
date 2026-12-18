/**
 * Axios 请求封装
 * 统一处理请求拦截、响应拦截、错误处理
 * 注意：不在顶层导入 element-plus，避免循环依赖
 */
import axios, { AxiosInstance, AxiosError, InternalAxiosRequestConfig, AxiosRequestConfig, AxiosResponse } from 'axios';
import { languageHeader, requestLanguage } from '@/i18n/network';
import { i18n } from '@/i18n';
import { ApiResponse, ApiError } from '@/types/api';
import { businessErrorMessage, isKnownBusinessErrorCode } from '@/utils/businessErrorMessage';
import type { ApiData } from '@/types/api';
import { markClientErrorReported, reportClientError, reportRequestFailure } from '@/utils/clientErrorReporter';
import { currentActionId } from '@/utils/activityTracker';
import { sandboxRequestUrl } from '@/demo/f006Sandbox';
import { isTourFrame, recordTourApiFailure } from '@/demo/tour/frame';
import { timeLimitWarningOf } from '@/utils/processTimeLimit';
import {
  factoryViewTokenForRequest,
  isFactoryViewRequest,
  isFactoryViewReadonlyPost,
} from '@/store/modules/platformFactoryContext';

const t = i18n.global.t;

const aiFailureKeys = new Map([
  ['LOCAL_MODEL_BUSY', 'errors.ai_busy'],
  ['LOCAL_MODEL_UNAVAILABLE', 'errors.ai_local_unavailable'],
  ['AI_UNAVAILABLE', 'errors.ai_unavailable'],
  ['AI_ANALYSIS_UNAVAILABLE', 'errors.ai_analysis'],
  ['MINI_BUSY', 'errors.ai_MINI_BUSY'],
  ['MINI_UNAVAILABLE', 'errors.ai_MINI_UNAVAILABLE'],
  ['MINI_TIMEOUT', 'errors.ai_MINI_TIMEOUT'],
  ['MINI_KB_UNAVAILABLE', 'errors.ai_MINI_KB_UNAVAILABLE'],
  ['MINI_INCOMPLETE', 'errors.ai_MINI_INCOMPLETE'],
]);

function aiFailureMessage(body: unknown): string | undefined {
  const failure = body as { errorCode?: string; code?: string; data?: { reason?: string } } | undefined;
  const reason = failure?.code === 'SERVICE_UNAVAILABLE' ? failure.data?.reason : undefined;
  const code = reason === 'local_busy' ? 'LOCAL_MODEL_BUSY'
    : reason === 'local_unavailable' ? 'LOCAL_MODEL_UNAVAILABLE' : failure?.errorCode ?? failure?.code;
  const key = code && aiFailureKeys.get(code);
  return key ? t(key) : undefined;
}

const CORRELATION_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$/;

function newCorrelationId(): string {
  const uuid = globalThis.crypto?.randomUUID?.();
  if (uuid && CORRELATION_ID_PATTERN.test(uuid)) return uuid;
  return `corr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`.slice(0, 64);
}

function correlationIdFrom(headers: unknown): string | undefined {
  if (!headers || typeof headers !== 'object') return undefined;
  const candidate = headers as { get?: (name: string) => unknown; [key: string]: unknown };
  const value = typeof candidate.get === 'function'
    ? candidate.get('X-Correlation-ID')
    : candidate['X-Correlation-ID'] ?? candidate['x-correlation-id'];
  return typeof value === 'string' && CORRELATION_ID_PATTERN.test(value) ? value : undefined;
}

function isClientErrorCollector(url: unknown): boolean {
  return typeof url === 'string' && /(?:^|\/)client-errors(?:$|[?#])/.test(url);
}

function rejectReportedApiError(error: ApiError): Promise<never> {
  markClientErrorReported(error);
  return Promise.reject(error);
}

// 动态导入 ElMessage，避免循环依赖
// Apr 18 2026 UX 优化: error 类 toast 默认 3s 闪过对业务流程错误 (库存不足/并发冲突/
// 批次未分配) 太短 — 用户需时间看清具体原因 + 去依赖流程处理. 改成 duration: 0 (sticky,
// 必须用户手动关) + showClose: true. warning/success/info 保持 3s.
// Apr 28 2026 (Bug C): dedup identical error messages within a short window.
// qa-prompt v2.4 Phase 6 caught: 3 init APIs failing simultaneously emit
// 3 identical "服务暂时不可用,请稍后重试 (后端未就绪)" toasts. User sees
// noise. Dedupe by exact message+type within 2s window.
const _toastSeen: Map<string, number> = new Map();
const _TOAST_DEDUP_MS = 2000;

const showMessage = async (message: string, type: 'success' | 'error' | 'warning' | 'info' = 'error') => {
  // Dedup error/warning toasts only — success/info usually deliberate.
  if (type === 'error' || type === 'warning') {
    const key = `${type}::${message}`;
    const now = Date.now();
    const last = _toastSeen.get(key);
    if (last !== undefined && now - last < _TOAST_DEDUP_MS) {
      _toastSeen.set(key, now);
      return; // suppress duplicate within window
    }
    _toastSeen.set(key, now);
    // Periodic cleanup to avoid unbounded map growth.
    if (_toastSeen.size > 50) {
      for (const [k, t] of _toastSeen) {
        if (now - t > _TOAST_DEDUP_MS * 2) _toastSeen.delete(k);
      }
    }
  }

  const { ElMessage } = await import('element-plus');
  ElMessage({
    message,
    type,
    duration: type === 'error' ? 0 : 3000,
    showClose: type === 'error',
    // 相同文案合并成一条(带计数)，避免并发/重试时同一错误(如乐观锁 409「数据已被其他用户修改」)
    // 反复弹、把屏幕右侧堆满一摞一样的 sticky toast。
    grouping: true,
  });
};

// Apr 18 2026 UX 进阶: 3 渠道错误呈现
//   severity=BLOCKING  → ElMessageBox.alert (必须点确定才能继续, 阻塞)
//   actionHint != null → singleton notification (带 "去处理" 按钮; 点击 pulse hintTarget)
//   default            → showMessage (方案 A sticky toast)
const pulseHintTarget = (label: string) => {
  if (!label) return;
  // Find buttons whose visible text or aria-label matches the hint target label.
  const all = Array.from(document.querySelectorAll<HTMLElement>('button, [role="button"], [role="tab"]'));
  const target = all.find(el => {
    const txt = (el.innerText || el.textContent || '').trim();
    return txt === label || txt.startsWith(label) || el.getAttribute('aria-label') === label;
  });
  if (!target) return;
  target.classList.add('cretas-pulse-hint');
  target.scrollIntoView({ block: 'center', behavior: 'smooth' });
  setTimeout(() => target.classList.remove('cretas-pulse-hint'), 5000);
};

// 出库/领料/投料被拦: 后端在 data.gateDiagnoses 带结构化原因 (闸名/对象/缺多少/解开方式/跳转路由)
export interface GateDiagnosis {
  gate: string;
  gateLabel: string;
  code: string;
  subjectType: string;
  subjectRef: string | null;
  cause: string | null;
  required: number | null;
  available: number | null;
  shortBy: number | null;
  unit: string | null;
  howToResolve: string;
  resolveRoute: string | null;
}

export const extractGateDiagnoses = (data: unknown): GateDiagnosis[] => {
  const list = (data as { gateDiagnoses?: unknown } | null | undefined)?.gateDiagnoses;
  return Array.isArray(list) ? (list as GateDiagnosis[]) : [];
};

const showGateDiagnosisCard = async (message: string, diagnoses: GateDiagnosis[]) => {
  const { ElMessageBox } = await import('element-plus');
  const { h } = await import('vue');
  const qty = (d: GateDiagnosis) =>
    d.shortBy != null && d.shortBy > 0
      ? t('errors.gate_quantity', {
          required: `${d.required}${d.unit ?? ''}`,
          available: `${d.available}${d.unit ?? ''}`,
          shortBy: `${d.shortBy}${d.unit ?? ''}`,
        })
      : '';
  const card = (d: GateDiagnosis) =>
    h('div', { class: 'gate-diagnosis-card', style: 'border:1px solid #f3d19e;border-radius:6px;padding:8px 12px;margin-top:8px;text-align:left' }, [
      h('div', { style: 'font-weight:600' }, `${d.gateLabel}${d.subjectRef ? ' · ' + d.subjectRef : ''}`),
      d.cause ? h('div', { style: 'color:#909399' }, t('errors.gate_cause', { cause: d.cause })) : null,
      qty(d) ? h('div', null, qty(d)) : null,
      h('div', { style: 'color:var(--cs-primary)' }, t('errors.gate_resolution', { resolution: d.howToResolve })),
    ]);
  const route = diagnoses.find(d => d.resolveRoute)?.resolveRoute ?? null;
  try {
    await ElMessageBox({
      title: t('errors.gate_title', { count: diagnoses.length }),
      message: h('div', null, [h('div', null, message), ...diagnoses.map(card)]),
      type: 'warning',
      showCancelButton: !!route,
      confirmButtonText: route ? t('errors.gate_resolve') : t('errors.acknowledge'),
      cancelButtonText: t('errors.close'),
      distinguishCancelAndClose: true,
    });
    if (route) {
      const router = await getRouter();
      router.push(route);
    }
  } catch { /* 关闭 */ }
};

const showRichError = async (
  message: string,
  opts: { actionHint?: string | null; severity?: string | null; hintTarget?: string | null; gateDiagnoses?: GateDiagnosis[] }
) => {
  if (opts.gateDiagnoses && opts.gateDiagnoses.length > 0) {
    return showGateDiagnosisCard(message, opts.gateDiagnoses);
  }
  const el = await import('element-plus');
  const { ElMessageBox } = el;
  if (opts.severity === 'BLOCKING') {
    // Modal alert — must click 确定 to dismiss. Used for critical errors
    // (RBAC denial, destructive-confirm, critical business-rule violation).
    try {
      await ElMessageBox.alert(
        `${message}${opts.actionHint ? '\n\n' + t('errors.hint') + ': ' + opts.actionHint : ''}`,
        t('errors.operation_denied_title'),
        { type: 'error', confirmButtonText: t('errors.acknowledge') }
      );
    } catch { /* user closed */ }
    if (opts.hintTarget) pulseHintTarget(opts.hintTarget);
    return;
  }
  if (opts.actionHint) {
    // Rich notification with action button.
    const { showSingletonNotification } = await import('@/utils/singletonNotification');
    const n = showSingletonNotification({
      title: t('errors.operation_failed_title'),
      message: `${message}\n\n${opts.actionHint}`,
      type: 'error',
      duration: 0,
      showClose: true,
      onClick: () => { if (opts.hintTarget) pulseHintTarget(opts.hintTarget); },
    });
    if (opts.hintTarget) {
      // Also pulse immediately so user sees where to go.
      setTimeout(() => pulseHintTarget(opts.hintTarget as string), 300);
    }
    void n;
    return;
  }
  // Default: sticky toast (方案 A).
  return showMessage(message, 'error');
};

type KeepResponseConfig<D = unknown> = AxiosRequestConfig<D> & { _keepResponse: true };
type ResponseEnvelope = { success: boolean; data?: unknown; message?: string; code?: string | number };
type RequestResult<T> = T extends ResponseEnvelope ? T : ApiResponse<T>;

type UnwrappedAxiosInstance = Omit<AxiosInstance,
  'request' | 'get' | 'delete' | 'head' | 'options' | 'post' | 'put' | 'patch'
> & {
  <T = ApiData, D = unknown>(config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  <T = ApiData, R = RequestResult<T>, D = unknown>(config: AxiosRequestConfig<D>): Promise<R>;
  request<T = ApiData, D = unknown>(config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  request<T = ApiData, R = RequestResult<T>, D = unknown>(config: AxiosRequestConfig<D>): Promise<R>;
  get<T = ApiData, D = unknown>(url: string, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  get<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, config?: AxiosRequestConfig<D>): Promise<R>;
  delete<T = ApiData, D = unknown>(url: string, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  delete<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, config?: AxiosRequestConfig<D>): Promise<R>;
  head<T = ApiData, D = unknown>(url: string, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  head<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, config?: AxiosRequestConfig<D>): Promise<R>;
  options<T = ApiData, D = unknown>(url: string, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  options<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, config?: AxiosRequestConfig<D>): Promise<R>;
  post<T = ApiData, D = unknown>(url: string, data: D | undefined, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  post<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, data?: D, config?: AxiosRequestConfig<D>): Promise<R>;
  put<T = ApiData, D = unknown>(url: string, data: D | undefined, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  put<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, data?: D, config?: AxiosRequestConfig<D>): Promise<R>;
  patch<T = ApiData, D = unknown>(url: string, data: D | undefined, config: KeepResponseConfig<D>): Promise<AxiosResponse<T>>;
  patch<T = ApiData, R = RequestResult<T>, D = unknown>(url: string, data?: D, config?: AxiosRequestConfig<D>): Promise<R>;
};

// 创建 axios 实例
const request = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/api/mobile',
  // P0-8 (Apr 20): 30s→120s default. Big-data analysis (12K+ rows enrich / LLM insights)
  // exceed 30s, cascading abort. Per-call 600s overrides stay for upload/confirm.
  timeout: 120000,
  withCredentials: true, // Send HttpOnly cookies with every request
  headers: {
    'Content-Type': 'application/json',
    'X-Client-Type': 'web' // Tells backend to use cookie-based auth
  }
}) as UnwrappedAxiosInstance;

// 延迟获取 router（避免循环依赖）
const getRouter = async () => {
  const router = await import('@/router');
  return router.default;
};

// 请求拦截器
request.interceptors.request.use(
  (config: InternalAxiosRequestConfig) => {
    config.headers[languageHeader] = requestLanguage();
    // Platform factory viewing uses a separate, short-lived token for every
    // business request. Management endpoints intentionally keep the original
    // platform token. Never fall back to the platform token after expiry.
    let viewToken: string | null = null;
    const effectiveUrl = request.getUri(config);
    const method = String(config.method || 'get').toUpperCase();
    try {
      viewToken = factoryViewTokenForRequest(effectiveUrl, method);
    } catch (error) {
      return Promise.reject(new AxiosError(error instanceof Error ? error.message : t('errors.factory_view_invalid'), 'FACTORY_VIEW_INVALID', config));
    }
    if (viewToken && ['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)
      && !(method === 'POST' && isFactoryViewReadonlyPost(effectiveUrl, config.data))) {
      return Promise.reject(new AxiosError(t('errors.factory_view_read_only'), 'FACTORY_VIEW_READ_ONLY', config));
    }
    const token = viewToken || localStorage.getItem('cretas_access_token');
    if (token) {
      config.headers['Authorization'] = `Bearer ${token}`;
    }
    if (viewToken) {
      config.headers['X-Factory-View-Token'] = 'true';
      config.headers['X-Client-Type'] = 'platform-factory-view';
    }
    try {
      const isolatedUrl = sandboxRequestUrl(effectiveUrl, method);
      if (isolatedUrl !== effectiveUrl) {
        config.url = isolatedUrl;
        config.baseURL = undefined;
        config.params = undefined;
      }
    } catch (error) {
      return Promise.reject(new AxiosError(error instanceof Error ? error.message : t('errors.sandbox_stopped'), 'SANDBOX_NOT_READY', config));
    }
    config.headers['X-Correlation-ID'] = correlationIdFrom(config.headers) || newCorrelationId();
    config.headers['X-Activity-Client'] = 'web-admin';
    const clientActionId = currentActionId();
    if (clientActionId) config.headers['X-Client-Action-ID'] = clientActionId;

    // FormData 时删除 Content-Type，让浏览器自动设置 multipart/form-data
    if (config.data instanceof FormData) {
      delete config.headers['Content-Type'];
    }

    return config;
  },
  (error: AxiosError) => {
    console.error('Request error:', error);
    return Promise.reject(error);
  }
);

// Token 刷新状态
let isRefreshing = false;
let failedQueue: Array<{
  resolve: () => void;
  reject: (error: Error) => void;
}> = [];

const processQueue = (error: Error | null) => {
  failedQueue.forEach((prom) => {
    if (error) {
      prom.reject(error);
    } else {
      prom.resolve();
    }
  });
  failedQueue = [];
};

// 响应拦截器
request.interceptors.response.use(
  (response: AxiosResponse) => {
    const data = response.data;

    // Opt-out: blob downloads needing custom response headers (e.g. X-Cache-Hit,
    // X-Gold-Materialized-At from /api/smartbi/.../revenue-report/generate) must
    // bypass the envelope unwrap below. Callers set `_keepResponse: true` to
    // receive the raw AxiosResponse — preserves both `.data` (blob) and
    // `.headers` (with backend-set custom headers).
    const cfg0 = response.config as { _keepResponse?: boolean };
    if (cfg0._keepResponse) {
      return response;
    }

    // Defensive: reject HTML responses that leaked through (routing misconfiguration).
    // When an API URL hits a non-proxied path, Vite SPA fallback returns index.html
    // with 200 OK. Without this guard, axios returns {success:true, data:"<HTML>"}
    // and downstream code silently iterates characters of the HTML string.
    // See R20-F2: workflow-designer rendered 766 empty 📦 tiles for this reason.
    if (typeof data === 'string' && data.trimStart().startsWith('<')) {
      const url = response.config?.url || '(unknown)';
      const msg = `API 路由错误: ${url} 返回了 HTML (期望 JSON). 检查后端 @RequestMapping 或 nginx 代理规则.`;
      if (!isClientErrorCollector(response.config?.url)) {
        void reportClientError({
          category: 'request_failure',
          route: url,
          method: response.config?.method,
          status: response.status,
          errorCode: 'ROUTING_ERROR',
          parentCorrelationId: correlationIdFrom(response.config?.headers),
          source: 'web-admin',
        });
      }
      showMessage(msg, 'error');
      return rejectReportedApiError(new ApiError(msg, 'ROUTING_ERROR'));
    }

    // 如果响应已经是标准格式
    if (data && typeof data.success === 'boolean') {
      if (!data.success) {
        recordTourApiFailure('response');
        // Respect _silent on success=false too (Apr 21 2026): previously
        // this branch unconditionally fired a red toast even when the
        // caller set _silent=true (e.g. workflow-designer optional
        // state-machine fetch → new factory with no SM got a toast
        // "状态机配置不存在" on every page mount).
        const cfg = response.config as { _silent?: boolean };
        const rich = (data as Record<string, string | null>);
        if (!isClientErrorCollector(response.config?.url)) {
          void reportClientError({
            category: 'request_failure',
            route: response.config?.url,
            method: response.config?.method,
            status: response.status,
            errorCode: rich.errorCode || (typeof data.code === 'string' ? data.code : undefined),
            parentCorrelationId: correlationIdFrom(response.config?.headers),
            source: 'web-admin',
          });
        }
        const failureMessage = aiFailureMessage(data) ?? data.message;
        const nestedFailure = data.data && typeof data.data === 'object'
          ? data.data as { errorCode?: unknown; code?: unknown }
          : undefined;
        const failureResponseCode = rich.errorCode ?? nestedFailure?.errorCode ?? data.code ?? nestedFailure?.code;
        const failureCode = typeof failureResponseCode === 'string' ? failureResponseCode : null;
        const localizedFailureMessage = isKnownBusinessErrorCode(failureCode)
          ? businessErrorMessage(failureCode, failureMessage, t) ?? failureMessage
          : failureMessage;
        if (!cfg._silent) {
          showRichError(localizedFailureMessage || t('errors.operation_failed'), {
            actionHint: localizedFailureMessage !== failureMessage ? undefined : rich.actionHint,
            severity: rich.severity,
            hintTarget: rich.hintTarget,
            gateDiagnoses: extractGateDiagnoses(data.data),
          });
        }
        return rejectReportedApiError(new ApiError(
          localizedFailureMessage,
          failureCode || failureResponseCode,
          undefined,
          rich.actionHint,
          data.data,
        ));
      }
      // PROTO-Q41: 工序时限「只警告」档 —— 投料成功了, 但要让人看到超时 / 没登记解冻的那句警告
      const timeLimitWarning = timeLimitWarningOf(data);
      if (timeLimitWarning && !(response.config as { _silent?: boolean })._silent) {
        void import('@/utils/singletonNotification').then(({ showSingletonNotification }) => {
          showSingletonNotification({
            title: t('errors.time_limit_title'),
            message: timeLimitWarning,
            type: 'warning',
            duration: 0,
            showClose: true,
          });
        });
      }
      return data;
    }

    // 包装为标准格式
    return {
      success: true,
      data: data,
      message: 'OK'
    };
  },
  async (error: AxiosError<ApiResponse>) => {
    if (error.code === 'FACTORY_VIEW_INVALID' || error.code === 'FACTORY_VIEW_READ_ONLY') return Promise.reject(error);
    const originalRequest = error.config as InternalAxiosRequestConfig & {
      _retry?: boolean;
      _silent?: boolean;
      _handledErrorCodes?: string[];
    };
    const status = error.response?.status;
    if (status === 401 && isTourFrame()) return Promise.reject(error);

    // A view token is never refreshed with the platform session. Keep the
    // explicit expired state so subsequent calls fail closed as well.
    if (status === 401 && isFactoryViewRequest(originalRequest ? request.getUri(originalRequest) : '', originalRequest?.method)) {
      window.dispatchEvent(new CustomEvent('cretas:factory-view-expired'));
      return Promise.reject(new ApiError(t('errors.factory_view_expired'), 'FACTORY_VIEW_EXPIRED', 401));
    }

    // Apr 20 Bug BR-01 fix: 用户点浏览器回退/路由切换时, 进行中的 axios 请求会被 abort,
    // 抛 AxiosError code=ERR_CANCELED, message='canceled'. 之前默认路径会走 showMessage
    // 弹 "canceled" toast, 用户困惑. 正确做法是静默 reject (调用方通常 await with
    // .catch 或 Promise.allSettled, 不会 surface 给用户).
    if (axios.isCancel?.(error) || error.code === 'ERR_CANCELED' || error.message === 'canceled') {
      return Promise.reject(error);
    }

    // Keep diagnostics independent from Axios so a collector outage cannot recurse into this
    // interceptor. The reporter strips messages, payloads, query strings, and credentials.
    if (!isClientErrorCollector(originalRequest?.url)) {
      reportRequestFailure(error);
    }

    // 认证接口自身返回的 401 不是"会话过期", 而是"这次认证请求被拒" —— 最常见的就是
    // 用户名或密码错误。走下面的 refresh 分支会必然失败 (压根没有有效 refresh cookie),
    // 然后把后端的真实文案 ("用户名或密码错误" + actionHint "请检查用户名和密码后重试"
    // + hintTarget "password") 换成一句方向完全相反的"登录已过期,请重新登录" ——
    // 用户被指去重新登录, 而不是去检查密码。
    // 登录页 (views/login/index.vue) 正是因为"拦截器会透出服务端 message"才删掉了自己的
    // 错误提示 (#280), 那个前提对 401 一直不成立, 于是登录失败没有任何正确提示。
    // 让认证接口的 401 落到下面的通用分支, 原样透出后端 message + actionHint
    // (fool-proof-design「4 位一体」)。
    const requestUrl = originalRequest?.url || '';
    const isAuthEndpoint = /\/auth\/(unified-login|login|demo-login|refresh|logout)$/.test(requestUrl);

    // 401 未授权 - 尝试刷新 token via cookie
    if (status === 401 && !originalRequest._retry && !isAuthEndpoint) {
      if (isRefreshing) {
        // 如果正在刷新，将请求加入队列
        return new Promise<void>((resolve, reject) => {
          failedQueue.push({ resolve, reject });
        })
          .then(() => {
            // Cookie is already refreshed by the server, just retry
            return request(originalRequest);
          })
          .catch((err) => Promise.reject(err));
      }

      originalRequest._retry = true;
      isRefreshing = true;

      try {
        // Refresh token is in an HttpOnly cookie scoped to the refresh path.
        // The server reads it from the cookie and sets updated cookies in the response.
        const response = await axios.post<ApiResponse<{ accessToken: string; refreshToken: string }>>(
          `${import.meta.env.VITE_API_BASE_URL || '/api/mobile'}/auth/refresh`,
          {},
          {
            withCredentials: true,
            headers: { 'X-Client-Type': 'web', [languageHeader]: requestLanguage() }
          }
        );

        if (response.data.success) {
          // Update localStorage fallback token
          const newToken = (response.data.data as Record<string, string>)?.accessToken
            || (response.data.data as Record<string, string>)?.token;
          if (newToken) {
            localStorage.setItem('cretas_access_token', newToken);
          }
          processQueue(null);
          return request(originalRequest);
        } else {
          throw new Error('Token refresh failed');
        }
      } catch (refreshError) {
        processQueue(refreshError as Error);

        // 刷新失败，清除本地状态并跳转登录。
        // access token 必须一起清 (与 store/modules/auth.ts clearAuth 保持一致): 留着它,
        // 请求拦截器会继续把这个已失效的 token 挂到后续每个请求的 Authorization 头上,
        // 于是每个请求都再走一遍 401 → refresh 失败 → 又一条 sticky toast。
        localStorage.removeItem('cretas_user');
        localStorage.removeItem('cretas_access_token');

        // 延迟跳转，避免循环依赖
        setTimeout(async () => {
          const router = await getRouter();
          router.push('/login');
        }, 0);

        showMessage(t('errors.session_expired'), 'error');
        return Promise.reject(refreshError);
      } finally {
        isRefreshing = false;
      }
    }

    // 403 禁止访问 — always blocking (per user 进阶方向 2)
    if (status === 403) {
      const backendMsg = error.response?.data?.message || t('errors.permission_denied');
      const rich = (error.response?.data as unknown as Record<string, string | null>) || {};
      if (!originalRequest._silent) {
        showRichError(backendMsg, {
          actionHint: rich.actionHint,
          severity: rich.severity || 'BLOCKING',
          hintTarget: rich.hintTarget,
        });
      }
      return rejectReportedApiError(new ApiError(t('errors.forbidden'), 'FORBIDDEN', 403));
    }

    // 404 Spring 默认 NoResourceFoundException 的"请求资源不存在"对用户太神秘,
    // 常见根因其实是: (a) 后端该接口没上线 / (b) URL 前端拼错 / (c) 权限 interceptor 已 reject
    // 给出明确提示 + 路径,让用户/开发都能立刻定位 (Apr 18 2026 bug #50)。
    if (status === 404) {
      const backendMsg = error.response?.data?.message || '';
      const method = String(originalRequest?.method || '').toUpperCase();
      const url = originalRequest?.url || '';
      const isSpringDefault = /资源不存在|no\s*resource|not\s*found/i.test(backendMsg);
      // 接口路径只写 console，不展示给用户；同一句文案不带路径，并发多个 404 会被 showMessage 去重成一条。
      if (isSpringDefault || !backendMsg) console.warn(`[api 404] ${method} ${url}`);
      const friendly = isSpringDefault || !backendMsg
        ? t('errors.not_found')
        : backendMsg;
      // Sprint 12 Phase D (#266): business-level 404 (e.g. 指标不存在) carries actionHint +
      // hintTarget — render rich notification with next-action button instead of plain toast.
      // This fixes audit A9 silent-failure: 指标 404 was 4-位一体 incomplete (no next-action).
      // Generic Spring 404s (no actionHint) fall through to the existing friendly showMessage.
      const rich404 = (error.response?.data as unknown as Record<string, string | null>) || {};
      if (!originalRequest._silent) {
        if (rich404.actionHint) {
          showRichError(friendly, {
            actionHint: rich404.actionHint,
            severity: rich404.severity || 'warning',
            hintTarget: rich404.hintTarget,
          });
        } else {
          showMessage(friendly, 'error');
        }
      }
      return rejectReportedApiError(new ApiError(friendly, 'NOT_FOUND', 404));
    }

    // 410 Gone — Phase 2A SmartBI Java→Python 迁移完成 (PR #205 + chat 8 audit PR #214 §5.1, 2026-05-09).
    // 23 个 SmartBI Analysis endpoint 在 Java 端 stub 成 410, body 含
    // `SMARTBI_MIGRATED: endpoint moved to Python {NEW_PATH}` 英文消息.
    // 正常 75 个客户 factory 走 nginx regex 路由到 Python 返 200; 此 410 只在
    // (a) F999 测试 factory / (b) nginx 漏配 factory / (c) 直连后端 dev 调试 触发.
    // 把 raw 英文 message 转成友好中文 + dev console 警告便于排查.
    if (status === 410) {
      const rawMsg = (error.response?.data?.message as string | undefined) || '';
      const isMigrated = rawMsg.startsWith('SMARTBI_MIGRATED:');
      if (isMigrated) {
        // dev console hint — surface nginx routing gap if any
        console.warn('[SMARTBI_MIGRATED] backend 410 — nginx may not route this path to Python:', rawMsg);
      }
      if (!originalRequest._silent) {
        showMessage(
          isMigrated
            ? t('errors.feature_moved_hint')
            : (rawMsg || t('errors.gone')),
          'warning'  // warning level (3s auto-dismiss) vs error (sticky)
        );
      }
      return rejectReportedApiError(new ApiError(
        isMigrated ? t('errors.feature_moved') : (rawMsg || t('errors.gone')),
        isMigrated ? 'SMARTBI_MIGRATED' : 'GONE',
        410
      ));
    }

    // 其他错误 — Apr 19 2026 Bug #58: 5xx/网络断开时 axios 默认 error.message 是英文
    // "Request failed with status code 502",用户看不懂。映射为中文 friendly 文案,
    // 特别对 502/503/504 (nginx 网关 / upstream 未就绪 / 超时) 给出具体指引。
    const rawMessage = aiFailureMessage(error.response?.data) ?? error.response?.data?.message as string | undefined;
    const isAxiosDefault = !!error.message && /^Request failed with status code/i.test(error.message);
    let message: string;
    if (rawMessage) {
      message = rawMessage;
    } else if (status === 502 || status === 504) {
      message = t(status === 502 ? 'errors.gateway_unavailable' : 'errors.gateway_timeout');
    } else if (status === 503) {
      message = t('errors.service_busy');
    } else if (status === 500) {
      message = t('errors.server_error');
    } else if (typeof status === 'number' && status >= 500) {
      message = t('errors.service_error', { status });
    } else if (error.code === 'ECONNABORTED' || error.code === 'ETIMEDOUT') {
      message = t('errors.timeout');
    } else if (error.code === 'ERR_NETWORK' || isAxiosDefault || !error.message) {
      message = i18n.global.t('errors.network');
    } else {
      message = error.message;
    }
    // FK_BLOCK 防呆导航 (fool-proof-design Rule 5: dead-end → 导航)
    // 后端 DELETE FK violation 命中 FK_MODULE_MAP → status=409 + errorCode=FK_BLOCK
    // + message=中文 + actionHint=前往XX + hintTarget=targetRoute
    // 用 ElMessageBox.confirm 询问用户是否跳转，确认则带 _returnTo 参数导航
    const richAll = (error.response?.data as unknown as Record<string, string | null>) || {};
    if (status === 409 && richAll.errorCode === 'FK_BLOCK' && !originalRequest._silent) {
      const fkMessage = (error.response?.data?.message as string) || t('errors.delete_referenced');
      const fkHint = richAll.actionHint || t('errors.delete_reference_hint');
      const targetRoute = richAll.hintTarget;
      try {
        const { ElMessageBox } = await import('element-plus');
        await ElMessageBox.confirm(
          `${fkMessage}\n\n${fkHint}`,
          t('errors.delete_blocked'),
          {
            confirmButtonText: t('errors.review_now'),
            cancelButtonText: t('errors.review_later'),
            distinguishCancelAndClose: true,
            type: 'warning',
          }
        );
        // 用户确认 → 跳转目标模块，携带 _returnTo 参数
        if (targetRoute) {
          const router = await getRouter();
          const currentRoute = router.currentRoute.value;
          const returnTo = encodeURIComponent(currentRoute.fullPath);
          const separator = targetRoute.includes('?') ? '&' : '?';
          router.push(`${targetRoute}${separator}_returnTo=${returnTo}`);
        }
      } catch {
        // 用户选择「稍后处理」或关闭弹窗 — 静默
      }
      return rejectReportedApiError(new ApiError(fkMessage, 'FK_BLOCK', 409));
    }

    // T144 MATERIAL_UOM_UNCONFIGURED 防呆导航 (fool-proof-design Rule 5: dead-end → 导航).
    // 注: 原料称重入库, 库存校验以称重批次单位(kg)为口径, BOM 克(g)↔kg 自动换算 →
    // 称重原料不再触发此 409. 现在此 409 = BOM 单位与库存单位维度不可换算 (e.g. 个 vs kg)
    // 的真实配置错误 (安全网), 引导用户核对/修正物料单位配置 (原料管理页).
    // 权限门控: 仅当用户可访问 warehouse 模块时才提供跳转 (镜像 T136 canAccess pattern).
    if (status === 409 && richAll.errorCode === 'MATERIAL_UOM_UNCONFIGURED' && !originalRequest._silent) {
      const uomMessage = (error.response?.data?.message as string)
        || t('errors.unit_conversion_failed');
      const uomHint = richAll.actionHint || t('errors.unit_conversion_hint');
      try {
        // 2026-09-07 (清单收敛刀 A): 原来 await import('@/utils/permission') 读的是一份没人维护的第三份手写矩阵
        // (legacy read_write 值域, 与 L1 漂), 现在用 permission store —— 它是 L1+L2 (DB) 优先、fallback 兜底的同一份真值。
        const { usePermissionStore } = await import('@/store/modules/permission');
        const canConfig = usePermissionStore().canAccess('warehouse');
        const { ElMessageBox } = await import('element-plus');
        if (canConfig) {
          await ElMessageBox.confirm(
            `${uomMessage}\n\n${uomHint}`,
            t('errors.unit_conversion_title'),
            {
              confirmButtonText: t('errors.review_units'),
              cancelButtonText: t('errors.review_later'),
              distinguishCancelAndClose: true,
              type: 'warning',
            }
          );
          // 用户确认 → 跳转原料管理页, 携带 _returnTo 便于回到原页面
          const router = await getRouter();
          const currentRoute = router.currentRoute.value;
          const returnTo = encodeURIComponent(currentRoute.fullPath);
          router.push(`/warehouse/material-types?_returnTo=${returnTo}`);
        } else {
          // 无权限配置 → 仅显示信息 + 提示联系管理员 (不给 dead-end 跳转)
          await ElMessageBox.alert(
            `${uomMessage}\n\n${uomHint}\n\n(需要仓库管理权限配置, 请联系管理员)`,
            t('errors.unit_conversion_title'),
            { confirmButtonText: t('errors.acknowledge'), type: 'warning' }
          );
        }
      } catch {
        // 用户选择「稍后处理」或关闭弹窗 — 静默
      }
      return rejectReportedApiError(new ApiError(uomMessage, 'MATERIAL_UOM_UNCONFIGURED', 409, uomHint));
    }

    // 409 differentiation (R24 P2 real-window finding; narrowed 2026-09-02 —
    // LIUSHANMEN 走查: 好几个 BusinessException(409) 没配 hint, 而当时的判据把
    // "没配 hint" 直接读成"这是乐观锁, 调用方会自己弹框", 于是整条 toast 被吞掉,
    // 用户看到的是操作被拒但**什么提示都没有**):
    //   - True optimistic lock 409: GlobalExceptionHandler.handleOptimisticLockException
    //     emits errorCode="OPTIMISTIC_LOCK_CONFLICT" — 且自 AUD-4 (2026-05-20) 起
    //     **恒带** actionHint("请刷新页面查看最新数据后再编辑")。少数调用方
    //     (suppliers/customers/sales-orders/DynamicModulePage) 仍在自己的 catch 里
    //     检查 `status===409 && !actionHint` 弹自定义"并发编辑冲突"确认框 —
    //     那是给**没有** actionHint 的旧后端行为设计的; 真正的乐观锁响应现在必有
    //     actionHint, 会先被下面的 rich toast 接住, 那些自定义确认框实际已很少触发。
    //   - Business 409 without hint (本次要修的那一类): BusinessException(409, msg)
    //     忘了 .withHint(...) —— 以及 ResponseStatusException(HttpStatus.CONFLICT, ...)
    //     这类完全不带 actionHint 的路径。旧判据 `!actionHint && !hintTarget` 把这两类
    //     跟"乐观锁, 调用方会自己处理"混为一谈, 一并噤声。收窄成只按**真正的判别信号**
    //     (errorCode) 识别乐观锁, 其余一律走下面的 showRichError → 至少落一条
    //     sticky toast 展示后端原始 message, 不再是"点了没反应"。
    //   - Business 409 with hint: BusinessException(409, ...).withHint(...) emits
    //     {code:409, message:.., actionHint:.., hintTarget:..}. R18+R21+R23 invariants
    //     (DRAFT/CANCELLED/PRE_FINANCE SO/PO blocked from /finance/receivable,
    //     /finance/payable, /finance/invoices/request, /finance/payments/record, etc.)
    //     all use this path — unaffected by this narrowing.
    const rich = (error.response?.data as unknown as Record<string, string | null>) || {};
    const nestedResponse = error.response?.data?.data && typeof error.response.data.data === 'object'
      ? error.response.data.data as { errorCode?: unknown; code?: unknown }
      : undefined;
    const responseCode = rich.errorCode ?? nestedResponse?.errorCode
      ?? error.response?.data?.code ?? nestedResponse?.code;
    const businessCode = typeof responseCode === 'string' ? responseCode : null;
    const localizedBusinessMessage = status === 409 && isKnownBusinessErrorCode(businessCode)
      ? businessErrorMessage(businessCode, message, t)
      : null;
    const displayedMessage = localizedBusinessMessage ?? message;
    const isVanillaOptimisticLock = status === 409 && rich.errorCode === 'OPTIMISTIC_LOCK_CONFLICT';
    const isCallerHandledConflict = status === 409
      && typeof rich.errorCode === 'string'
      && originalRequest._handledErrorCodes?.includes(rich.errorCode) === true;
    // Allow callers to suppress error toast via _silent config flag
    if (!originalRequest._silent && !isVanillaOptimisticLock && !isCallerHandledConflict) {
      showRichError(displayedMessage, {
        actionHint: localizedBusinessMessage ? undefined : rich.actionHint,
        severity: rich.severity,
        hintTarget: rich.hintTarget,
        gateDiagnoses: extractGateDiagnoses(error.response?.data?.data),
      });
    }

    const rejection = new ApiError(
      displayedMessage,
      localizedBusinessMessage ? businessCode : responseCode as string | undefined,
      status,
      localizedBusinessMessage ? null : rich.actionHint || null,
      error.response?.data?.data,
    );
    if (Array.isArray(rich.heldBatches)) Object.assign(rejection, { heldBatches: rich.heldBatches });
    return rejectReportedApiError(rejection);
  }
);

export default request;

// 便捷方法
//
// Tier 1 vue-tsc cleanup (2026-05-09): default T = ApiData (alias for `any`) so
// untyped calls don't poison call sites with `unknown`. Callers should still
// supply explicit `<ResponseType>` for new code; default exists ONLY as the
// historical baseline for ~800 legacy call sites that never typed their
// responses. Continues PR #240 cleanup. See also PageData / ListData type
// helpers in @/types/api for paginated responses.
//
// IMPORTANT: This is NOT a license to skip typing — new call sites should pass
// explicit type parameters. The default exists to unblock vue-tsc CI rollout
// without 800+ targeted edits in one PR.

export const get = <T = ApiData>(url: string, config?: object): Promise<ApiResponse<T>> => {
  return request.get(url, config);
};

export const post = <T = ApiData>(url: string, data?: object, config?: object): Promise<ApiResponse<T>> => {
  return request.post(url, data, config);
};

export const put = <T = ApiData>(url: string, data?: object, config?: object): Promise<ApiResponse<T>> => {
  return request.put(url, data, config);
};

export const patch = <T = ApiData>(url: string, data?: object, config?: object): Promise<ApiResponse<T>> => {
  return request.patch(url, data, config);
};

export const del = <T = ApiData>(url: string, config?: object): Promise<ApiResponse<T>> => {
  return request.delete(url, config);
};

// Admin API 便捷方法 — 绕过 /api/mobile baseURL，直接使用绝对路径
// 用于 /api/admin/* 等非 /api/mobile 前缀的后端接口
const adminBaseURL = import.meta.env.VITE_API_BASE_URL ? '' : '';
export const adminGet = <T = ApiData>(url: string, config?: object): Promise<ApiResponse<T>> => {
  return request.get(url, { ...config, baseURL: adminBaseURL });
};
export const adminPost = <T = ApiData>(url: string, data?: object, config?: object): Promise<ApiResponse<T>> => {
  return request.post(url, data, { ...config, baseURL: adminBaseURL });
};
export const adminPut = <T = ApiData>(url: string, data?: object): Promise<ApiResponse<T>> => {
  return request.put(url, data, { baseURL: adminBaseURL });
};
export const adminDel = <T = ApiData>(url: string): Promise<ApiResponse<T>> => {
  return request.delete(url, { baseURL: adminBaseURL });
};
