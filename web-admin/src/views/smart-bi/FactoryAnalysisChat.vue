<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { ChatDotRound, Download, Search, Refresh } from '@element-plus/icons-vue';
import { useRoute } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { ApiError } from '@/types/api';
import { toDateString } from '@/utils/dateFormat';
import { useT } from '@/i18n-pilot/useT';
import PeriodSelector, { type PeriodSelection } from '@/components/smartbi/PeriodSelector.vue';
import { getUploadHistory, type UploadHistoryItem } from '@/api/smartbi/upload';
import { markAnalysisUnhelpful } from '@/api/smartbi/analysis-feedback';
import type { FactoryChartPeriodType, FactoryChartSource, FactoryRecommendation, FactoryJointUploads } from '@/api/smartbi/factory-charts';
import {
  postFactoryAnalysis,
  SANDBOX_ANALYSIS_UNAVAILABLE,
  type FactoryAnalysisCatalogItem,
  type FactoryAnalysisData,
  type FactoryAnalysisFact,
  type FactoryAnalysisPeriodSnapshot,
  type FactoryAnalysisPointFocus,
  type FactoryAnalysisRequest,
} from '@/api/smartbi/factory-analysis';
import { periodSelectionToRequest } from './financialDashboardState';
import FactoryChartCanvas from './FactoryChartCanvas.vue';
import FactoryChartDetails from './FactoryChartDetails.vue';
import type { FactoryDetailRefreshScope } from './factoryChartDetailRefresh';
import { sameJointUploads, validJointUploads } from './factoryJointUploads';
import { buildFactoryChartExportPayload, captureFactoryChartImages, downloadFactoryChartExport } from './factoryChartExport';
import { readAskHistory, saveAskHistoryMessage, type StoredAskMessage } from '@/api/smartbi/askHistory';
import { storedSignature } from './askAnswerHistory';
import {
  factoryAnalysisSessionKey,
  fromStoredTurn,
  restoredWriteBack,
  toStoredTurn,
  type FactoryHistoryTurn,
} from './factoryAnalysisHistory';

interface ChatTurn {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  status?: FactoryAnalysisData['status'];
  recommendations?: FactoryRecommendation[];
  facts?: FactoryAnalysisFact[];
  limitations?: string[];
  sourceErrors?: FactoryAnalysisData['sourceErrors'];
  followUps?: string[];
  clarification?: boolean;
  clarificationHasSubjects?: boolean;
  loading?: boolean;
  cacheToken?: string;
  feedback?: 'sending' | 'sent' | 'error';
  question?: string;
  scopeKey?: string;
  /** Read back with amounts hidden (B335); never written back except its feedback. */
  priceMasked?: boolean;
  /** Read back after a price permission was revoked: charts/facts removed, ask again. */
  permissionChanged?: boolean;
  metadata?: {
    source: FactoryChartSource;
    sourceLabel: string;
    periodLabel: string;
    period: FactoryAnalysisPeriodSnapshot;
    scopeLabel?: string;
    selectedIds: string[];
    detailScope?: FactoryDetailRefreshScope;
  };
}

interface FactoryRouteScope {
  source: FactoryChartSource;
  uploadId: number | null;
  period: PeriodSelection;
  analysisSubject: string | null;
  jointRequested: boolean;
  inspectionUploadId: number | null;
  costUploadId: number | null;
}

async function sendAnalysisFeedback(turn: ChatTurn) {
  if (!turn.cacheToken || turn.feedback === 'sending' || turn.feedback === 'sent') return;
  turn.feedback = 'sending';
  turn.feedback = await markAnalysisUnhelpful(turn.cacheToken) ? 'sent' : 'error';
}

type ChartPeriodSnapshot = FactoryAnalysisPeriodSnapshot & { periodType: FactoryChartPeriodType };

interface AcceptedAnswerScope {
  source: FactoryChartSource;
  uploadId: number | null;
  period: ChartPeriodSnapshot;
  analysisSubject: string | null;
  jointUploads: FactoryJointUploads | null;
}

function queryValue(query: Record<string, unknown>, key: string): string | undefined {
  const value = query[key];
  const text = Array.isArray(value) ? value[0] : value;
  return typeof text === 'string' && text.trim() ? text.trim() : undefined;
}

function positiveInt(value: string | undefined): number | null {
  if (!value || !/^\d+$/.test(value)) return null;
  const number = Number(value);
  return Number.isSafeInteger(number) && number > 0 ? number : null;
}

function validMonth(value: string | undefined): number | null {
  const number = positiveInt(value);
  return number !== null && number <= 12 ? number : null;
}

/** Parse only the narrow scope written by FactoryChartRecommendations. */
function factoryScopeFromRoute(query: Record<string, unknown>): FactoryRouteScope {
  const routeSource = queryValue(query, 'source');
  const upload = positiveInt(queryValue(query, 'upload_id'));
  const source: FactoryChartSource = routeSource === 'upload' && upload ? 'upload' : 'business';
  const yearValue = positiveInt(queryValue(query, 'year'));
  const year = yearValue && yearValue >= 2000 && yearValue <= 2100 ? yearValue : new Date().getFullYear();
  const periodType = queryValue(query, 'period_type');
  const start = validMonth(queryValue(query, 'start_month'));
  const end = validMonth(queryValue(query, 'end_month'));
  let period: PeriodSelection = {
    type: 'year', year, value: String(year), compareEnabled: false, allHistory: true,
  };
  if (periodType === 'year') {
    period = { type: 'year', year, value: String(year), compareEnabled: false, allHistory: false };
  } else if (periodType === 'month_range' && start && end && start <= end) {
    period = {
      type: 'month_range', year, value: [`${year}-${String(start).padStart(2, '0')}`, `${year}-${String(end).padStart(2, '0')}`],
      compareEnabled: false, allHistory: false,
    };
  }
  const subject = queryValue(query, 'analysis_subject');
  return {
    source, uploadId: source === 'upload' ? upload : null, period, analysisSubject: subject?.slice(0, 200) || null,
    jointRequested: source === 'upload' && Boolean(queryValue(query, 'inspection_upload_id') || queryValue(query, 'cost_upload_id')),
    inspectionUploadId: positiveInt(queryValue(query, 'inspection_upload_id')),
    costUploadId: positiveInt(queryValue(query, 'cost_upload_id')),
  };
}

const route = useRoute();
const authStore = useAuthStore();
const initialScope = factoryScopeFromRoute(route.query as Record<string, unknown>);
const factoryId = computed(() => authStore.factoryId || '');
const identityKey = computed(() => JSON.stringify([
  factoryId.value,
  authStore.user?.id ?? '',
  authStore.currentRole,
]));

