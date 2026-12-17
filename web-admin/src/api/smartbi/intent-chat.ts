/**
 * Java AIIntentService chat client — single client for both Tool-Skill
 * orchestration AND LLM-fallback. Used by AIQuery.vue to unify the AI Chat
 * surface (one entry point, all 337 Tools reachable).
 *
 * Endpoint: POST /api/mobile/{factoryId}/ai-intents/execute
 */
import request from '../request';
import type { ReplyHealth } from './degradedNotice';

export interface WriteNotAllowed {
  type: 'WRITE_NOT_ALLOWED_HERE';
  intentCode: string | null;
  destination: 'WEB_AI_OPERATE' | null;
}

export interface IntentExecuteResponse extends ReplyHealth {
  intentRecognized: boolean;
  intentCode: string | null;
  intentName: string | null;
  status: string;            // SUCCESS / COMPLETED / NEED_MORE_INFO / NEED_CLARIFICATION / CONVERSATION_CONTINUE / FAILED / ERROR
                             // + AI read/write tabs (2026-07-23): READ_MODE_WRITE_BLOCKED / WRITE_CONFIRM_REQUIRED /
                             //   PREVIEW / DEMO_WRITE_BLOCKED / PENDING_APPROVAL / NO_PERMISSION / PERMISSION_DENIED
  message: string;
  formattedText: string;
  kbOutcome?: 'cannot_confirm';
  permissionDenialSource?: 'MODEL_CHOICE' | 'PREFLIGHT';
  writeNotAllowed?: WriteNotAllowed;
  clarificationQuestions?: string[] | null;
  /** NEED_CLARIFICATION 的可点选项: actionCode=SELECT_INTENT 的 actionName 是要重问的问题。 */
  suggestedActions?: Array<{ actionCode?: string; actionName?: string }> | null;
  sessionId?: string | null;
  pagination?: {
    pageInfo: { totalPages: number | null };
    displayPage: number;
    token: string;
    canGoNext: boolean;
    canGoPrevious: boolean;
  } | null;
  /** AI read/write separation (2026-07-23): which mode the backend resolved. */
  aiMode?: string;           // "READ" | "WRITE"
  /** Permission code required by the blocked intent, e.g. "inventory:write". */
  requiredPermission?: string | null;
  /**
   * TCC preview-confirm binding (P1.5): present on PREVIEW responses of write
   * tools. Confirm by POSTing /ai-intents/confirm with the token header.
   */
  confirmableAction?: {
    confirmToken: string;
    commandDigest: string;
    expiresAt: string;        // ISO instant
    expiresInSeconds?: number;
    description?: string;
    previewData?: Record<string, unknown> | null;
    // 写操作影响契约 (2026-07-24): 改前/改后对比 + 影响说明 + 风险档
    currentValues?: Record<string, unknown> | null;
    newValues?: Record<string, unknown> | null;
    impactSummary?: string | null;
    actionType?: string | null;   // WRITE | UPDATE | DELETE | ...
    riskLevel?: string | null;    // LOW | MEDIUM | HIGH | CRITICAL
  } | null;
  /**
   * FRESH path: Tool's `buildSimpleResult(msg, data)` data lands here as
   * `{data: {download_url, summary, ...}}`. CACHE path: this is null and
   * the whole response is stringified into `message` (with "(缓存结果) " prefix).
   */
  resultData?: {
    data?: {
      download_url?: string;
      summary?: Record<string, unknown>;
      [key: string]: unknown;
    };
    [key: string]: unknown;
  } | null;
}

export interface ChatExecuteOptions {
  sessionId?: string;
  pageAction?: PageAction;
  paginationToken?: string;
  skipSlotFilling?: boolean;
  context?: Record<string, unknown>;
  /** AI read/write tabs: READ = 咨询 tab (write intents blocked), OPERATE = 操作 tab. Omitted = OPERATE (backend default). */
  mode?: 'READ' | 'OPERATE';
  /** TCC: re-send after WRITE_CONFIRM_REQUIRED to get a PREVIEW + confirmableAction without executing. */
  previewOnly?: boolean;
}

export type PageAction = 'NEXT' | 'PREVIOUS';

export interface IntentFeedbackPayload {
  userInput: string;
  matchedIntentCode: string;
  correctIntentCode?: string | null;
  isCorrect: boolean;
  sessionId?: string;
  userFeedback?: string;
}

/** Same-user purchase readback. A draft is not a business approval. */
export interface PurchaseTaskOutcome {
  grantId: string;
  state: string;
  purchaseOrderId: string | null;
  grossAmount: number | string | null;
  quantity: number | string | null;
  version: number | null;
  replay: boolean;
}