/** seedQuestion: 图表点 / 成本行下钻带来的问题（含焦点和该点原始行），autoSend 时打开即发送 (B529)。 */
const props = defineProps<{ blacklake?: boolean; seedQuestion?: string; seedPointFocus?: FactoryAnalysisPointFocus; autoSend?: boolean }>();
const { t } = useT();
const source = ref<FactoryChartSource>(initialScope.source);
const uploadId = ref<number | null>(initialScope.uploadId);
const jointMode = ref(initialScope.jointRequested);
const inspectionUploadId = ref<number | null>(initialScope.inspectionUploadId);
const costUploadId = ref<number | null>(initialScope.costUploadId);
const uploads = ref<UploadHistoryItem[]>([]);
const uploadsLoading = ref(false);
const uploadError = ref('');
const period = ref<PeriodSelection>(initialScope.period);
const analysisSubject = ref<string | null>(initialScope.analysisSubject);
const subjectOptions = ref<Array<{ id: string; label: string }>>([]);
const question = ref(props.seedQuestion ? props.seedQuestion.slice(0, 1000)
  : props.blacklake && typeof route.query.q === 'string' ? route.query.q.slice(0, 1000) : '');
onMounted(() => {
  if (props.autoSend && question.value) {
    // A drill-down opens a fresh question: it starts its own history session.
    historyKey = historySessionKey.value;
    dropHistorySession();
    void sendQuestion(question.value, analysisSubject.value, false, undefined, props.seedPointFocus);
  } else {
    void restoreAnswerHistory();
  }
});
const pending = ref(false);
const notice = ref('');
const error = ref('');
const turns = ref<ChatTurn[]>([]);
const turnsElement = ref<HTMLElement | null>(null);
const scopeOpen = ref(false);
let followLatest = true;
function trackScroll() {
  const el = turnsElement.value;
  if (el) followLatest = el.scrollHeight - el.scrollTop - el.clientHeight <= 120;
}
watch(turns, async () => {
  if (!followLatest) return;
  await nextTick();
  const el = turnsElement.value;
  if (el && followLatest) el.scrollTop = el.scrollHeight;
}, { deep: true, flush: 'pre' });
const contextId = ref<string | null>(null);
const catalogOpen = ref(false);
const catalogSearch = ref('');
const catalog = ref<FactoryAnalysisCatalogItem[]>([]);
const requestVersion = ref(0);
const uploadLoadVersion = ref(0);
const lastQuestion = ref('');
const retryQuestion = ref('');
const retryPointFocus = ref<FactoryAnalysisPointFocus>();
const detailsVisible = ref(false);
const detailsCandidate = ref<FactoryRecommendation | null>(null);
const detailsScope = ref<FactoryDetailRefreshScope | null>(null);
const detailsPoint = ref<{ name: string; seriesName?: string; dataIndex?: number }>();
const detailsTurnKey = ref('');
const activeTurnId = ref<string | null>(null);
const exportLoading = ref<'' | 'excel' | 'pdf' | 'ppt'>('');
const lastAcceptedScope = ref<AcceptedAnswerScope | null>(null);
const chartReadyKeys = ref(new Set<string>());
const chartReadyWaiters = new Map<string, Set<() => void>>();
let identityLoadScheduled = false;

// B335-FA: answers (text + the structured answer as this user saw it) survive a refresh.
// Only this tab's session of this entry + factory + user is read; the server binds it to
// the JWT again and re-checks the current price permission on every read.
const historyEntry = props.blacklake ? 'blacklake' : 'main';
const historySessionKey = computed(() => factoryAnalysisSessionKey(historyEntry, factoryId.value, authStore.user?.id));
const historySignatures = new Map<string, string>();
const restoredStored = new Map<string, StoredAskMessage>();
let historyKey = '';
let historyPersistTimer: ReturnType<typeof setTimeout> | undefined;
let historyRestoreAbort: AbortController | undefined;
const HISTORY_SESSION_ID = /^[A-Za-z0-9-]{8,64}$/;

function readHistorySessionId(): string | null {
  try {
    return sessionStorage.getItem(historySessionKey.value);
  } catch {
    return null;
  }
}

function historySessionIdForWrite(): string | null {
  const existing = readHistorySessionId();
  if (existing) return existing;
  const created = id();
  if (!HISTORY_SESSION_ID.test(created)) return null;
  try {
    sessionStorage.setItem(historySessionKey.value, created);
  } catch {
    return null;
  }
  return created;
}

function resetHistoryTracking() {
  clearTimeout(historyPersistTimer);
  historyRestoreAbort?.abort();
  historyRestoreAbort = undefined;
  historySignatures.clear();
  restoredStored.clear();
}

/** The next answer goes to a new session; the abandoned one is flushed first and never read again. */
function startNewHistorySession() {
  resetHistoryTracking();
  historyKey = historySessionKey.value;
  try {
    sessionStorage.removeItem(historySessionKey.value);
  } catch {
    // sessionStorage blocked: nothing is read back either
  }
}

function dropHistorySession() {
  if (!turns.value.length && !pending.value) return;
  persistAnswerHistory();
  startNewHistorySession();
}

async function restoreAnswerHistory() {
  const key = historySessionKey.value;
  historyKey = key;
  const sessionId = readHistorySessionId();
  if (!sessionId) return;
  historyRestoreAbort?.abort();
  const controller = new AbortController();
  historyRestoreAbort = controller;
  const result = await readAskHistory(sessionId, controller.signal);
  if (controller.signal.aborted || key !== historySessionKey.value || result.status !== 'ok') return;
  // The user already asked something while the read was in flight: keep the screen.
  if (turns.value.length || pending.value) return;
  const restored = result.messages.map((stored) => {
    const turn = fromStoredTurn(stored);
    restoredStored.set(turn.id, stored);
    // Rendering works on the turn's own copy; only a feedback change differs from this.
    historySignatures.set(turn.id, storedSignature(restoredWriteBack(stored, turn)));
    return turn as unknown as ChatTurn;
  });
  turns.value = restored;
  const latest = [...restored].reverse()
    .find(turn => turn.role === 'assistant' && turn.status === 'answered' && turn.recommendations?.length);
  activeTurnId.value = latest?.id ?? null;
}

function persistAnswerHistory() {
  clearTimeout(historyPersistTimer);
  if (!historyKey || historyKey !== historySessionKey.value) return;
  let sessionId: string | null = null;
  turns.value.forEach((turn, seq) => {
    const historyTurn = turn as unknown as FactoryHistoryTurn;
    const original = restoredStored.get(turn.id);
    const stored = original ? restoredWriteBack(original, historyTurn) : toStoredTurn(historyTurn);
    if (!stored) return;
    // A finished turn is frozen at its first write (taken when the answer completed, before
    // any chart rendered): later writes only carry feedback, never the decorated chart options.
    if (!original && stored.priceMasked !== true) restoredStored.set(turn.id, stored);
    const signature = storedSignature(stored);
    if (historySignatures.get(turn.id) === signature) return;
    sessionId = sessionId ?? historySessionIdForWrite();
    if (!sessionId) return;
    historySignatures.set(turn.id, signature);
    void saveAskHistoryMessage(sessionId, seq, stored).then((ok) => {
      if (!ok && historySignatures.get(turn.id) === signature) historySignatures.delete(turn.id);
    });
  });
}

const filteredCatalog = computed(() => {
  const needle = catalogSearch.value.trim().toLocaleLowerCase();
  if (!needle) return catalog.value;
  return catalog.value.filter(item => [item.familyLabel, catalogChartTypeLabel(item.chartType), item.domain, item.unit]
    .some(value => String(value || '').toLocaleLowerCase().includes(needle)));
});
function catalogChartTypeLabel(chartType: string): string {
  const key = 'common.factoryChat.chartType.' + chartType;
  const label = t(key);
  return label === key ? t('common.factoryChat.chartTypeMissing') : label;
}
const businessSourceLabel = computed(() => props.blacklake ? t('common.blacklakeFixed.ask.source') : t('common.factoryChat.businessSource'));
const sourceLabel = computed(() => source.value === 'business' ? businessSourceLabel.value : t('common.factoryChat.uploadReport'));
const selectedJointUploads = computed<FactoryJointUploads | null>(() => {
  const value = { inspectionUploadId: inspectionUploadId.value, costUploadId: costUploadId.value };
  return source.value === 'upload' && jointMode.value && validJointUploads(value, uploadId.value) ? value : null;
});
function uploadLabel(item: UploadHistoryItem): string {
  return `${item.originalFileName || item.fileName || t('common.factoryChat.uploadReport')}${item.sheetName ? ` · ${item.sheetName}` : ''}`;
}
function selectedUploadLabel(selectedId: number): string {
  const item = uploads.value.find(upload => upload.id === selectedId);
  return item ? uploadLabel(item) : t('common.factoryChat.selectedReport');
}
/**
 * The server request is scoped by more than the data source. Keep the exact
 * period request and product subject in the captured key so a first request
 * cannot paint after the user changes the filter while it is in flight.
 */
const activeScopeKey = computed(() => {
  const selected = periodSelectionToRequest(period.value);
  const periodScope = 'error' in selected
    ? { type: period.value.type, year: period.value.year, value: period.value.value }
    : selected;
  return JSON.stringify({
    factoryId: factoryId.value,
    source: source.value,
    uploadId: uploadId.value ?? null,
    jointMode: source.value === 'upload' && jointMode.value,
    inspectionUploadId: source.value === 'upload' && jointMode.value ? inspectionUploadId.value : null,
    costUploadId: source.value === 'upload' && jointMode.value ? costUploadId.value : null,
    period: periodScope,
    analysisSubject: analysisSubject.value || null,
  });
});
const turnScopeKey = computed(() => JSON.stringify([identityKey.value, activeScopeKey.value]));
const detailsRenderKey = computed(() => `${identityKey.value}:${activeScopeKey.value}:${detailsTurnKey.value}`);

function scheduleIdentityUploadLoad() {
  if (identityLoadScheduled) return;
  identityLoadScheduled = true;
  void Promise.resolve().then(() => {
    identityLoadScheduled = false;
    if (factoryId.value) void loadUploads();
  });
}

function id(): string {
  return globalThis.crypto?.randomUUID?.() || `factory-analysis-${Date.now()}-${Math.random().toString(36).slice(2)}`;
}

function requestStatus(value: unknown): number | undefined {
  if (!value || typeof value !== 'object') return undefined;
  const record = value as { status?: unknown; response?: { status?: unknown } };
  return typeof record.status === 'number' ? record.status : typeof record.response?.status === 'number' ? record.response.status : undefined;
}

function errorMessage(value: unknown, fallback: string): string {
  if (value instanceof Error && value.message) return value.message;
  if (value && typeof value === 'object' && typeof (value as { serverMessage?: unknown }).serverMessage === 'string') {
    return String((value as { serverMessage: string }).serverMessage);
  }
  return fallback;
}

function chartPeriod(period: FactoryAnalysisPeriodSnapshot): period is ChartPeriodSnapshot {
  return (period.periodType === 'all' || period.periodType === 'year' || period.periodType === 'month_range')
    && period.startMonth <= period.endMonth;
}

function validPeriodSnapshot(value: unknown, status: FactoryAnalysisData['status']): value is FactoryAnalysisPeriodSnapshot {
  if (!value || typeof value !== 'object') return false;
  const period = value as FactoryAnalysisPeriodSnapshot;
  if (typeof period.label !== 'string' || !period.label.trim()
    || !Number.isSafeInteger(period.year) || period.year < 2000 || period.year > 2100
    || ![period.startMonth, period.endMonth].every(month => Number.isInteger(month) && month >= 1 && month <= 12)) return false;
  if (period.periodType === null) {
    return (status === 'clarification' || status === 'unavailable') && !period.startDate && !period.endDate;
  }
  if (period.periodType === 'date_range') {
    const isoDate = /^\d{4}-\d{2}-\d{2}$/;
    return !!(period.startDate && period.endDate && isoDate.test(period.startDate)
      && isoDate.test(period.endDate) && period.startDate <= period.endDate);
  }
  return chartPeriod(period);
}

function chartReadyKey(turn: ChatTurn, item: FactoryRecommendation): string {
  return `${turn.id}:${item.id}`;
}

function clearChartReadiness() {
  chartReadyKeys.value = new Set();
  const callbacks = [...chartReadyWaiters.values()].flatMap(waiters => [...waiters]);
  chartReadyWaiters.clear();
  callbacks.forEach(callback => callback());
}

function markChartReady(turn: ChatTurn, item: FactoryRecommendation) {
  // The active turn identity is the component-generation guard. Export still
  // validates the captured scope/identity/request epoch before consuming it.
  if (turn.id !== activeTurnId.value) return;
  const key = chartReadyKey(turn, item);
  chartReadyKeys.value = new Set(chartReadyKeys.value).add(key);
  chartReadyWaiters.get(key)?.forEach(callback => callback());
}

function waitForChartsReady(turn: ChatTurn, items: readonly FactoryRecommendation[], valid: () => boolean): Promise<boolean> {
  const missing = items.map(item => chartReadyKey(turn, item)).filter(key => !chartReadyKeys.value.has(key));
  if (!missing.length) return Promise.resolve(valid());
  return new Promise(resolve => {
    let settled = false;
    const finish = (value: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      missing.forEach(key => chartReadyWaiters.get(key)?.delete(check));
      resolve(value);
    };
    const check = () => {
      if (!valid()) finish(false);
      else if (missing.every(key => chartReadyKeys.value.has(key))) finish(true);
    };
    const timeout = globalThis.setTimeout(() => finish(false), 15_000);
    missing.forEach(key => {
      const waiters = chartReadyWaiters.get(key) || new Set<() => void>();
      waiters.add(check);
      chartReadyWaiters.set(key, waiters);
    });
    check();
  });
}

function resetConversation(message = '', options: { preserveAcceptedScope?: boolean; keepHistorySession?: boolean } = {}) {
  // A cleared conversation starts a new history session (the old one stays stored, unread);
  // an identity switch only clears the screen and reads the new identity's own session.
  if (!options.keepHistorySession) dropHistorySession();
  requestVersion.value += 1;
  clearChartReadiness();
  if (!options.preserveAcceptedScope) lastAcceptedScope.value = null;
  contextId.value = null;
  catalog.value = [];
  catalogOpen.value = false;
  turns.value = [];
  retryQuestion.value = '';
  retryPointFocus.value = undefined;
  lastQuestion.value = '';
  notice.value = message;
  error.value = '';
  pending.value = false;
  activeTurnId.value = null;
  exportLoading.value = '';
  detailsVisible.value = false;
  detailsCandidate.value = null;
  detailsPoint.value = undefined;
  detailsTurnKey.value = '';
}