export async function executeIntent(
  factoryId: string,
  userInput: string,
  options: ChatExecuteOptions = {},
): Promise<IntentExecuteResponse> {
  const body: Record<string, unknown> = { userInput };
  if (options.sessionId) body.sessionId = options.sessionId;
  if (options.pageAction) {
    body.pageAction = options.pageAction;
    body.paginationToken = options.paginationToken;
  }
  if (options.skipSlotFilling) body.skipSlotFilling = true;
  if (options.context) body.context = options.context;
  if (options.mode) body.mode = options.mode;
  if (options.previewOnly) body.previewOnly = true;

  const res = await request.post(
    `/${factoryId}/ai-intents/execute`,
    body,
    { timeout: 90_000 },
  );
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const envelope = res as any;
  return (envelope.data ?? envelope) as IntentExecuteResponse;
}

class ConfirmationNotSentError extends Error {
  readonly confirmationNotSent = true;
  constructor() {
    super('确认请求未发送：当前浏览器无法安全确认，请使用安全连接后重试。');
    this.name = 'ConfirmationNotSentError';
  }
}

/** Reusing a proof/snapshot preserves its opaque attempt identity after response loss. */
async function confirmationIdentity(
  factoryId: string, token: string, payload: { commandDigest: string; expiresAt: string },
): Promise<string> {
  if (!globalThis.crypto?.subtle) {
    throw new Error('当前浏览器无法安全确认，请使用安全连接后重试。');
  }
  const bytes = new TextEncoder().encode(JSON.stringify([
    factoryId, token, payload.commandDigest, payload.expiresAt,
  ]));
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  return `confirm-${Array.from(new Uint8Array(digest), (value) => value.toString(16).padStart(2, '0')).join('')}`;
}

/**
 * TCC confirm: execute a previously previewed write action.
 * Token travels in the X-Cretas-Confirmation-Token header; the body carries
 * EXACTLY {commandDigest, expiresAt, requestId, idempotencyKey} — the backend
 * rejects unknown fields.
 */
export async function confirmIntentAction(
  factoryId: string,
  confirmToken: string,
  payload: { commandDigest: string; expiresAt: string },
): Promise<IntentExecuteResponse> {
  let identity: string;
  try {
    identity = await confirmationIdentity(factoryId, confirmToken, payload);
  } catch {
    // Only preparation errors get this marker. A POST failure can have committed.
    throw new ConfirmationNotSentError();
  }
  const body = {
    commandDigest: payload.commandDigest,
    expiresAt: payload.expiresAt,
    requestId: identity,
    idempotencyKey: identity,
  };
  const res = await request.post(
    `/${factoryId}/ai-intents/confirm`,
    body,
    {
      timeout: 90_000,
      headers: { 'X-Cretas-Confirmation-Token': confirmToken },
    },
  );
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const envelope = res as any;
  return (envelope.data ?? envelope) as IntentExecuteResponse;
}

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/** Query only; an unknown result must never trigger another confirmation. */
export async function getPurchaseTaskGrantStatus(
  factoryId: string, grantId: string,
): Promise<PurchaseTaskOutcome> {
  if (!factoryId || !grantId) throw new Error('缺少采购处理参考，无法查询。');
  const response: unknown = await request.get(
    `/${encodeURIComponent(factoryId)}/ai-purchase-task-grants/${encodeURIComponent(grantId)}`,
  );
  if (record(response) && response.success === false) throw new Error('采购处理状态查询失败。');
  const data = record(response) && 'data' in response ? response.data : response;
  if (!record(data) || data.grantId !== grantId || typeof data.state !== 'string' || !data.state) {
    throw new Error('采购处理状态无法核对，请到采购模块查看。');
  }
  return {
    grantId,
    state: data.state,
    purchaseOrderId: typeof data.purchaseOrderId === 'string' ? data.purchaseOrderId : null,
    grossAmount: typeof data.grossAmount === 'number' || typeof data.grossAmount === 'string' ? data.grossAmount : null,
    quantity: typeof data.quantity === 'number' || typeof data.quantity === 'string' ? data.quantity : null,
    version: typeof data.version === 'number' ? data.version : null,
    replay: data.replay === true,
  };
}

export async function submitIntentFeedback(
  factoryId: string,
  payload: IntentFeedbackPayload,
): Promise<boolean> {
  try {
    await request.post(`/${factoryId}/ai-intents/feedback`, payload);
    return true;
  } catch (e) {
    console.warn('[intent-feedback] submit failed:', e);
    return false;
  }
}

/** Fetch cached xlsx by cache_key for user-clicked download. */
export async function fetchCachedXlsx(
  factoryId: string,
  cacheKey: string,
): Promise<Blob> {
  const url = `/api/smartbi/${factoryId}/revenue-report/download/${cacheKey}`;
  const res = await request.get(url, {
    baseURL: '',
    responseType: 'blob',
    _keepResponse: true,
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
  } as any);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  return ((res as any).data ?? res) as Blob;
}