async function loadUploads() {
  const capturedFactory = factoryId.value;
  const capturedIdentity = identityKey.value;
  const version = ++uploadLoadVersion.value;
  if (!capturedFactory) return;
  uploadsLoading.value = true;
  uploadError.value = '';
  try {
    const result = await getUploadHistory();
    if (version !== uploadLoadVersion.value || capturedFactory !== factoryId.value || capturedIdentity !== identityKey.value) return;
    if (!result.success) throw new Error(t('common.factoryChat.loadReportsFailed'));
    uploads.value = result.data;
    if (source.value === 'upload' && !uploadId.value) uploadId.value = uploads.value[0]?.id ?? null;
  } catch (err) {
    if (version === uploadLoadVersion.value && capturedFactory === factoryId.value && capturedIdentity === identityKey.value) uploadError.value = errorMessage(err, t('common.factoryChat.loadReportsFailed'));
  } finally {
    if (version === uploadLoadVersion.value && capturedFactory === factoryId.value && capturedIdentity === identityKey.value) uploadsLoading.value = false;
  }
}

function onSourceChange(value: FactoryChartSource) {
  source.value = value;
  if (value === 'business') {
    uploadId.value = null;
    jointMode.value = false;
    inspectionUploadId.value = null;
    costUploadId.value = null;
  }
  else if (!uploadId.value) uploadId.value = uploads.value[0]?.id ?? null;
  analysisSubject.value = null;
  subjectOptions.value = [];
}

function periodPayload(): Pick<FactoryAnalysisRequest, 'year' | 'periodType' | 'startMonth' | 'endMonth'> | null {
  const selected = periodSelectionToRequest(period.value);
  if ('error' in selected) {
    error.value = selected.error;
    return null;
  }
  return {
    year: selected.year,
    periodType: selected.periodType as FactoryChartPeriodType,
    startMonth: selected.startMonth,
    endMonth: selected.endMonth,
  };
}

function periodChanged(value: PeriodSelection) {
  const current = periodSelectionToRequest(period.value);
  const next = periodSelectionToRequest(value);
  const unchanged = !('error' in current) && !('error' in next)
    && JSON.stringify(current) === JSON.stringify(next);
  if (unchanged) {
    period.value = value;
    return;
  }
  // 期间选择器挂载时也会发一次 change；还没问过问题时没有要作废的上下文，不提示「请重新提问」。
  const hadConversation = turns.value.length > 0 || pending.value || Boolean(contextId.value);
  period.value = value;
  detailsVisible.value = false;
  resetConversation(hadConversation ? t('common.factoryChat.periodChanged') : '');
}

function onSubjectChange(value: string | null | undefined) {
  const latestTurn = turns.value.at(-1);
  const clarification = !pending.value && latestTurn?.role === 'assistant'
    && latestTurn.clarification && latestTurn.clarificationHasSubjects ? latestTurn : null;
  const clarificationQuestion = clarification?.question || lastQuestion.value;
  analysisSubject.value = value || null;
  detailsVisible.value = false;
  resetConversation(clarification ? t('common.factoryChat.productSelected') : t('common.factoryChat.productChanged'), {
    preserveAcceptedScope: Boolean(clarification),
  });
  if (clarification) {
    // Keep only the unanswered question. Prior facts, charts, context tokens
    // and details must still be discarded when the product scope changes.
    lastQuestion.value = clarificationQuestion;
    turns.value = [{
      id: id(), role: 'assistant', text: clarification.text,
      question: clarificationQuestion, status: 'clarification',
      clarification: true, clarificationHasSubjects: true,
    }];
  }
}

function subjectLabel(subjectId: string | null | undefined): string {
  return subjectOptions.value.find(item => item.id === subjectId)?.label || subjectId || t('common.factoryChat.allFactory');
}

function openDetails(item: FactoryRecommendation, point?: { name?: string; seriesName?: string; dataIndex?: number }, turn?: ChatTurn) {
  if (!turn?.metadata || !validPeriodSnapshot(turn.metadata.period, 'answered') || !chartPeriod(turn.metadata.period)) {
    error.value = t('common.factoryChat.detailsPeriodMissing');
    return;
  }
  detailsCandidate.value = item;
  detailsScope.value = turn.metadata.detailScope || null;
  detailsPoint.value = point?.name ? { name: point.name, seriesName: point.seriesName, dataIndex: point.dataIndex } : undefined;
  detailsTurnKey.value = turn?.scopeKey || turn?.id || '';
  detailsVisible.value = true;
}

function sourceErrorText(item: FactoryAnalysisData['sourceErrors'][number]): string {
  const value = item as { message?: unknown; error?: unknown };
  const detail = typeof value.message === 'string' && value.message.trim()
    ? value.message
    : typeof value.error === 'string' && value.error.trim() ? value.error : t('common.factoryChat.sourceReadFailed');
  return `${item.source || t('common.factoryChat.source')}：${detail}`;
}

async function sendQuestion(
  rawQuestion = question.value,
  explicitSubject = analysisSubject.value,
  forceNew = false,
  scopeOverride?: AcceptedAnswerScope,
  pointFocus?: FactoryAnalysisPointFocus,
) {
  const text = rawQuestion.trim();
  if (!text || pending.value) return;
  if (!factoryId.value) {
    error.value = t('common.factoryChat.missingFactoryError');
    return;
  }
  const requestSource = pointFocus ? 'business' : scopeOverride?.source || source.value;
  const requestUploadId = scopeOverride?.uploadId ?? uploadId.value;
  const requestJointUploads = scopeOverride ? scopeOverride.jointUploads : selectedJointUploads.value;
  if (requestSource === 'upload' && !requestUploadId) {
    error.value = t('common.factoryChat.reportRequired');
    return;
  }
  if (requestSource === 'upload' && !scopeOverride && jointMode.value && !requestJointUploads) {
    error.value = t('common.factoryChat.jointReportsRequired');
    return;
  }
  const periodRequest = scopeOverride
    ? {
      year: scopeOverride.period.year,
      periodType: scopeOverride.period.periodType,
      startMonth: scopeOverride.period.startMonth,
      endMonth: scopeOverride.period.endMonth,
    }
    : periodPayload();
  if (!periodRequest) return;
  const capturedIdentity = identityKey.value;
  const capturedScope = activeScopeKey.value;
  const version = ++requestVersion.value;
  activeTurnId.value = null;
  clearChartReadiness();
  detailsVisible.value = false;
  detailsCandidate.value = null;
  detailsPoint.value = undefined;
  detailsTurnKey.value = '';
  const isFollowup = Boolean(contextId.value) && !forceNew;
  const userTurn: ChatTurn = { id: id(), role: 'user', text, question: text };
  // Reactive: the answer is filled in on this object later, and the history watcher must
  // see that (a plain object pushed into the array is mutated behind the proxy; ACC-0539).
  const assistantTurn = reactive<ChatTurn>({ id: id(), role: 'assistant', text: t('common.factoryChat.loading'), loading: true, question: text });
  turns.value.push(userTurn, assistantTurn);
  question.value = '';
  pending.value = true;
  error.value = '';
  notice.value = '';
  lastQuestion.value = text;
  retryQuestion.value = '';
  retryPointFocus.value = undefined;
  const payload: FactoryAnalysisRequest = pointFocus
    ? { question: text, source: 'business', pointFocus }
    : isFollowup ? { question: text, contextId: contextId.value || undefined } : {
      question: text,
      source: requestSource,
      ...(requestSource === 'upload' && requestUploadId ? { uploadId: requestUploadId } : {}),
      ...(requestJointUploads || {}),
      ...periodRequest,
      analysisSubject: explicitSubject,
    };
  try {
    const result = await postFactoryAnalysis(factoryId.value, payload);
    if (version !== requestVersion.value || capturedIdentity !== identityKey.value || capturedScope !== activeScopeKey.value) return;
    if (!result.success || !result.data) throw new Error(result.message || t('common.factoryChat.noResult'));
    const data = result.data;
    if (data.factoryId !== factoryId.value || data.source !== requestSource
      || !sameJointUploads(data.jointUploads, requestJointUploads)
      || (requestJointUploads && data.uploadId !== requestUploadId)) {
      throw new Error(t('common.factoryChat.scopeMismatch'));
    }
    if (!validPeriodSnapshot(data.period, data.status)) {
      throw new Error(t('common.factoryChat.resultPeriodMissing'));
    }
    const acceptedSubject = data.analysisSubject || (isFollowup
      ? lastAcceptedScope.value?.analysisSubject || null
      : explicitSubject || null);
    const acceptedPeriod = data.period;
    lastAcceptedScope.value = chartPeriod(acceptedPeriod) ? {
      source: data.source,
      uploadId: data.source === 'upload' ? requestUploadId : null,
      period: acceptedPeriod,
      analysisSubject: acceptedSubject,
      jointUploads: requestJointUploads ? { ...requestJointUploads } : null,
    } : null;
    // The server may rotate the opaque token on every response; always retain
    // the latest one and never construct one in the browser.
    contextId.value = data.contextId || null;
    catalog.value = data.catalog || [];
    subjectOptions.value = data.subjects || subjectOptions.value;
    if (data.analysisSubject) analysisSubject.value = data.analysisSubject;
    assistantTurn.text = data.answer || result.message || t('common.factoryChat.emptyAnswer');
    assistantTurn.status = data.status;
    assistantTurn.cacheToken = data.status === 'answered' ? data.cacheToken : undefined;
    assistantTurn.recommendations = data.status === 'answered' ? (data.recommendations || []) : [];
    const seenFacts = new Set<string>();
    assistantTurn.facts = (data.facts ?? []).filter(fact => {
      const key = JSON.stringify([fact.label, fact.value, fact.unit, fact.source]);
      if (seenFacts.has(key)) return false;
      seenFacts.add(key);
      return true;
    });
    assistantTurn.limitations = data.limitations || [];
    assistantTurn.sourceErrors = data.sourceErrors || [];
    assistantTurn.followUps = data.followUpQuestions || [];
    assistantTurn.clarification = data.status === 'clarification';
    assistantTurn.clarificationHasSubjects = assistantTurn.clarification && data.subjects.length > 0;
    assistantTurn.loading = false;
    assistantTurn.scopeKey = turnScopeKey.value;
    assistantTurn.metadata = {
      source: data.source,
      sourceLabel: requestJointUploads
        ? t('common.factoryChat.jointSourceSummary', {
          production: selectedUploadLabel(requestUploadId!),
          quality: selectedUploadLabel(requestJointUploads.inspectionUploadId),
          cost: selectedUploadLabel(requestJointUploads.costUploadId),
        })
        : data.sourceLabel || sourceLabel.value,
      periodLabel: data.period.label,
      period: data.period,
      scopeLabel: data.analysisScopeLabel,
      selectedIds: [...(data.selectedIds || [])],
      detailScope: chartPeriod(acceptedPeriod) ? {
        identity: capturedIdentity,
        periodLabel: data.period.label,
        request: {
          factory_id: factoryId.value, source: data.source,
          ...(data.source === 'upload' && requestUploadId ? { upload_id: requestUploadId } : {}),
          ...(requestJointUploads ? { inspection_upload_id: requestJointUploads.inspectionUploadId, cost_upload_id: requestJointUploads.costUploadId } : {}),
          year: acceptedPeriod.year, period_type: acceptedPeriod.periodType,
          start_month: acceptedPeriod.startMonth, end_month: acceptedPeriod.endMonth,
          analysis_subject: acceptedSubject, guided: true, include_optional: true, use_ai: false,
        },
      } : undefined,
    };
    activeTurnId.value = data.status === 'answered' && assistantTurn.recommendations.length ? assistantTurn.id : null;
  } catch (err) {
    if (version !== requestVersion.value || capturedIdentity !== identityKey.value || capturedScope !== activeScopeKey.value) return;
    assistantTurn.loading = false;
    const status = requestStatus(err);
    if (status === 410) {
      contextId.value = null;
      retryQuestion.value = text;
      retryPointFocus.value = pointFocus;
      assistantTurn.text = t('common.factoryChat.expiredAnswer');
      notice.value = t('common.factoryChat.expiredNotice');
    } else {
      assistantTurn.text = errorMessage(err, t('common.factoryChat.unavailable'));
      if (!(err instanceof ApiError && err.code === SANDBOX_ANALYSIS_UNAVAILABLE)) {
        error.value = assistantTurn.text;
        retryQuestion.value = text;
        retryPointFocus.value = pointFocus;
      }
    }
  } finally {
    if (version === requestVersion.value && capturedIdentity === identityKey.value) {
      pending.value = false;
      // Write the finished answer now: a refresh right after it must not depend on the
      // debounce or on pagehide (unload cannot send bodies over keepalive's 64 KB).
      persistAnswerHistory();
    }
  }
}

function sendFollowUp(text: string) {
  question.value = text;
  void sendQuestion(text);
}

function sendClarification(text: string) {
  // A product clarification starts a fresh trusted read. Follow-ups remain
  // the fixed {question, contextId} contract.
  contextId.value = null;
  void sendQuestion(text, analysisSubject.value, true, lastAcceptedScope.value || undefined);
}

function retryExpired() {
  const text = retryQuestion.value;
  if (!text) return;
  const acceptedScope = lastAcceptedScope.value;
  const pointFocus = retryPointFocus.value;
  resetConversation(t('common.factoryChat.reloading'), { preserveAcceptedScope: true });
  void sendQuestion(text, acceptedScope?.analysisSubject ?? analysisSubject.value, true, acceptedScope || undefined, pointFocus);
}

async function exportAnswer(turn: ChatTurn, format: 'excel' | 'pdf' | 'ppt') {
  const items = turn.recommendations || [];
  if (!items.length || exportLoading.value) return;
  const capturedIdentity = identityKey.value;
  const capturedScope = turn.scopeKey;
  const capturedVersion = requestVersion.value;
  if (!capturedScope || capturedScope !== turnScopeKey.value) return;
  activeTurnId.value = turn.id;
  await nextTick();
  if (capturedVersion !== requestVersion.value || capturedIdentity !== identityKey.value || capturedScope !== turnScopeKey.value) return;
  const exportScopeValid = () => capturedVersion === requestVersion.value
    && capturedIdentity === identityKey.value
    && capturedScope === turnScopeKey.value;
  if (!await waitForChartsReady(turn, items, exportScopeValid) || !exportScopeValid()) {
    if (exportScopeValid()) error.value = t('common.factoryChat.chartNotReady');
    return;
  }
  exportLoading.value = format;
  try {
    const images = await captureFactoryChartImages(items);
    if (capturedVersion !== requestVersion.value || capturedIdentity !== identityKey.value || capturedScope !== turnScopeKey.value) return;
    const metadata = turn.metadata;
    if (!metadata || !validPeriodSnapshot(metadata.period, 'answered') || !chartPeriod(metadata.period)) {
      error.value = t('common.factoryChat.exportPeriodMissing');
      return;
    }
    const payload = buildFactoryChartExportPayload(items, images, {
      factoryId: factoryId.value,
      source: metadata.source,
      sourceLabel: metadata.sourceLabel,
      scopeLabel: metadata.scopeLabel,
      periodLabel: metadata.periodLabel,
      year: metadata.period.year,
      periodType: metadata.period.periodType,
      startMonth: metadata.period.startMonth,
      endMonth: metadata.period.endMonth,
      selectedIds: metadata.selectedIds.length ? metadata.selectedIds : items.map(item => item.id),
    });
    const extension = format === 'excel' ? 'xlsx' : format === 'pdf' ? 'pdf' : 'pptx';
    if (capturedVersion !== requestVersion.value || capturedIdentity !== identityKey.value || capturedScope !== turnScopeKey.value) return;
    await downloadFactoryChartExport(format, payload, `${t('common.factoryChat.exportFile')}_${toDateString(new Date())}.${extension}`);
  } catch (err) {
    ElMessage.error(errorMessage(err, t('common.factoryChat.exportFailed')));
  } finally {
    exportLoading.value = '';
  }
}

watch(identityKey, () => {
  uploadLoadVersion.value += 1;
  uploads.value = [];
  uploadId.value = null;
  jointMode.value = false;
  inspectionUploadId.value = null;
  costUploadId.value = null;
  uploadError.value = '';
  // B335-FA: the old identity's answers leave the screen; only the new identity's own session is read.
  resetHistoryTracking();
  historyKey = '';
  resetConversation(t('common.factoryChat.identityChanged'), { keepHistorySession: true });
  subjectOptions.value = [];
  analysisSubject.value = null;
  scheduleIdentityUploadLoad();
  void restoreAnswerHistory();
}, { flush: 'sync' });
// Finished answers and feedback changes are written back (debounced); flushed on pagehide/unmount.
watch(turns, () => {
  clearTimeout(historyPersistTimer);
  historyPersistTimer = setTimeout(persistAnswerHistory, 400);
}, { deep: true });
const flushAnswerHistory = () => persistAnswerHistory();
window.addEventListener('pagehide', flushAnswerHistory);
onBeforeUnmount(() => {
  persistAnswerHistory();
  window.removeEventListener('pagehide', flushAnswerHistory);
  resetHistoryTracking();
});
watch([source, uploadId, jointMode, inspectionUploadId, costUploadId], () => {
  detailsVisible.value = false;
  resetConversation(t('common.factoryChat.sourceChanged'));
}, { flush: 'sync' });
loadUploads();
onBeforeUnmount(() => { requestVersion.value += 1; clearChartReadiness(); });
</script>

<template>
  <section class="factory-analysis-chat" data-testid="factory-analysis-chat">
    <header class="factory-analysis-chat__header" data-tour="ask.examples" data-tour-data="empty">
      <div>
        <h2><el-icon><ChatDotRound /></el-icon> {{ t('common.factoryChat.title') }}</h2>
        <p>{{ t('common.factoryChat.help') }}</p>
      </div>
      <el-button :icon="Refresh" :disabled="pending" @click="resetConversation(t('common.factoryChat.newSession'))">{{ t('common.factoryChat.newAnalysis') }}</el-button>
    </header>

    <el-alert v-if="notice" type="warning" show-icon :closable="false" class="state-alert">{{ notice }}</el-alert>
    <el-alert v-if="error" type="error" show-icon :closable="false" class="state-alert">{{ error }}</el-alert>

    <div ref="turnsElement" class="turns" data-testid="factory-analysis-turns" @scroll="trackScroll">
      <template v-for="(turn, index) in turns" :key="turn.id">
      <hr v-if="turn.role === 'user' && index > 0" class="turn-boundary" data-testid="factory-analysis-turn-boundary">
      <article class="turn" :class="`turn--${turn.role}`">
        <div v-if="turn.metadata" class="turn__scope" data-testid="factory-analysis-turn-scope">{{ t('common.factoryChat.factoryLabel', { factory: factoryId }) }} · {{ turn.metadata.sourceLabel }} · {{ turn.metadata.periodLabel }} · {{ turn.metadata.scopeLabel || t('common.factoryChat.allFactory') }}</div>
        <div class="turn__text" :data-testid="turn.role === 'assistant' ? 'factory-analysis-answer' : 'factory-analysis-question'">{{ turn.text }}</div>
        <div v-if="turn.permissionChanged" class="clarification-note" role="status" data-testid="factory-analysis-permission-changed">{{ t('common.factoryChat.permissionChangedAskAgain') }}</div>
        <el-skeleton v-if="turn.loading" :rows="2" animated />
        <template v-if="turn.role === 'assistant' && !turn.loading">
          <div v-if="turn.clarification && turn.clarificationHasSubjects" class="clarification-note">{{ t('common.factoryChat.clarifyProduct') }}</div>
          <div v-else-if="turn.clarification" class="clarification-note">{{ t('common.factoryChat.clarifyPeriod') }}</div>
          <el-button v-if="turn.clarification && turn.clarificationHasSubjects && analysisSubject" size="small" type="primary" @click="sendClarification(turn.question || lastQuestion)">{{ t('common.factoryChat.retryProduct') }}</el-button>
          <div v-if="turn.facts?.length" class="facts" data-testid="factory-analysis-facts">
            <div v-for="fact in turn.facts" :key="fact.id" class="fact">
              <span>{{ fact.label }}</span>
              <strong v-if="fact.value != null">{{ fact.value }} {{ fact.unit }}</strong>
              <strong v-else>—</strong><small>{{ fact.source }}</small>
            </div>
          </div>
          <div v-if="turn.limitations?.length" class="limitations" data-testid="factory-analysis-limitations"><strong>{{ t('common.factoryChat.limitations') }}</strong><ul><li v-for="item in turn.limitations" :key="item">{{ item }}</li></ul></div>
          <el-alert v-if="turn.sourceErrors?.length" type="warning" :closable="false" show-icon data-testid="factory-analysis-source-errors"><template #title>{{ t('common.factoryChat.partialSourceError') }}</template><ul><li v-for="item in turn.sourceErrors" :key="`${item.source}-${sourceErrorText(item)}`">{{ sourceErrorText(item) }}</li></ul></el-alert>
          <div v-if="turn.recommendations?.length" class="answer-tools"><span>{{ t('common.factoryChat.chartCount', { count: turn.recommendations.length }) }}</span><el-button size="small" :loading="exportLoading === 'excel'" :icon="Download" @click="exportAnswer(turn, 'excel')">Excel</el-button><el-button size="small" :loading="exportLoading === 'pdf'" @click="exportAnswer(turn, 'pdf')">PDF</el-button><el-button size="small" :loading="exportLoading === 'ppt'" @click="exportAnswer(turn, 'ppt')">PPT</el-button></div>
          <div v-if="turn.id === activeTurnId && turn.recommendations?.length" class="answer-charts">
            <div v-for="item in turn.recommendations" :key="item.id" class="answer-chart" :data-testid="`factory-chart-card-${item.id}`">
              <div class="answer-chart__heading"><strong>{{ item.title }}</strong><span>{{ catalogChartTypeLabel(item.chart.chartType) }} · {{ item.unit }}</span></div>
              <FactoryChartCanvas :option="item.chart.echartsOption" full-category-labels
                :product-category-labels="item.analysis?.familyId === 'blacklake-production.finished.ranking'
                  || item.analysis?.familyId === 'blacklake-cost.work-order-total.product'"
                @ready="markChartReady(turn, item)" @click="openDetails(item, $event, turn)" />
              <el-button link type="primary" @click="openDetails(item, undefined, turn)">{{ t('common.factoryChat.rawDetails') }}</el-button>
              <p v-if="item.detailStatus" class="detail-status">{{ item.detailStatus.message }}</p>
            </div>
          </div>
          <div v-if="turn.followUps?.length" class="followups"><el-button v-for="followUp in turn.followUps" :key="followUp" size="small" plain @click="sendFollowUp(followUp)">{{ followUp }}</el-button></div>
          <div v-if="turn.cacheToken && turn.status === 'answered' && !turn.clarification">
            <el-button v-if="turn.feedback !== 'sent'" link size="small" :loading="turn.feedback === 'sending'" @click="sendAnalysisFeedback(turn)">{{ t('common.factoryChat.unhelpful') }}</el-button>
            <small v-if="turn.feedback === 'sent'" role="status">{{ t('common.factoryChat.feedbackThanks') }}</small>
            <small v-if="turn.feedback === 'error'" role="status">{{ t('common.factoryChat.feedbackFailed') }}</small>
          </div>
          <el-button v-if="retryQuestion && turn === turns[turns.length - 1]" size="small" type="primary" @click="retryExpired">{{ t('common.factoryChat.resend') }}</el-button>
        </template>
      </article>
      </template>
    </div>

    <form class="composer" data-tour="ask.input" @submit.prevent="sendQuestion()">
      <button type="button" class="scope-toggle" :aria-expanded="scopeOpen" @click="scopeOpen = !scopeOpen">{{ sourceLabel }} · {{ subjectLabel(analysisSubject) }} · {{ t('common.factoryChat.setPeriodAndProduct') }}</button>
    <el-card shadow="never" v-show="scopeOpen" class="factory-analysis-chat__scope">
      <div class="scope-row">
        <label>{{ t('common.factoryChat.source') }}</label>
        <el-select :model-value="source" data-testid="factory-analysis-source" @update:model-value="onSourceChange">
          <el-option :label="businessSourceLabel" value="business" />
          <el-option :label="t('common.factoryChat.uploadReport')" value="upload" />
        </el-select>
        <template v-if="source === 'upload'">
          <label>{{ t(jointMode ? 'common.factoryChat.productionReport' : 'common.factoryChat.report') }}</label>
          <el-select v-model="uploadId" filterable :loading="uploadsLoading" :placeholder="t('common.factoryChat.selectReport')" data-testid="factory-analysis-upload">
            <el-option v-for="item in uploads" :key="item.id" :label="uploadLabel(item)" :value="item.id" />
          </el-select>
          <el-switch v-model="jointMode" :active-text="t('common.factoryChat.jointMode')" data-testid="factory-analysis-joint-mode" />
          <span v-if="uploadError" class="scope-error">{{ uploadError }}</span>
        </template>
      </div>
      <p v-if="blacklake && source === 'business'">{{ t('common.blacklakeFixed.ask.help') }}</p>
      <div v-if="source === 'upload' && jointMode" class="scope-row" data-testid="factory-analysis-joint-selection">
        <label>{{ t('common.factoryChat.inspectionReport') }}</label>
        <el-select v-model="inspectionUploadId" filterable clearable :loading="uploadsLoading" :placeholder="t('common.factoryChat.selectInspectionReport')" data-testid="factory-analysis-inspection-upload">
          <el-option v-for="item in uploads" :key="item.id" :label="uploadLabel(item)" :value="item.id" :disabled="item.id === uploadId || item.id === costUploadId" />
        </el-select>
        <label>{{ t('common.factoryChat.costReport') }}</label>
        <el-select v-model="costUploadId" filterable clearable :loading="uploadsLoading" :placeholder="t('common.factoryChat.selectCostReport')" data-testid="factory-analysis-cost-upload">
          <el-option v-for="item in uploads" :key="item.id" :label="uploadLabel(item)" :value="item.id" :disabled="item.id === uploadId || item.id === inspectionUploadId" />
        </el-select>
        <span class="scope-hint">{{ t('common.factoryChat.joinHint') }}</span>
      </div>
      <div class="scope-row">
        <label>{{ t('common.factoryChat.period') }}</label>
        <PeriodSelector :model-value="period" :show-all-history="true" :show-compare="false" data-testid="factory-analysis-period" @change="periodChanged" />
        <label>{{ t('common.factoryChat.product') }}</label>
        <el-select-v2 :model-value="analysisSubject" :options="subjectOptions.map(item => ({ label: item.label, value: item.id }))" filterable clearable :placeholder="t('common.factoryChat.allProducts')" data-testid="factory-analysis-subject" @update:model-value="onSubjectChange" />
      </div>
      <div class="scope-hint">{{ factoryId ? t('common.factoryChat.currentFactory', { factory: factoryId, subject: subjectLabel(analysisSubject) }) : t('common.factoryChat.noFactory') }}</div>
    </el-card>

    <el-card v-if="catalog.length" shadow="never" class="catalog-card">
      <div class="catalog-header"><strong>{{ t('common.factoryChat.availableCharts') }}</strong><span>{{ t('common.factoryChat.directoryCount', { count: catalog.length }) }}</span><el-button text @click="catalogOpen = !catalogOpen">{{ t(catalogOpen ? 'common.factoryChat.collapseDirectory' : 'common.factoryChat.expandDirectory') }}</el-button></div>
      <div v-if="catalogOpen"><el-input v-model="catalogSearch" clearable :prefix-icon="Search" :placeholder="t('common.factoryChat.searchCharts')" :aria-label="t('common.factoryChat.chartDirectorySearch')" /><div class="catalog-list"><div v-for="item in filteredCatalog" :key="item.id" class="catalog-item"><strong>{{ item.familyLabel?.trim() || t('common.factoryChat.missingTopic') }}</strong><span>{{ item.domain || t('common.factoryChat.missingDomain') }} · {{ catalogChartTypeLabel(item.chartType) }} · {{ item.unit || t('common.factoryChat.missingUnit') }}</span></div><el-empty v-if="!filteredCatalog.length" :description="t('common.factoryChat.noChartsMatch')" :image-size="50" /></div></div>
    </el-card>


      <el-input data-tour="ask.question" data-tour-control="input" data-tour-action="type" v-model="question" type="textarea" :autosize="{ minRows: 1, maxRows: 5 }" maxlength="1000" show-word-limit :disabled="pending" :placeholder="t('common.factoryChat.placeholder')" data-testid="factory-analysis-input" />
      <div class="composer__footer"><span>{{ t(contextId ? 'common.factoryChat.contextExisting' : 'common.factoryChat.contextNew') }}</span><el-button type="primary" native-type="submit" :loading="pending" data-testid="factory-analysis-submit">{{ t('common.factoryChat.submit') }}</el-button></div>
    </form>
    <FactoryChartDetails v-if="detailsVisible" :key="detailsRenderKey" v-model="detailsVisible" :candidate="detailsCandidate" :point="detailsPoint" :refresh-scope="detailsScope" />
  </section>
</template>

<style scoped lang="scss">
.factory-analysis-chat { display:flex; flex-direction:column; height:calc(100vh - 180px); min-height:420px; padding:8px 0 0; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Hiragino Sans GB","Microsoft YaHei",sans-serif; }
.factory-analysis-chat__header { display:flex; justify-content:space-between; gap:16px; align-items:flex-start; margin-bottom:16px; }
.factory-analysis-chat__header h2 { display:flex; gap:8px; align-items:center; margin:0; font-size:20px; }
.factory-analysis-chat__header p { margin:6px 0 0; color:var(--el-text-color-secondary); font-size:13px; }
.factory-analysis-chat__scope, .catalog-card { margin-bottom:16px; border-radius:10px; }
.scope-row { display:flex; align-items:center; flex-wrap:wrap; gap:8px 12px; margin-bottom:12px; }
.scope-row label { color:var(--el-text-color-secondary); font-size:13px; white-space:nowrap; }
.scope-row .el-select { width:190px; }
.scope-row :deep(.period-selector) { flex:1; min-width:300px; }
.scope-hint, .scope-error { color:var(--el-text-color-secondary); font-size:12px; }
.scope-error { color:var(--el-color-warning); }
.state-alert { margin-bottom:12px; }
.turns {
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  gap: 8px;
  width:100%;
  flex:1 1 0;
  min-height:0;
  overflow-y:auto;
  margin: 0;
  padding: 0 16px 16px;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
}
.turn-boundary { width:100%; border:0; border-top:1px solid var(--el-border-color-lighter); margin:16px 0; }
.turn__label { color:var(--el-text-color-secondary); font-size:13px; font-weight:600; margin-bottom:8px; }
.scope-toggle { border:0; background:transparent; color:var(--el-color-primary); cursor:pointer; padding:8px 0; text-align:left; }
.turn { box-sizing: border-box; min-width: 0; }
.turn--assistant {
  width: 100%;
  background: transparent;
  border: 0;
  box-shadow: none;
}
.turn--assistant + .turn--user { margin-top: 8px; }
.turn--user {
  align-self: flex-end;
  max-width: min(70%, 560px);
  padding: 10px 12px;
  border-radius: 12px;
  background: var(--el-fill-color);
}
.turn__text { white-space:pre-wrap; overflow-wrap:anywhere; font-size:16px; line-height:1.6; }
.clarification-note { margin-top:8px; color:var(--el-color-warning); font-size:13px; }
.facts { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr)); gap:8px; margin-top:12px; }
.fact { display:flex; flex-direction:column; min-width:0; overflow-wrap:anywhere; gap:3px; padding:9px; border-radius:6px; background:var(--el-fill-color-light); }
.fact strong { font-size:16px; }.fact small { color:var(--el-text-color-secondary); }
.limitations { margin-top:12px; padding:9px 12px; border-left:3px solid var(--el-color-warning); background:var(--el-color-warning-light-9); font-size:12px; }
.limitations ul, .turn :deep(.el-alert ul) { margin:5px 0 0; padding-left:18px; }
.answer-tools { display:flex; align-items:center; flex-wrap:wrap; gap:8px; margin:12px 0; color:var(--el-text-color-secondary); font-size:12px; }
.answer-charts { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; margin-top:10px; }
.answer-chart { min-width:0; padding:10px; border:1px solid var(--el-border-color-lighter); border-radius:8px; }
.answer-chart__heading { display:flex; flex-wrap:wrap; justify-content:space-between; overflow-wrap:anywhere; gap:8px; margin-bottom:6px; }.answer-chart__heading span { color:var(--el-text-color-secondary); font-size:12px; }
.followups { display:flex; flex-wrap:wrap; gap:8px; margin-top:12px; }
.followups :deep(.el-button) { min-height: 32px; margin: 0; }
.catalog-header { display:flex; align-items:center; flex-wrap:wrap; gap:10px; }.catalog-header span { color:var(--el-text-color-secondary); font-size:12px; }.catalog-header .el-button { margin-left:auto; }
.catalog-list { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:6px; margin-top:10px; max-height:300px; overflow:auto; }
.catalog-item { display:flex; flex-direction:column; gap:2px; padding:8px; border:1px solid var(--el-border-color-lighter); border-radius:6px; font-size:12px; }.catalog-item span,.catalog-item small { color:var(--el-text-color-secondary); }
.composer { position:sticky; bottom:0; flex:none; max-height:60%; overflow-y:auto; padding:12px; border:1px solid var(--el-border-color); border-radius:10px; background:var(--el-bg-color); }.composer__footer { display:flex; justify-content:space-between; align-items:center; gap:12px; margin-top:8px; color:var(--el-text-color-secondary); font-size:12px; }
@media (max-width:800px) { .answer-charts,.catalog-list { grid-template-columns:1fr; }.factory-analysis-chat__header { flex-direction:column; }.scope-row :deep(.period-selector) { min-width:100%; }.scope-row .el-select { flex:1; min-width:180px; } }
@media (max-width: 420px) { .turn--user { max-width: min(78%, 320px); } }
</style>
