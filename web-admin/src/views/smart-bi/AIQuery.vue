<script lang="ts">
export interface ChatSessionStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

function chatSessionScopePart(value: unknown): string {
  const normalized = value === null || value === undefined ? '' : String(value).trim();
  return normalized ? encodeURIComponent(normalized) : 'anon';
}

/** A browser tab may serve several users of one factory; scope memory to both. */
export function buildChatSessionStorageKey(factoryId: unknown, userId: unknown): string {
  return `smartbi.chatSessionId.${chatSessionScopePart(factoryId)}.${chatSessionScopePart(userId)}`;
}

/** Read only the supplied identity-scoped key; legacy factory-only keys are ignored. */
export function getOrCreateScopedChatSessionId(
  storage: ChatSessionStorage,
  key: string,
  createId: () => string,
): string {
  const existing = storage.getItem(key);
  if (existing) return existing;
  const created = createId();
  storage.setItem(key, created);
  return created;
}
</script>

<script setup lang="ts">
/**
 * SmartBI AI 问答页面
 * 支持自然语言查询、快捷问题、对话历史和图表展示
 * 连接 Python SmartBI 服务获取真实分析结果
 */
import { ref, computed, onMounted, onUnmounted, onBeforeUnmount, nextTick, watch } from 'vue';
import { displayWeimeiMaterialAnswer, displayWeimeiMaterialData } from '@/utils/weimeiMaterialDisplay';
import { useChartResize } from '@/composables/useChartResize';
import { useRoute } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { pickDefaultQuickQuestions } from './quickQuestions';
import { chatAnalysis, chatAnalysisStream, getUploadHistory, deduplicateUploads, logFeedback, type AnalysisResult, type AIInsightData, type ChartConfig, type UploadHistoryItem } from '@/api/smartbi';
import { executeIntent, fetchCachedXlsx, submitIntentFeedback, type IntentExecuteResponse, type PageAction } from '@/api/smartbi/intent-chat';
import { degradedNotice } from '@/api/smartbi/degradedNotice';
import AiDegradedNotice from './components/AiDegradedNotice.vue';
import { usePermissionStore } from '@/store/modules/permission';
import AiOperationCard from './components/chat/AiOperationCard.vue';
import AiReadOnlyWriteNotice from './components/chat/AiReadOnlyWriteNotice.vue';
import { resolveColumnLabel, columnMinWidth } from './components/chat/aiTableColumns';
import { listFactoryTemplates, type FactoryTemplate } from '@/api/smartbi/materialized';
import { getTemplateTitle } from './composables/useTemplateMap';
import { ALL_DATA_SOURCE_ID, onlyCompletedUploads, pickInitialDataSourceId } from './composables/useDataSourceSelect';
import { useBusinessMode } from '@/composables/useBusinessMode';
import { buildWelcomeText, quickQuestionsFor, welcomeSourceLabel } from './aiQueryGreeting';
import { ElMessage, ElMessageBox } from 'element-plus';
import {
  ChatDotRound,
  ChatRound,
  Promotion,
  Refresh,
  Delete,
  Download,
  User,
  Cpu,
  TrendCharts,
  Loading,
  Histogram,
  Location,
  Money,
  Coin,
  DataLine,
  PieChart,
  Warning,
  Sort,
  SetUp,
  DataAnalysis,
  Flag,
  MagicStick,
  QuestionFilled
} from '@element-plus/icons-vue';
import { renderAiMarkdown } from '@/utils/aiMarkdown';
import echarts from '@/utils/echarts';
import { CS_TOKENS } from '@/styles/csTokens';
import { processEChartsOptions } from '@/utils/echarts-fmt';
import { i18n } from '@/i18n';
import { localeDate } from '@/i18n/format';
import { AIInsightPanel } from '@/components/smartbi';
import SmartBIEmptyState from '@/components/smartbi/SmartBIEmptyState.vue';
import MaterializedAnalysisPanel from '@/components/smart-bi/MaterializedAnalysisPanel.vue';
import ChartInsightProvider from './components/ChartInsightProvider.vue';
import type { ChartWithMeta, UserPermissions } from './components/chartInsight';
import { chartSignalsFromOption, inferAiChartMeta } from './components/chat/aiChartMeta';
import { historyForSource } from './components/chat/aiChatContext';
import { sanitizeCustomerAiText } from './components/chat/customerAiText';
import { buildJavaIntentChartOption } from './components/chat/javaIntentChartAdapter';
import { canContinueAfterMiss, canContinueAfterPreflight, chooseAiQueryRoute } from './components/chat/aiQueryRoute';
import { getUploadEntryEnabled, streamUploadEntry, uploadEntryBlockedForViewer, type UploadEntryCallbacks } from '@/api/smartbi/uploadEntry';
import { sanitizeFactoryAiText } from './components/chat/factoryAiText';
import { attachClosingParenthesis, fitCompactCategoryLabels, isGroupedDailyAverageTitle, localizeAskChartTitle } from './components/chat/askChartLabels';
import { askPromptLabel } from './components/chat/askPromptLabel';
import FactoryAnalysisChat from './FactoryAnalysisChat.vue';
import { markAnalysisUnhelpful } from '@/api/smartbi/analysis-feedback';
import { readAskHistory, saveAskHistoryMessage } from '@/api/smartbi/askHistory';
import { fromStoredMessage, storedSignature, toStoredMessage } from './askAnswerHistory';
import AnswerBlocksView from './components/chat/AnswerBlocksView.vue';
import { answerTable, chartForAnswerTable, excelTableRows, isTimeSeries, parseAnswerBlocks, SHORT_TIME_SERIES_LIMIT, tableChartView, type AnswerBlocks, type AnswerTable, type FollowUp } from './components/chat/answerBlocks';

const route = useRoute();
const { t, locale } = i18n.global;
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);

/**
 * 图下「一图一分析」的金额/占比可见性 (问题 51 余项, LSM-COSTBI-Q51-SHARE-TEXT)。
 * 改前两处 ChartInsightProvider 写死 { canViewFinance: false }: 不管谁登录, 金额类图下都写
 * 「无成本查看权限」—— F006 工厂总监也一样。改为与成本分析页 / 经营驾驶舱同一判定
 * (permissionStore.canViewPrice, 后端价格字段遮蔽的前端镜像), 不在本页另写角色。
 * 无权账号照旧只说排序, 不出金额和占比。
 */
const chartInsightPerms = computed<UserPermissions>(() => ({ canViewFinance: permissionStore.canViewPrice === true }));

/**
 * AI 对话标准 E2: 开发者遥测的显式开关。URL 带 `?aiDebug=1` 才显示「秒回」/「已物化 N」这类给开发者看的东西; 默认业务用户一律看不到。
 * ⛔ 不用 import.meta.env.DEV 当开关: 本地 dev server 上它恒为 true, 验收时就会漏出来。
 */
const aiDebug = computed(() => route.query?.aiDebug === '1');

/**
 * AI 对话标准 S2/S3: 对话区按钮、芯片 ≥ 32px (Element Plus default 尺寸 = 32px, small = 24px)。
 * 餐饮租户保持原样 (small) —— 餐饮不在本次标准范围内。
 */
const uiBtnSize = computed<'small' | 'default'>(() => (false ? 'small' : 'default'));

/** AI 对话标准 W1: 骨架屏 3 条, 宽度 92% / 78% / 62% */
const SKELETON_BAR_WIDTHS = [92, 78, 62] as const;

// 输入框
const inputQuery = ref('');
const inputRef = ref<HTMLInputElement | null>(null);

// 对话历史
/** 统一入口 (B355-S1B) 这一轮的发送选项; 点选类才有 intentCode / context。 */
interface UnifiedEntryOptions {
  intentCode?: string;
  context?: Record<string, unknown>;
}

interface ChatMessage {
  degradedNotice?: string;
  pagination?: NonNullable<IntentExecuteResponse['pagination']> & { sessionId: string };
  id: string;
  role: 'user' | 'assistant';
  content: string;
  timestamp: Date;
  /** 发出这条消息时选中的上传数据源 (null=未选); 历史上下文与洞察页脚按它隔离, 切源不串 (A7/A8) */
  sourceUploadId?: number | null;
  historyUploadId?: number;
  chart?: {
    type: 'line' | 'bar' | 'pie';
    data: Record<string, unknown>;
  };
  chartConfig?: ChartConfig;
  blockCharts?: Array<ChartConfig | undefined>;
  // P2 综合分析 (2026-06-02): multi-chart answers (synthesis returns several
  // charts — 评价 pie / 门店 bar / VIP bar / 时段 line). Rendered as a stack of
  // chart containers below the answer. Single-chart tools keep using chartConfig.
  charts?: ChartConfig[];
  blocks?: AnswerBlocks;
  query?: string;
  insights?: AIInsightData;
  table?: {
    columns: string[];
    data: Record<string, unknown>[];
  };
  loading?: boolean;
  streaming?: boolean;
  // Fix 3 (Apr 23 2026): source tags so the UI can render a "深入分析"
  // CTA after pre-computed template answers. LLM fallback answers already
  // contain analysis, so no CTA for those.
  source?: string;
  templateCode?: string;
  // Phase 1 (Apr 23 2026): log id of the fallback log row (LLM answers only)
  logId?: number | null;
  cacheToken?: string;
  // Java Tool-Skill answers do not use Python fallback logs. Keep enough context
  // to submit feedback to /ai-intents/feedback and feed the intent learning loop.
  feedbackTarget?: {
    source: 'java-intent';
    userInput: string;
    intentCode: string;
    sessionId?: string;
  };
  feedbackValue?: 1 | -1 | 0;  // local optimistic state
  feedbackPending?: boolean;  // Phase 1.5 Task 1 nit: prevent double-click POSTs
  incompleteAnswer?: boolean;
  // P2 guardrail (Apr 24 2026): backend flags numeric hallucination in
  // LLM output (e.g. "合计 3.4 亿" on a 36M dataset).
  warning?: string | null;
  /** 「全部数据」时后端按问题自动选用的数据表名 (SSE data_source 事件) */
  autoSourceLabel?: string | null;
  autoSourceUploadId?: number;
  incompleteReason?: AnalysisResult['incompleteReason'] | 'connection_interrupted' | 'unknown';
  uploadChoices?: AnalysisResult['uploadChoices'];
  userMessageId?: string;
  analysisRequest?: Parameters<typeof chatAnalysisStream>[0];
  // B355-S1B: 这一轮走了 Java 统一入口 (开关开 + 显式选表)。重试必须沿用同一入口, 不得掉回直连上传问答。
  unifiedEntry?: UnifiedEntryOptions;
  // 统一入口先问按钮: 点选要带 intentCode + sessionId (与 clarifyActions 同序)。
  clarifyChoices?: Array<{ label: string; intentCode: string; params: Record<string, unknown> }>;
  // Original query for retry button to re-send.
  origQuery?: string;
  // AI Chat Unification (2026-05-13): Tool produced a downloadable file.
  // Bubble shows a prominent blue "下载 Excel" button — user must click.
  downloadAttachment?: {
    cacheKey: string;
    filename: string;       // e.g. "收入管理报表_2025-03-01_2025-03-31.xlsx"
    factoryId: string;
    downloading?: boolean;  // local UI state during fetch
  };
  // P1 conversational-depth (2026-06-02): gold-tool answers carry these.
  // suggestedFollowups: clickable down-drill chips ({label shown, question sent}).
  // glossary: term → 通俗定义 for the expandable 字段说明 block + local meta-Q answers.
  // chartGuide: one-liner explaining how to read the chart.
  suggestedFollowups?: Array<{ label: string; question: string; ownerActionScenario?: string }>;
  // NEED_CLARIFICATION 的可点选项 (SELECT_INTENT.actionName), 点了按问题发送。
  clarifyActions?: string[];
  glossary?: Record<string, string>;
  chartGuide?: string;
  // UI local state for the expandable 字段说明/怎么看图 block.
  depthExpanded?: boolean;
  // AI 读写分离 (2026-07-23): 操作类状态 (READ_MODE_WRITE_BLOCKED / WRITE_CONFIRM_REQUIRED /
  // PREVIEW / DEMO_WRITE_BLOCKED / PENDING_APPROVAL / NO_PERMISSION / PERMISSION_DENIED)
  // 的完整响应挂到消息上, 模板据此渲染 AiOperationCard / 咨询 tab 拦截卡, 取代默认气泡.
  operationResponse?: IntentExecuteResponse;
}

interface RestaurantConversationContext {
  focusEntity?: {
    type: 'dish' | 'store';
    name: string;
  };
  windowLabel?: string;
  requestedMetrics: string[];
  analysisAction?: 'lookup' | 'compare' | 'diagnose' | 'optimize';
}

// ==================== ChartInsightProvider: runtime type→meta mapping ====================

const EXOTIC_CHART_TYPES_AIQUERY = new Set(['scatter', 'waterfall', 'radar', 'heatmap', 'gauge', 'funnel', 'sankey']);

/**
 * Build ChartWithMeta from a ChatMessage's chartConfig (single-chart case).
 * message.chartConfig.type: 'line'|'bar'|'pie'
 * message.chartConfig.option: ECharts option with xAxis.data and series[].data
 * Context: AI chat may serve factory or restaurant tenants — use 'factory' as safe domain default.
 */
function chartOptionTitle(opt: Record<string, unknown>, fallback = ''): string {
  const title = opt['title'];
  if (title && typeof title === 'object') {
    return String((title as Record<string, unknown>)['text'] ?? fallback);
  }
  return fallback;
}

function extractChartLabels(opt: Record<string, unknown>, chartType: string): string[] {
  const primary = Array.isArray(opt['series']) ? opt['series'][0] as Record<string, unknown> | undefined : undefined;
  const categoryAxis = (value: unknown, index: unknown) => Array.isArray(value)
    ? value[typeof index === 'number' ? index : 0] : value;
  const xAxis = categoryAxis(opt['xAxis'], primary?.['xAxisIndex']);
  if (xAxis && typeof xAxis === 'object' && Array.isArray((xAxis as Record<string, unknown>)['data'])) {
    return ((xAxis as Record<string, unknown>)['data'] as unknown[]).map((item) => String(item));
  }
  const yAxis = categoryAxis(opt['yAxis'], primary?.['yAxisIndex']);
  if (yAxis && typeof yAxis === 'object' && Array.isArray((yAxis as Record<string, unknown>)['data'])) {
    return ((yAxis as Record<string, unknown>)['data'] as unknown[]).map((item) => String(item));
  }
  if (chartType === 'pie' && Array.isArray(opt['series'])) {
    const series = opt['series'] as Array<Record<string, unknown>>;
    const data = Array.isArray(series[0]?.data) ? series[0].data as unknown[] : [];
    return data.map((item, index) => {
      if (item && typeof item === 'object' && 'name' in item) {
        return String((item as { name?: unknown }).name ?? t('common.ask.chartItem', { number: index + 1 }));
      }
      return t('common.ask.chartItem', { number: index + 1 });
    });
  }
  return [];
}

function normalizeSeriesData(opt: Record<string, unknown>, chartType: string) {
  if (!Array.isArray(opt['series'])) return [];
  return (opt['series'] as Array<Record<string, unknown>>).map(s => ({
    name: typeof s['name'] === 'string' ? s['name'] : undefined,
    type: typeof s['type'] === 'string' ? s['type'] : chartType,
    stack: typeof s['stack'] === 'string' ? s['stack'] : undefined,
    xAxisIndex: typeof s['xAxisIndex'] === 'number' ? s['xAxisIndex'] : undefined,
    yAxisIndex: typeof s['yAxisIndex'] === 'number' ? s['yAxisIndex'] : undefined,
    unit: typeof s['unit'] === 'string' ? s['unit'] : undefined,
    data: Array.isArray(s['data']) ? s['data'] : [],
  }));
}

const insightCharts = new WeakMap<ChatMessage, WeakMap<ChartConfig, ChartWithMeta>>();

function messageChartWithMeta(msg: ChatMessage, cfg = msg.chartConfig): ChartWithMeta | null {
  if (!isCompleteAnswer(msg) || !cfg?.option) return null;
  let charts = insightCharts.get(msg);
  if (!charts) insightCharts.set(msg, charts = new WeakMap());
  const existing = charts.get(cfg);
  if (existing) return existing;
  const ct = (cfg.type ?? '').toLowerCase();
  if (EXOTIC_CHART_TYPES_AIQUERY.has(ct)) return null;
  if (ct !== 'bar' && ct !== 'line' && ct !== 'pie') return null;

  const opt = cfg.option as Record<string, unknown>;
  const title = chartOptionTitle(opt, cfg.title ?? '');
  const xData = extractChartLabels(opt, ct);
  const seriesData = normalizeSeriesData(opt, ct);
  const content = msg.charts?.includes(cfg) ? undefined : msg.content;
  const meta = inferAiChartMeta({ chartType: ct, title, content, ...chartSignalsFromOption(opt) });

  const chart = {
    chartType: ct,
    title,
    meta,
    datasetId: msg.autoSourceUploadId ?? msg.sourceUploadId ?? undefined,
    config: { xAxis: { data: xData }, series: seriesData, possibleTotalRow: opt.possibleTotalRow },
  };
  charts.set(cfg, chart);
  return chart;
}

function firstUsableAnalysisChart(charts?: ChartConfig[] | null): ChartConfig | undefined {
  return charts?.find(({ type, option }) => {
    if (!option) return false;
    const hasDistinctLabels = (values: unknown[]) => new Set(values.map(value => {
      const label = value && typeof value === 'object' && 'value' in value ? value.value : value;
      return typeof label === 'string' || typeof label === 'number' ? String(label).trim() : '';
    }).filter(Boolean)).size > 1;
    if (type === 'pie') return hasDistinctLabels(extractChartLabels(option, type));
    return [option.xAxis, option.yAxis].flat().every(axis => {
      if (!axis || typeof axis !== 'object' || !('data' in axis) || !Array.isArray(axis.data)) return true;
      const name = 'name' in axis ? String(axis.name ?? '') : '';
      const unitAxis = /单位(?:\s*[（(].*[）)])?$|币种|(?:^|[\s_-])(?:uom|udm|units?|unità|currency|valuta)(?:$|[\s_-])|unitOfMeasure/i;
      return !unitAxis.test(name.trim()) && hasDistinctLabels(axis.data);
    });
  });
}

// 客户反馈 (Sheet 7/20): 复杂问题无法生成图表时, 数据要能导出 xlsx 供
// 数据分析师做高级分析。凡带图表/表格数据的 AI 回答均可一键导出。
function isComplexAnalysisGap(msg: ChatMessage): boolean {
  return Boolean(
    msg.role === 'assistant'
    && /价格弹性|回归曲线|线性回归|决定系数|置信区间|复杂图表/.test(msg.content || ''),
  );
}

function messageHasExportableData(msg: ChatMessage): boolean {
  return Boolean(
    msg.role === 'assistant'
    && !msg.loading && !msg.streaming
    && (
      msg.chartConfig?.option
      || msg.charts?.length
      || msg.table?.data?.length
      || isComplexAnalysisGap(msg)
    ),
  );
}

function messageExportLabel(msg: ChatMessage): string {
  return isComplexAnalysisGap(msg)
    && !msg.chartConfig?.option
    && !msg.charts?.length
    && !msg.table?.data?.length
    ? t('common.ask.exportTemplate')
    : t('common.ask.exportData');
}

function chartOptionToRows(
  opt: Record<string, unknown>, chartType: string,
): Record<string, unknown>[] {
  const ct = (chartType || '').toLowerCase();
  const series = normalizeSeriesData(opt, ct);
  if (!series.length) return [];
  if (ct === 'pie') {
    const data = (series[0]?.data ?? []) as Array<Record<string, unknown> | number>;
    return data.map(d =>
      typeof d === 'object' && d !== null
        ? { 名称: (d as Record<string, unknown>)['name'], 数值: (d as Record<string, unknown>)['value'] }
        : { 数值: d },
    );
  }
  const labels = extractChartLabels(opt, ct);
  const rowCount = labels.length || Math.max(...series.map(s => s.data?.length ?? 0), 0);
  const rows: Record<string, unknown>[] = [];
  for (let i = 0; i < rowCount; i++) {
    const row: Record<string, unknown> = { 类别: labels[i] ?? i + 1 };
    for (const s of series) {
      const cell = s.data?.[i];
      row[s.name || '数值'] = (
        typeof cell === 'object' && cell !== null && 'value' in (cell as Record<string, unknown>)
          ? (cell as Record<string, unknown>)['value']
          : cell
      );
    }
    rows.push(row);
  }
  return rows;
}

async function exportMessageData(msg: ChatMessage, structured?: { table: AnswerTable; notice: string; sheet: string }): Promise<void> {
  if (msg.loading || msg.streaming || (structured && isTyping.value)) return;
  try {
    const XLSX = await import('xlsx');
    const wb = XLSX.utils.book_new();
    const usedNames = new Set<string>();
    const sheetName = (raw: string, fallback: string): string => {
      let name = (raw || fallback).replace(/[\\/?*[\]:]/g, '').slice(0, 28) || fallback;
      let unique = name; let n = 2;
      while (usedNames.has(unique)) unique = `${name}_${n++}`;
      usedNames.add(unique);
      return unique;
    };
    if (structured) {
      const ws = XLSX.utils.aoa_to_sheet(excelTableRows(structured.table, structured.notice));
      XLSX.utils.book_append_sheet(wb, ws, sheetName(structured.sheet, 'Data'));
    }
    const chartCfgs: ChartConfig[] = structured ? [] : [
      ...(msg.chartConfig?.option ? [msg.chartConfig] : []),
      ...(msg.charts ?? []),
    ];
    chartCfgs.forEach((cfg, i) => {
      const opt = cfg.option as Record<string, unknown> | undefined;
      if (!opt) return;
      const rows = chartOptionToRows(opt, cfg.type ?? '');
      if (!rows.length) return;
      const ws = XLSX.utils.json_to_sheet(rows);
      XLSX.utils.book_append_sheet(wb, ws, sheetName(chartOptionTitle(opt, cfg.title ?? ''), `图表${i + 1}`));
    });
    if (!structured && msg.table?.data?.length) {
      const ws = XLSX.utils.json_to_sheet(msg.table.data);
      XLSX.utils.book_append_sheet(wb, ws, sheetName('明细数据', '明细数据'));
    }
    if (!wb.SheetNames.length && isComplexAnalysisGap(msg)) {
      const requiredFields = [
        '菜品名称', '日期', '门店', '价格', '销量', '销售额', '订单数',
        '促销活动', '渠道', '营业时段', '缺货情况', '对照门店或对照时段',
      ];
      const ws = XLSX.utils.aoa_to_sheet([
        requiredFields,
        requiredFields.map(() => ''),
      ]);
      XLSX.utils.book_append_sheet(wb, ws, sheetName('分析数据模板', '分析数据模板'));
    }
    if (!wb.SheetNames.length) {
      ElMessage({ message: t('common.ask.noExport'), type: 'info' });
      return;
    }
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-');
    XLSX.writeFile(wb, `${structured?.sheet ?? 'AI分析数据'}_${stamp}.xlsx`);
  } catch (e) {
    const error = t('common.ask.answer.exportFailed');
    ElMessage({ message: error, type: 'error', duration: 0, showClose: true });
  }
}

// 当前分析上下文 (用于连续对话)
const currentData = ref<unknown[]>([]);
const currentFields = ref<Array<{ original: string; standard: string }>>([]);
const currentTableType = ref<string>('');

// 数据源：自动加载最新上传作为分析上下文
const dataSources = ref<UploadHistoryItem[]>([]);
const dataSourcesLoaded = ref(false);
const selectedUploadId = ref<number | null>(null);
const defaultUploadId = ref<number | null>(null);
// Show the automatic source as the placeholder so choosing that same file is an explicit selection.
const sourcePickerValue = computed({
  get: () => defaultUploadId.value !== null && defaultUploadId.value === selectedUploadId.value
    ? null : selectedUploadId.value,
  set: (uploadId: number | null) => {
    defaultUploadId.value = null;
    selectedUploadId.value = uploadId;
  },
});
const defaultUpload = computed(() => dataSources.value.find(d => d.id === defaultUploadId.value));
const { isRestaurant: isRestaurantTenant } = useBusinessMode();
/** 实际发给后端的上传 id: 「全部数据」(0) 与未选一样记 null。 */
const effectiveUploadId = computed<number | null>(() => selectedUploadId.value || null);
const hasExplicitUpload = computed(() => effectiveUploadId.value !== null && effectiveUploadId.value !== defaultUploadId.value);
/** 问题落在上传数据上: 选了具体表, 或选了「全部数据」且确有上传 (后端按问题选表)。 */
const hasUploadScope = computed<boolean>(() =>
  Boolean(selectedUploadId.value)
  || (selectedUploadId.value === ALL_DATA_SOURCE_ID && dataSources.value.length > 0));
const dataSourceLabel = computed(() => welcomeSourceLabel(dataSourcesLoaded.value, selectedUploadId.value, dataSources.value));

const chatHistory = ref<ChatMessage[]>([]);
const showStarterQuestions = computed(() => chatHistory.value.every((message) => message.id === 'welcome'));
const chatContainerRef = ref<HTMLDivElement | null>(null);

// v2 conversation memory (Apr 26 2026): server-side session id persisted in
// sessionStorage so a follow-up question on the same tab inherits the parent
// answer summary. Survives page reload (sessionStorage), clears on tab close
// or when user clicks "新会话". Key is namespaced per factory + authenticated
// user so account switching in one tab cannot reuse another user's session.
const CHAT_SESSION_KEY = computed(() => buildChatSessionStorageKey(
  factoryId.value,
  authStore.user?.id,
));
function createChatSessionId(): string {
  // Use crypto.randomUUID when available; fallback to RFC4122 v4 polyfill.
  return (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function')
    ? crypto.randomUUID()
    : 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
        const r = (Math.random() * 16) | 0;
        return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
      });
}
function getOrCreateChatSessionId(): string {
  try {
    return getOrCreateScopedChatSessionId(
      sessionStorage,
      CHAT_SESSION_KEY.value,
      createChatSessionId,
    );
  } catch {
    // sessionStorage may be blocked (private mode) — still return a per-call
    // UUID so the request goes through, just without continuity.
    return createChatSessionId();
  }
}
function resetChatSession(): void {
  javaIntentSessionId.value = undefined;
  operateSessionId.value = '';
  // 新话题保留历史气泡，但上一轮的按钮和文字补答都应失效。
  if (pendingTurn.value) {
    const { messageId } = pendingTurn.value;
    pendingTurn.value = null;
    const bubble = chatHistory.value.find(m => m.id === messageId);
    if (bubble) {
      bubble.clarifyActions = undefined;
      bubble.clarifyChoices = undefined;
    }
  }
  try {
    sessionStorage.removeItem(CHAT_SESSION_KEY.value);
  } catch {
    // ignore — sessionStorage blocked
  }
}

// B335: 问数答复 (正文/图表/缓存档/反馈) 刷新或重挂载后回读。只读本人 + 本厂 + 本标签页会话
// (服务端按 JWT 再校验, 他人会话读成 404); 金额由服务端按「当前」价格权限重新遮盖。
// 每条消息首次保存时绑定到当时的会话, 之后「新话题」换会话也不会把旧答复搬进新会话。
const historySessionByMessage = new Map<string, string>();
const historySignatures = new Map<string, string>();
let historyIdentity = '';
let historyPersistTimer: ReturnType<typeof setTimeout> | undefined;
let historyRestoreAbort: AbortController | undefined;

function readExistingChatSessionId(): string | null {
  try {
    return sessionStorage.getItem(CHAT_SESSION_KEY.value);
  } catch {
    return null;
  }
}

function resetAnswerHistoryTracking(): void {
  clearTimeout(historyPersistTimer);
  historyRestoreAbort?.abort();
  historySessionByMessage.clear();
  historySignatures.clear();
}

function renderRestoredCharts(messages: ChatMessage[]): void {
  void nextTick(() => {
    for (const message of messages) {
      if (message.role !== 'assistant' || answerTable(message.blocks)) continue;
      // 渲染会就地补 grid/label 等选项; 用副本渲染, 回读的消息保持与已存版本一致, 不触发回写。
      const copy = (chart: ChartConfig): ChartConfig => JSON.parse(JSON.stringify(chart)) as ChartConfig;
      if (message.chartConfig) renderChartFromConfig(message.id, copy(message.chartConfig));
      message.charts?.forEach((chart, index) => renderChartFromConfig(`${message.id}__${index}`, copy(chart)));
    }
  });
}

async function restoreAnswerHistory(): Promise<void> {
  const identity = CHAT_SESSION_KEY.value;
  historyIdentity = identity;
  const sessionId = readExistingChatSessionId();
  if (!sessionId) return;
  const controller = new AbortController();
  historyRestoreAbort = controller;
  const result = await readAskHistory(sessionId, controller.signal);
  if (controller.signal.aborted || identity !== CHAT_SESSION_KEY.value || result.status !== 'ok') return;
  // 用户在回读返回前已经开始提问: 不覆盖当前屏幕。
  if (chatHistory.value.some(message => message.id !== 'welcome')) return;
  const restored = result.messages.map((stored) => {
    const message = fromStoredMessage(stored) as unknown as ChatMessage;
    historySessionByMessage.set(message.id, sessionId);
    const signature = toStoredMessage(message);
    if (signature) historySignatures.set(message.id, storedSignature(signature));
    return message;
  });
  chatHistory.value = [...chatHistory.value.filter(message => message.id === 'welcome'), ...restored];
  renderRestoredCharts(restored);
}

function persistAnswerHistory(): void {
  clearTimeout(historyPersistTimer);
  if (!historyIdentity || historyIdentity !== CHAT_SESSION_KEY.value) return;
  const sessionId = readExistingChatSessionId();
  chatHistory.value.forEach((message, seq) => {
    const stored = toStoredMessage(message);
    const owner = historySessionByMessage.get(message.id) ?? sessionId;
    if (!stored || !owner) return;
    historySessionByMessage.set(message.id, owner);
    const signature = storedSignature(stored);
    if (historySignatures.get(message.id) === signature) return;
    historySignatures.set(message.id, signature);
    void saveAskHistoryMessage(owner, seq, stored).then((ok) => {
      if (!ok && historySignatures.get(message.id) === signature) historySignatures.delete(message.id);
    });
  });
}

// P1-B: 时间变体追问 map — 前端静态补充. 后端 gold 工具已对时间参数化,
// 点击 chip 只是预填+提交一个新问题, 走现有 intent 路由.
// key = 问题模式 (substring match), value = 追问 chip 列表.
// 注意: 追问 chip 应避免"怎么样"结尾(命中 GENERAL_QUESTION 高阈值会被拒绝).
const RESTAURANT_TIME_FOLLOWUPS: Array<{
  patterns: string[];
  followups: Array<{ label: string; question: string }>;
}> = [
  {
    // L1 行业参考做法 (Sheet 7/20 经营分析深度 L1): 诊断类问题挂可点问的
    // 方法论入口, 不自动追加进回答正文 (准确性优先)。
    patterns: ['毛利率', '毛利'],
    followups: [
      { label: '行业参考做法', question: '毛利率偏低的行业参考做法' },
    ],
  },
  {
    patterns: ['损耗', '浪费', '报损'],
    followups: [
      { label: '行业参考做法', question: '食材损耗偏高的行业参考做法' },
    ],
  },
  {
    patterns: ['出餐', '上菜'],
    followups: [
      { label: '行业参考做法', question: '出餐慢的行业参考做法' },
    ],
  },
  {
    patterns: ['营收趋势', '收入趋势', '月度趋势'],
    followups: [
      { label: '本季度', question: '本季度营收趋势' },
      { label: '今年', question: '今年营收趋势' },
      { label: '近30天', question: '近30天营收趋势' },
      { label: '今年 vs 去年', question: '今年与去年营收对比' },
    ],
  },
  {
    patterns: ['总营业额', '营业额多少', '今年营收', '本季度营收'],
    followups: [
      { label: '上个月', question: '上个月总营业额' },
      { label: '本季度', question: '本季度总营业额' },
      { label: '今年', question: '今年总营业额' },
      { label: '去年同期', question: '去年同期总营业额' },
    ],
  },
  {
    patterns: ['哪个菜卖得最好', '哪个菜卖得好', '畅销', '热销', '爆款'],
    followups: [
      { label: '上个月', question: '上个月哪个菜卖得最好' },
      { label: '本季度', question: '本季度哪个菜卖得最好' },
      { label: '今年', question: '今年哪个菜卖得最好' },
      { label: '近30天', question: '近30天畅销菜品' },
    ],
  },
  {
    patterns: ['慢销', '滞销'],
    followups: [
      { label: '上个月', question: '上个月慢销菜品' },
      { label: '本季度', question: '本季度慢销菜品' },
      { label: '近60天', question: '近60天慢销菜品' },
      { label: '行业参考做法', question: '慢销菜品的行业参考做法' },
    ],
  },
  {
    // Sheet 7/22: 问"哪家"是要第一名, 时间追问必须同题换窗, 不能换成对比/排名全览
    patterns: ['哪家店业绩最好', '哪家门店业绩最好', '哪家店最赚钱'],
    followups: [
      { label: '上个月', question: '上个月哪家店业绩最好' },
      { label: '本季度', question: '本季度哪家店业绩最好' },
      { label: '今年', question: '今年哪家店业绩最好' },
      { label: '近30天', question: '近30天哪家店业绩最好' },
      { label: '行业参考做法', question: '门店业绩差距的行业参考做法' },
    ],
  },
  {
    patterns: ['门店业绩', '门店销售', '门店对比'],
    followups: [
      { label: '上个月', question: '上个月门店业绩对比' },
      { label: '本季度', question: '本季度门店业绩对比' },
      { label: '今年', question: '今年各门店营收排名' },
      { label: '近30天', question: '近30天门店销售对比' },
      { label: '行业参考做法', question: '门店业绩差距的行业参考做法' },
    ],
  },
  {
    patterns: ['客户评价', '评价情况', '口碑', '平台口碑'],
    followups: [
      { label: 'VIP 评价', question: 'VIP客户评价情况' },
      { label: '差评门店', question: '哪家店差评最多' },
      { label: '高频好评词', question: '高频好评词有哪些' },
      { label: '回复率', question: '平台评价回复率' },
      { label: '行业参考做法', question: '差评偏多的行业参考做法' },
    ],
  },
  {
    patterns: ['VIP', 'vip', '会员'],
    followups: [
      { label: '本季度', question: '本季度VIP客户分析' },
      { label: '今年', question: '今年VIP客户分析' },
      { label: 'VIP评价', question: 'VIP客户评价情况' },
    ],
  },
  {
    patterns: ['客单价'],
    followups: [
      { label: '上个月', question: '上个月客单价' },
      { label: '本季度', question: '本季度客单价' },
      { label: '门店对比', question: '各门店客单价对比' },
      { label: '行业参考做法', question: '客单价偏低的行业参考做法' },
    ],
  },
  {
    patterns: ['外卖占比', '外卖'],
    followups: [
      { label: '上个月', question: '上个月外卖占比' },
      { label: '本季度', question: '本季度外卖占比' },
      { label: '堂食外卖', question: '堂食外卖对比' },
    ],
  },
  {
    patterns: ['周末周中', '周末'],
    followups: [
      { label: '上个月', question: '上个月周末与工作日营收对比' },
      { label: '本季度', question: '本季度周末与工作日对比' },
    ],
  },
  {
    patterns: ['优惠券', '促销'],
    followups: [
      { label: '上个月', question: '上个月优惠券使用情况' },
      { label: '本季度', question: '本季度优惠券使用情况' },
      { label: '本月', question: '本月优惠券使用情况' },
    ],
  },
];

// Apr 27 2026 (F6): caps-aware 快捷问题 — chip 内容根据当前数据集 domain
// 动态切换. 之前固定 8 个 sales-focused chips 在 reviews/finance/member 数据集
// 上点了会触发 capability_short_circuit 拒绝, UX 误导.
//
// Heuristic: 用 file_name + sheet_name 关键词推断 domain. 错了无功能损失,
// 只是少一个相关 chip — fallback 到通用销售 chip 组.
// 快捷问题表与工厂/餐饮分组见 ./aiQueryGreeting.ts (LSM-COSTBI 第 9 项: 工厂租户不出餐饮词)

// Some uploads have filenames that arrive as GBK bytes mis-decoded as
// Latin-1 (e.g. "评价下载" → "ÆÀ¼ÛÏÂÔØ"). The Excel parser reads .xls/.csv
// names from Windows-style file systems where Chinese is GBK; the byte
// sequence is then JSON-serialized as if Latin-1. To recover, re-encode
// each char's code-point as a GBK byte and decode as GBK.
//
// Try BOTH GBK and UTF-8 since some filenames may legitimately be UTF-8
// mis-decoded (different upload paths). Use GBK first since prod uploads
// (qhj_*) all match GBK pattern.
function recoverUtf8(s: string): string {
  if (!s) return '';
  // Already-Chinese: untouched.
  if (/[一-鿿]/.test(s)) return s;
  try {
    const bytes = new Uint8Array([...s].map(c => c.charCodeAt(0)));
    if (bytes.some(b => b > 0xFF)) return s;
    // Try GBK first (most common on prod uploads).
    try {
      const gbk = new TextDecoder('gbk', { fatal: true }).decode(bytes);
      if (/[一-鿿]/.test(gbk)) return gbk;
    } catch { /* not GBK */ }
    // Fallback UTF-8.
    try {
      const utf8 = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
      if (/[一-鿿]/.test(utf8)) return utf8;
    } catch { /* not UTF-8 either */ }
    return s;
  } catch {
    return s;
  }
}

function inferDomainFromFilename(name: string): string {
  if (!name) return 'default';
  const n = (recoverUtf8(name) + ' ' + name).toLowerCase();
  // Order matters: review checks first since "会员" + "评价" overlap less
  if (/评价|评论|review|rating|comment/.test(n)) return 'review';
  if (/会员|储值|membership|vip|member|card|huiyuan|会员卡|卡详情/.test(n)) return 'member';
  if (/收入管理|利润|损益|资产负债|财务|finance|profit|revenue|income|p[\W_]?l/.test(n)) return 'finance';
  if (/库存|进销存|采购|inventory|stock|purchase|kucun/.test(n)) return 'inventory';
  return 'default';
}

// 页头数字专员头像 (public/ 下静态图; 用绑定而不是字面量, 避免被 Vite 当模块资源解析)
const agentAvatarSrc = '/digital-employees/accountant.png';
// Factory-only free-question analysis is an explicit child mode.
const isFactoryAnalysisMode = computed(() => route.query.mode === 'factory');

function customerSafeAnswer(text: string): string {
  // 对话标准 V3: 不给业务用户看英文字段名/状态码 (问题 52)
  return sanitizeFactoryAiText(text);
}
const ownerActionSessionId = ref('');
const currentOwnerActionScenario = ref('');
const pendingOwnerActionScenario = ref('');

function shouldSendOwnerActionContext(query: string, analysisContinuation = false): boolean {
  if (!false) return false;
  if (analysisContinuation) return false;
  const text = query.trim();
  return false;
}

function ownerActionFollowups(items?: string[], scenario?: string): Array<{ label: string; question: string; ownerActionScenario?: string }> {
  return (items ?? []).slice(0, 4).map((question) => ({
    label: question.length > 18 ? `${question.slice(0, 18)}...` : question,
    question,
    ownerActionScenario: scenario,
  }));
}

const quickQuestions = computed<string[]>(() => {
  const item = dataSources.value.find(d => d.id === selectedUploadId.value);
  const fname = item?.fileName || item?.originalFileName || '';
  const sname = (item as any)?.sheetName || '';
  const domain = inferDomainFromFilename(fname + ' ' + sname);
  // 按租户 + 数据集领域取题 (#1835); 工厂租户且没推断出专属领域时, 换成识别链已验证能正确路由的原话 (#1865)
  const domainQuestions = quickQuestionsFor(authStore.businessDomain, domain);
  return pickDefaultQuickQuestions(domainQuestions, domain === 'default', authStore.factoryType);
});
const queryPlaceholder = computed(() => {
  return t('common.ask.placeholder');
});

function buildWelcomeMessage(): string {
  return buildWelcomeText(authStore.businessDomain, dataSourceLabel.value);
}

// 问候语随数据源更新: 之前只在挂载时写一次, 切换数据源后仍显示旧文件名 (LSM-COSTBI 第 9 项)
watch([dataSourceLabel, locale], () => {
  const welcome = chatHistory.value.find(m => m.id === 'welcome');
  if (welcome) welcome.content = buildWelcomeMessage();
});

// 自动补全候选 — 覆盖 35 个模板的高频 sample_queries(177 中精选)
// 命中这里的任何 query → Python RAG 秒回(sim=1.0 via template embedding)
const autocompleteSuggestions = [
  // 菜品
  '畅销品 Top 5', '畅销品排行', '热销菜品', '爆款菜品有哪些',
  '慢销菜品', '滞销菜品', '哪些菜卖不出去', '销量垫底',
  '哪个菜品类别卖得多', '品类销量排名',
  // 门店
  '哪家店业绩最好', '哪家店业绩最差', '业绩冠军是哪家店',
  '门店业绩排名', '哪家店客单价最高', '门店营收对比',
  // 员工
  '员工里谁最厉害', '最厉害的员工', '谁是销售冠军',
  '服务员业绩排名', '员工绩效排名',
  // 时间
  '峰值月份', '营收最高的月份', '月度趋势', '哪个月营业额最高',
  '周末周中对比', '周末生意好还是平日', '礼拜几卖得最好',
  // 异常
  '最近销售异常吗', '营收暴跌月份', '异常月识别',
  // 渠道/付款
  '外卖占比多少', '堂食外卖对比', '付款方式占比',
  '移动支付占比', '美团订单',
  // 套餐/优惠
  '套餐使用率', '优惠券使用情况', '折扣率',
  // 桌位
  '包厢客人点什么菜', '桌位类型对比',
  // 反结账
  '反结账情况', '反结账多吗',
  // 会员
  '会员消费情况', '储值卡使用'
];

// ── 措施③ 推荐机制 "猜你想问" ───────────────────────────────────────────
// 列出该工厂已物化的模板, 渲染成可点 chip. 点击 → 把输入框设为模板中文标题
// 并自动提交 → 命中物化缓存 (0 LLM token + ~230ms), 比开放 NL 链快且便宜.
// 这是把 "开放 NL" 转成 "受限选择" 的核心杠杆.
const recommendTemplates = ref<FactoryTemplate[]>([]);
const recommendLoading = ref(false);

// 优先展示 is_recommended (Top 3), 再按物化次数补满, 最多 6 个 chip.
const recommendChips = computed<FactoryTemplate[]>(() => {
  const all = recommendTemplates.value;
  const recommended = all.filter((t) => t.isRecommended);
  const rest = all.filter((t) => !t.isRecommended);
  return [...recommended, ...rest].slice(0, 6);
});

// chip 显示用 FE 短标题 (useTemplateMap) override 后端 registry 长标题; 缺失回退后端 title.
function recommendChipLabel(t: FactoryTemplate): string {
  const feTitle = getTemplateTitle(t.code);
  // getTemplateTitle 未命中时返回 code 本身 → 退回后端 title.
  return feTitle === t.code ? (t.title || t.code) : feTitle;
}

async function loadRecommendTemplates() {
  if (!factoryId.value) return;
  recommendLoading.value = true;
  try {
    const res = await listFactoryTemplates();
    recommendTemplates.value = res.success && Array.isArray(res.templates) ? res.templates : [];
  } catch (e) {
    // 推荐区是增强项, 失败不打扰用户 — 只是少一个引导. 不返回假数据.
    console.warn('[ai-query] 加载推荐模板失败:', e);
    recommendTemplates.value = [];
  } finally {
    recommendLoading.value = false;
  }
}

// 快捷按钮用稳定编号选择物化结果，文案只用于显示。
function handleRecommendChip(t: FactoryTemplate) {
  if (isTyping.value) return;
  inputQuery.value = recommendChipLabel(t);
  void sendMessage(recommendationLabel(t), t.code);
}

function recommendationLabel(chip: FactoryTemplate): string {
  const key = `common.ask.recommendation.${chip.code}`;
  return i18n.global.te(key) ? t(key) : recommendChipLabel(chip);
}

// 分析模板系统
interface QueryTemplate {
  id: string;
  category: string;
  icon: string;
  query: string;
}

const templateCategories = ['sales', 'finance', 'cost', 'comparison'];

const queryTemplates: QueryTemplate[] = [
  // 销售分析
  { id: 't1', category: 'sales', icon: 'TrendCharts', query: '分析销售额的月度变化趋势，标注增长和下降的关键月份' },
  { id: 't2', category: 'sales', icon: 'Histogram', query: '按产品或品类统计销售额排名，找出TOP5和末位产品' },
  { id: 't3', category: 'sales', icon: 'Location', query: '对比各区域的销售业绩，分析区域差异的原因' },

  // 财务分析
  { id: 't4', category: 'finance', icon: 'Money', query: '计算并对比各产品线的毛利率，识别高利润和低利润业务' },
  { id: 't5', category: 'finance', icon: 'Coin', query: '分析各项费用（管理费用、销售费用、财务费用）的占比和变化趋势' },
  { id: 't6', category: 'finance', icon: 'DataLine', query: '对比分析收入和利润的变化趋势，计算利润率变动' },

  // 成本分析
  { id: 't7', category: 'cost', icon: 'PieChart', query: '分析成本构成，找出占比最大的成本项目和优化空间' },
  { id: 't8', category: 'cost', icon: 'Warning', query: '检测数据中的异常值和突变点，分析可能的原因' },

  // 对比分析
  { id: 't9', category: 'comparison', icon: 'Sort', query: '进行同比和环比分析，识别增长和下降趋势' },
  { id: 't10', category: 'comparison', icon: 'SetUp', query: '对比实际业绩与预算目标，计算达成率和差异' },
  { id: 't11', category: 'comparison', icon: 'DataAnalysis', query: '综合分析收入、成本、利润、费用等关键经营指标，给出经营建议' },
  { id: 't12', category: 'comparison', icon: 'Flag', query: '将关键指标与食品加工行业平均水平对比，评估竞争力和改进方向' },
];

const selectedCategory = ref('');

const filteredTemplates = computed(() => {
  if (!selectedCategory.value) return queryTemplates;
  return queryTemplates.filter(t => t.category === selectedCategory.value);
});

const useTemplate = (tpl: QueryTemplate) => {
  inputQuery.value = tpl.query;
  // Auto-send the template query
  void sendMessage(t(`common.ask.template.${tpl.id}.label`));
};

// Fix 3 (Apr 23 2026): deep-analysis CTA handlers. Both just feed a
// follow-up query into the regular chat pipeline; because Fix 2 passes
// the last 6 turns as context, the LLM understands "that" / "这个" / etc.
// and gives grounded analysis on top of the template's numbers.
function triggerDeepAnalysis(templateMsg: ChatMessage) {
  const tplHint = templateMsg.templateCode
    ? `（基于刚才的「${templateMsg.templateCode}」结果）`
    : '';
  inputQuery.value = `请结合上面这些数字，分析原因和影响${tplHint}，给出可执行的业务判断`;
  handleSendMessage();
}

function triggerImprovementSuggestions(templateMsg: ChatMessage) {
  const tplHint = templateMsg.templateCode
    ? `针对「${templateMsg.templateCode}」暴露的问题`
    : '针对上面这些数字';
  inputQuery.value = `${tplHint}，给我3-5条可落地的改进建议，说明预期效果和优先级`;
  handleSendMessage();
}

// 相关追问 — 每个模板 3 条交叉维度问题,引导用户深入分析
const RELATED_FOLLOWUPS: Record<string, string[]> = {
  store_performance: ['哪家店客单价最高', '员工里谁最厉害', '峰值月份'],
  staff_performance: ['哪家店业绩最好', '畅销品 Top 5', '反结账情况'],
  dish_sales_top_n: ['慢销菜品', '哪个菜品类别卖得多', '套餐使用率'],
  dish_slow_movers: ['畅销品 Top 5', '优惠券使用情况', '哪家店业绩最差'],
  dish_category_breakdown: ['畅销品 Top 5', '套餐使用率', '包厢客人点什么菜'],
  channel_analysis: ['付款方式占比', '外卖占比多少', '周末周中对比'],
  monthly_trend: ['峰值月份', '最近销售异常吗', '周末周中对比'],
  monthly_anomaly: ['月度趋势', '哪家店业绩最差', '慢销菜品'],
  payment_method_mix: ['优惠券使用情况', '外卖占比多少', '储值卡使用'],
  promotion_impact: ['付款方式占比', '套餐使用率', '反结账情况'],
  weekday_weekend_pattern: ['哪家店业绩最好', '时段销售分布', '优惠券使用情况'],
  combo_usage_rate: ['畅销品 Top 5', '哪个菜品类别卖得多', '哪家店业绩最好'],
  reverse_checkout_stats: ['哪家店业绩最差', '客户评价情况', '员工里谁最厉害'],
  member_consumption: ['储值卡使用', '付款方式占比', '优惠券使用情况'],
  dish_by_table_type: ['畅销品 Top 5', '哪家店业绩最好', '套餐使用率'],
};

function relatedFollowups(templateCode?: string): string[] {
  if (!templateCode) return [];
  return RELATED_FOLLOWUPS[templateCode] || [];
}

function triggerRelatedFollowup(query: string, ownerActionScenario?: string) {
  inputQuery.value = query;
  pendingOwnerActionScenario.value = ownerActionScenario || '';
  void sendMessage(askPromptLabel(query));
}

function isCompleteAnswer(msg: ChatMessage): boolean {
  return msg.role === 'assistant' && !msg.loading && !msg.streaming && !msg.incompleteReason
    && !msg.operationResponse && !msg.clarifyActions?.length && !msg.incompleteAnswer;
}

function canRateAnswer(msg: ChatMessage): boolean {
  return isCompleteAnswer(msg)
    && !msg.blocks?.items.some(block => block.type === 'details' && block.kind === 'fields')
    && Boolean(msg.logId || msg.feedbackTarget || msg.cacheToken);
}

async function sendFeedback(msg: ChatMessage, value: 1 | -1) {
  if (!canRateAnswer(msg) || msg.feedbackPending || msg.feedbackValue === value) return;
  const invalidate = value === -1 && msg.cacheToken;
  if (!msg.logId && !msg.feedbackTarget && !invalidate) return;
  const prevValue = msg.feedbackValue;
  msg.feedbackPending = true;
  msg.feedbackValue = value;  // optimistic
  let comment: string | undefined;
  if (value === -1 && (msg.logId || msg.feedbackTarget)) {
    const result = await ElMessageBox.prompt(t('common.ask.feedbackPrompt'), t('common.ask.feedbackTitle'), {
      confirmButtonText: t('common.ask.feedbackSubmit'),
      cancelButtonText: t('common.ask.feedbackCancel'),
      inputValidator: () => true,
    }).catch((): null => null);
    if (result === null) {
      msg.feedbackValue = prevValue;
      msg.feedbackPending = false;
      return;
    }
    comment = (result as { value?: string }).value || undefined;
  }
  let ok = false;
  if (invalidate) {
    ok = await markAnalysisUnhelpful(invalidate);
    if (ok && msg.logId) await logFeedback(msg.logId, value, comment);
  } else if (msg.logId) {
    ok = await logFeedback(msg.logId, value, comment);
  } else if (msg.feedbackTarget && factoryId.value) {
    ok = await submitIntentFeedback(factoryId.value, {
      userInput: msg.feedbackTarget.userInput,
      matchedIntentCode: msg.feedbackTarget.intentCode,
      isCorrect: value === 1,
      correctIntentCode: value === 1 ? msg.feedbackTarget.intentCode : null,
      sessionId: msg.feedbackTarget.sessionId,
      userFeedback: comment,
    });
  }
  if (!ok) {
    msg.feedbackValue = prevValue;
    ElMessage.warning(t('common.ask.feedbackFailed'));
  } else {
    ElMessage.success(value === 1 ? t('common.ask.feedbackThanks') : t('common.ask.feedbackRecorded'));
  }
  msg.feedbackPending = false;
}

// 加载状态
const isTyping = ref(false);

// SSE 降级状态
const sseWarningVisible = ref(false);
const sseRetryVisible = ref(false);
/**
 * AI 对话标准 W2 / H5: 超时和失败的文案必须明确说「没有执行任何写操作」
 * (用户在对话里发的可能是写请求, 超时 / 失败后最怕的是不知道「到底办没办」)。
 */
const sseTimeoutText = computed(() => t('common.ask.timeout'));
function withNoWriteNote(text: string): string {
  const note = t('common.ask.noWrite');
  return text.includes(note) ? text : text + t('common.ask.noWriteSuffix', { note });
}
let sseWarningTimer: ReturnType<typeof setTimeout> | null = null;
let sseRetryTimer: ReturnType<typeof setTimeout> | null = null;

function clearSseDegradationTimers() {
  if (sseWarningTimer) { clearTimeout(sseWarningTimer); sseWarningTimer = null; }
  if (sseRetryTimer) { clearTimeout(sseRetryTimer); sseRetryTimer = null; }
  sseWarningVisible.value = false;
  sseRetryVisible.value = false;
}

function handleIncompleteRetry(message: ChatMessage) {
  const request = message.analysisRequest;
  const index = chatHistory.value.findIndex(item => item.id === message.id);
  const watchdogRetry = sseRetryVisible.value && message.content === sseTimeoutText.value;
  if (!request || index < 0 || (isTyping.value && !watchdogRetry)) return;
  activeStreamController?.abort();
  clearSseDegradationTimers();
  chartInstances.get(message.id)?.dispose();
  chartInstances.delete(message.id);
  chatHistory.value[index] = {
    id: message.id,
    role: 'assistant',
    timestamp: message.timestamp,
    content: '',
    loading: true,
    sourceUploadId: message.sourceUploadId,
    historyUploadId: message.historyUploadId,
    userMessageId: message.userMessageId,
    analysisRequest: request,
    unifiedEntry: message.unifiedEntry ? {} : undefined,
  };
  isTyping.value = true;
  // An older retry can use its captured context without moving the session's latest turn backwards.
  const isLatest = !chatHistory.value.slice(index + 1).some(item => item.role === 'user');
  // 统一入口: 点选类气泡重试改回发原问题 (选项会话已用掉, 不带 intentCode); 非最新轮用新会话 id,
  // 绝不省略 (Java 流入口会把「无会话」接到本人最近活跃会话, 可能是手机上正在等回答的报工)。
  const unified = message.unifiedEntry;
  const retryRequest = !unified ? (isLatest ? request : { ...request, sessionId: undefined })
    : { ...request, sessionId: isLatest ? (unified.intentCode ? getOrCreateChatSessionId() : request.sessionId) : createChatSessionId() };
  startAnalysisStream(message.id, retryRequest, unified ? {} : undefined);
}

const incompleteMessages = {
  deadline_exceeded: 'common.ask.incomplete.deadline',
  provider_incomplete: 'common.ask.incomplete.provider',
  language_mismatch: 'common.ask.incomplete.language',
  verification_failed: 'common.ask.incomplete.verification',
  no_usable_plan: 'common.ask.incomplete.plan',
  connection_interrupted: 'common.ask.incomplete.connection',
  unknown: 'common.ask.incomplete.unknown',
} as const;

function incompleteMessage(reason: keyof typeof incompleteMessages) {
  const key = Object.hasOwn(incompleteMessages, reason) ? incompleteMessages[reason] : incompleteMessages.unknown;
  return withNoWriteNote(t(key));
}

// 图表实例缓存
const chartInstances: Map<string, echarts.ECharts> = new Map();
const renderedAskCharts = new WeakMap<echarts.ECharts, Record<string, unknown>>();
const refitChart = new WeakMap<echarts.ECharts, () => void>();

// Container ref for ResizeObserver-based chart resize
const pageRef = ref<HTMLElement>();

function resetDataSource(deduped: UploadHistoryItem[]) {
  const chosenId = deduped.length ? pickInitialDataSourceId(deduped, isRestaurantTenant.value) : null;
  defaultUploadId.value = isRestaurantTenant.value ? chosenId : null;
  selectedUploadId.value = chosenId;
}

onMounted(async () => {
  // Factory free-question mode owns its own scoped client and must not start
  // the legacy upload/template/chat pipeline behind the child view.
  if (isFactoryAnalysisMode.value) return;
  // 加载可用数据源列表，去重 + 智能默认选择
  try {
    const res = await getUploadHistory({ status: 'COMPLETED' });
    if (res.success && Array.isArray(res.data) && res.data.length > 0) {
      // 味美 11-19 (B2): 保存失败的上传不进下拉
      const deduped = deduplicateUploads(onlyCompletedUploads(res.data));
      dataSources.value = deduped;

      // #8 (2026-06-02): 默认数据源选择. 之前的逻辑会在最新非评价上传超过 1 小时时
      // "回退"到最近的评价文件 (评价下载...xlsx) → 对青花椒等餐饮租户, AI 问答默认选中
      // 评价文件 (只有评分/口碑, 无营收/时间序列), 销售/营收/趋势问题就跑错数据集.
      //
      // 修复: pickDefaultDataSource 永远优先非评价、完整的上传 (POS/销售/财务数据),
      // 仅在完全没有非评价上传时才回退评价文件; 同名文件优先完整文件 (避开 _part1/(1)
      // 等分卷). 详见 composables/useDataSourceSelect.ts.
      // 味美 11-19 (B3): 工厂默认「全部数据」(后端按问题选表), 餐饮仍按 #8 规则选默认文件。
      resetDataSource(deduped);
    }
    if (res.success && Array.isArray(res.data)) dataSourcesLoaded.value = true;
  } catch (e) {
    console.warn('加载上传列表失败:', e);
  }

  // 添加欢迎消息
  if (chatHistory.value.length === 0) {
    chatHistory.value.push({
      id: 'welcome',
      role: 'assistant',
      content: buildWelcomeMessage(),
      timestamp: new Date()
    });
  }

  // B335: 欢迎语之后、路由问题提交之前回读本会话答复 (失败静默, 不影响提问)。
  await restoreAnswerHistory();

  // R47 BUG-18 fix: 之前两段 logic (一段立即 send + 一段 nextTick+300ms)
  // 都监听 route.query.q, 导致快捷问答 button 双发. 保留 nextTick 那段 (等
  // data-source auto-select), 删掉立即 send 那段.
  // 同时支持 Apr 24 Phase 5 餐饮日常页 "AI 分析" 按钮 ?q= 跳转.
  const qFromRoute = typeof route.query.q === 'string' ? route.query.q : null;
  if (qFromRoute) {
    submitRouteQuery(qFromRoute, /* waitForDataSource */ true);
  }

  // 措施③: 加载该工厂已物化模板, 填充 "猜你想问" 推荐区 (非阻塞, 失败静默).
  loadRecommendTemplates();
});

// WS2 #6 (2026-06-02): 经营驾驶舱快捷问答 chip 跳本页时 AIQuery 已挂载 (同路由
// name 仅 query 变), Vue 复用组件 → onMounted 不再触发 → 之前点 chip "卡住不跳/
// 不出答案". 这里 watch route.query.q, 已挂载情况下也读 q 并自动提交.
//
// onMounted 与本 watch 都会读初始 q: watch 默认 (immediate:false) 不在挂载时
// 触发, 所以首次进入只由 onMounted 提交, 不会双发; 之后 q 变化才由 watch 接管.
function submitRouteQuery(q: string, waitForDataSource = false): void {
  if (isFactoryAnalysisMode.value) return;
  const text = String(q).trim();
  if (!text) return;
  inputQuery.value = text;
  if (waitForDataSource) {
    // Wait one tick so the data-source auto-select (onMounted) finishes, then send.
    nextTick(() => {
      setTimeout(() => handleSendMessage(), 300);
    });
  } else {
    // Already mounted: data source已就绪, 立即提交.
    handleSendMessage();
  }
}

watch(
  () => route.query.q,
  (q) => {
    if (isFactoryAnalysisMode.value) return;
    if (typeof q === 'string' && q.trim()) {
      submitRouteQuery(q, /* waitForDataSource */ false);
    }
  },
);

// Cleanup on unmount
onUnmounted(() => {
  if (activeStreamController) {
    activeStreamController.abort();
    activeStreamController = null;
  }
  if (scrollRafId !== null) cancelAnimationFrame(scrollRafId);
  if (chunkFlushTimer) clearTimeout(chunkFlushTimer);
  if (typewriterTimer) clearTimeout(typewriterTimer);
  clearSseDegradationTimers();
  chartInstances.forEach(chart => chart.dispose());
  chartInstances.clear();
});

// ResizeObserver-based chart resize (also handles sidebar toggle)
useChartResize(pageRef, () => {
  chartInstances.forEach(chart => {
    chart.resize();
    refitChart.get(chart)?.();
  });
});
watch(locale, () => chartInstances.forEach(chart => refitChart.get(chart)?.()));

// Active stream controller (to cancel on new message or cleanup)
let activeStreamController: AbortController | null = null;

// Cancel flag for chart retry timers after unmount
let isComponentAlive = true;
onBeforeUnmount(() => { isComponentAlive = false; });

// B335: 完成的答复与反馈变化 (去抖) 写回本会话; 卸载/关页前立即写一次。
watch(chatHistory, () => {
  clearTimeout(historyPersistTimer);
  historyPersistTimer = setTimeout(persistAnswerHistory, 400);
}, { deep: true });
// 换账号/换厂: 清掉屏上旧身份的答复, 只回读新身份自己的会话。
watch(CHAT_SESSION_KEY, () => {
  if (isFactoryAnalysisMode.value) return;
  resetAnswerHistoryTracking();
  historyIdentity = '';
  chatHistory.value = [{ id: 'welcome', role: 'assistant', content: buildWelcomeMessage(), timestamp: new Date() }];
  void restoreAnswerHistory();
});
const flushAnswerHistory = () => persistAnswerHistory();
window.addEventListener('pagehide', flushAnswerHistory);
onBeforeUnmount(() => {
  persistAnswerHistory();
  window.removeEventListener('pagehide', flushAnswerHistory);
  resetAnswerHistoryTracking();
});

// ── AI Chat Unification (2026-05-13) ──────────────────────────────────
// AIQuery.vue now primarily routes user queries to Java AIIntentService
// (337 Tools + Skill orchestration). Python chatAnalysisStream falls
// through only when Java can't help AND the user has uploaded data.
const javaIntentSessionId = ref<string | undefined>(undefined);

// ── B355-S1B: 问数据统一入口开关 (本厂 ai.upload_entry.enabled, 由 feature-config 只读下发) ──
// 只有明确读到 true 才开; 没读完 / 读失败 / 切厂切账号后重新读完之前一律 false (走旧路径, 与改前逐字一致)。
const uploadEntryOn = ref(false);
let uploadEntryLoadSeq = 0;
async function reloadUploadEntry(fid: string | null | undefined) {
    const seq = ++uploadEntryLoadSeq;
    uploadEntryOn.value = false;
    if (!fid) return;
    let enabled = false;
    try { enabled = await getUploadEntryEnabled(fid) === true && !uploadEntryBlockedForViewer(fid); } catch { enabled = false; }
    if (seq === uploadEntryLoadSeq) uploadEntryOn.value = enabled;
}
watch(
  () => [authStore.factoryId, authStore.user?.id] as const,
  ([fid]) => { void reloadUploadEntry(fid); },
  { immediate: true },
);

// ── AI 读写分离 (2026-07-23) ──────────────────────────────────────────
// 「咨询」tab → mode=READ (写意图被后端拦截); 「操作」tab → mode=OPERATE.
// 「操作」tab 仅对任意模块有写权限 ('w'/'rw') 的账号渲染; 纯只读账号维持
// 现有单栏外观 (无 tabs UI)。两个 tab 各自独立 sessionId, 避免咨询会话
// 上下文污染操作 slot-filling。
const activeAiTab = ref<'consult' | 'operate'>('consult');
const hasAnyWrite = computed(() => permissionStore.hasAnyWriteAccess());
watch([() => route.query?.operate, hasAnyWrite], ([openOperate, canWrite]) => {
  if (openOperate === '1' && canWrite) activeAiTab.value = 'operate';
}, { immediate: true });
const operateSessionId = ref('');
// 操作卡状态集合 (除 READ_MODE_WRITE_BLOCKED, 它渲染咨询 tab 拦截卡)
const OPERATION_CARD_STATUSES = new Set([
  'WRITE_CONFIRM_REQUIRED', 'PREVIEW', 'DEMO_WRITE_BLOCKED',
  'PENDING_APPROVAL', 'NO_PERMISSION', 'PERMISSION_DENIED', 'OUTCOME_UNKNOWN',
]);

function isReadBlockedMessage(message: ChatMessage): boolean {
  return String(message.operationResponse?.status || '').toUpperCase() === 'READ_MODE_WRITE_BLOCKED';
}

/** 咨询 tab 拦截卡按钮: 切到操作 tab 并自动重发原句。 */
function handleJumpToOperate(message: ChatMessage) {
  if (!hasAnyWrite.value) return;
  activeAiTab.value = 'operate';
  const q = message.origQuery || '';
  if (q) {
    inputQuery.value = q;
    handleSendMessage();
  }
}

function openOperateDraft(message: ChatMessage) {
  if (!hasAnyWrite.value) return;
  activeAiTab.value = 'operate';
  inputQuery.value = message.origQuery || '';
}

/**
 * WRITE_CONFIRM_REQUIRED (操作 tab) → 立即用 previewOnly=true 重发同一请求,
 * 拿到 PREVIEW + confirmableAction 后替换卡片内容 (TCC 预览段)。
 */
async function requestOperationPreview(
  query: string,
  assistantId: string,
  sessionId: string,
): Promise<void> {
  const factoryId = authStore.factoryId;
  if (!factoryId) return;
  const idx = () => chatHistory.value.findIndex((m) => m.id === assistantId);
  try {
    const res = await executeIntent(factoryId, query, {
      sessionId,
      mode: 'OPERATE',
      previewOnly: true,
    });
    const i = idx();
    if (i === -1) return;
    const msg = chatHistory.value[i];
    msg.degradedNotice ??= degradedNotice(res);
    const st = String(res.status || '').toUpperCase();
    if (st === 'PREVIEW' || OPERATION_CARD_STATUSES.has(st)) {
      msg.operationResponse = res;
    } else {
      msg.operationResponse = undefined;
      msg.content = customerSafeAnswer(res.message || res.formattedText || withNoWriteNote(t('common.ask.previewFailed')));
    }
  } catch {
    const i = idx();
    if (i === -1) return;
    const msg = chatHistory.value[i];
    msg.operationResponse = undefined;
    msg.content = withNoWriteNote(t('common.ask.previewUnavailable'));
  } finally {
    scrollToBottom();
  }
}

/** User clicks the blue "下载 Excel" button on a bot bubble. */
async function handleAttachmentDownload(message: ChatMessage) {
  const att = message.downloadAttachment;
  if (!att || att.downloading) return;
  att.downloading = true;
  try {
    const blob = await fetchCachedXlsx(att.factoryId, att.cacheKey);
    const url = URL.createObjectURL(
      new Blob([blob], {
        type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      }),
    );
    const a = document.createElement('a');
    a.href = url;
    a.download = att.filename;
    document.body.appendChild(a);  // Chrome needs anchor in DOM for `download`
    a.click();
    document.body.removeChild(a);
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    ElMessage.success(t('common.ask.downloadComplete'));
  } catch (e) {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const err = e as any;
    ElMessage.error(t('common.ask.downloadFailed', { detail: String(err?.message || err) }));
  } finally {
    att.downloading = false;
  }
}

/**
 * Primary route: Java AIIntentService.
 * Returns 'handled' when chat bubble is filled; 'fall-through' when caller
 * should continue to Python chatAnalysisStream (only when user has upload).
 */
async function tryJavaIntentChat(
  query: string,
  assistantId: string,
  sourceBound: boolean,
  automaticSource: boolean,
  pageRequest?: { action: PageAction; token: string; sessionId: string },
  chartContext?: import('@/api/smartbi/analysis').AskChartContext,
): Promise<'handled' | 'fall-through'> {
  const idx = () => chatHistory.value.findIndex((m) => m.id === assistantId);
  const factoryId = authStore.factoryId;
  if (!factoryId) {
    const msg = chatHistory.value[idx()];
    if (msg) {
      msg.content = t('common.ask.serviceUnavailable');
      msg.loading = false;
    }
    return 'handled';
  }
  try {
    // AI 读写分离: 操作 tab 用独立 session (咨询会话不得污染操作 slot-filling)。
    const isOperateTab = activeAiTab.value === 'operate' && hasAnyWrite.value;
    const analysisContinuation = false;
    const inferredOwnerActionScenario = '';
    const pendingScenario = pendingOwnerActionScenario.value;
    const ownerActionQuery = !pageRequest && shouldSendOwnerActionContext(query, analysisContinuation);
    const followupScenario = '';
    const ownerActionScenario = pendingScenario || inferredOwnerActionScenario || followupScenario || undefined;
    const ownerActionSessionForRequest = (
      pendingScenario
    ) ? (ownerActionSessionId.value || undefined) : undefined;
    const intentSessionForRequest = pageRequest?.sessionId ?? (isOperateTab
      ? (operateSessionId.value || (operateSessionId.value = createChatSessionId()))
      : (javaIntentSessionId.value || getOrCreateChatSessionId()));
    const requestContext: Record<string, unknown> = {};
    // 只有上一轮真的渲染出图才带给统一入口; 否则每个只读问题都会多一次阻塞的图表判断。
    if (chartContext?.chart && !pageRequest && !isOperateTab) {
      requestContext.askChartContext = { ...chartContext, session_id: intentSessionForRequest };
    }
    if (analysisContinuation) {
    }
    if (ownerActionQuery) {
      Object.assign(requestContext, {
        ownerActionSessionId: ownerActionSessionForRequest,
        ownerActionScenario,
        storeName: '青花椒上海示范店',
        subSector: '中餐/川味酸菜鱼',
        period: 'this_week',
      });
    }
    const res = await executeIntent(factoryId, query, {
      sessionId: intentSessionForRequest,
      mode: !pageRequest && isOperateTab ? 'OPERATE' : 'READ',
      pageAction: pageRequest?.action,
      paginationToken: pageRequest?.token,
      context: Object.keys(requestContext).length ? requestContext : undefined,
    });

    const i = idx();
    if (i === -1) return 'handled';
    const msg = chatHistory.value[i];
    msg.degradedNotice = degradedNotice(res);
    const responseStatus = String(res.status || '').toUpperCase();
    if (responseStatus === 'PAGINATION_REFUSED' ||
        (pageRequest && responseStatus !== 'SUCCESS' && responseStatus !== 'COMPLETED')) {
      msg.content = t('common.ask.pageFailed');
      msg.loading = false;
      return 'handled';
    }

    // ── AI 读写分离 (2026-07-23): 操作类状态优先处理 ────────────────────
    // 咨询 tab 撞写意图 → 拦截卡 (前往操作页 / 只读账号提示)。
    if (responseStatus === 'READ_MODE_WRITE_BLOCKED') {
      msg.operationResponse = res;
      msg.origQuery = query;
      msg.content = '';
      msg.loading = false;
      return 'handled';
    }
    // 操作 tab 写确认 → 渲染过渡卡并自动 previewOnly 重发 (TCC 预览段)。
    if (responseStatus === 'WRITE_CONFIRM_REQUIRED' && isOperateTab) {
      operateSessionId.value = res.sessionId ?? intentSessionForRequest;
      msg.operationResponse = res;
      msg.content = '';
      msg.loading = false;
      void requestOperationPreview(query, assistantId, operateSessionId.value);
      return 'handled';
    }
    // A denied alternative must not consume an unbound automatic upload question.
    // A schema mismatch leaves the automatic source unresolved. Keep slot and permission prompts here.
    const unsupportedFilter = responseStatus === 'NEED_MORE_INFO' && res.resultData?.unsupportedReadFilter === true &&
      res.intentRecognized === true && res.intentCode && res.aiMode === 'READ' &&
      !res.requiredPermission && !res.permissionDenialSource && !res.writeNotAllowed && !res.kbOutcome &&
      !res.confirmableAction && !res.clarificationQuestions?.length && !res.suggestedActions?.length &&
      !pageRequest && !sourceBound && automaticSource && activeAiTab.value === 'consult';
    if (!isOperateTab && (unsupportedFilter ||
        canContinueAfterPreflight(res, { tab: activeAiTab.value, sourceBound, automaticSource }))) {
      return 'fall-through';
    }

    // 其余操作状态 → AiOperationCard (预览确认/权限不足/演示拦截/审批中)。
    // 注: 非操作 tab 的 WRITE_CONFIRM_REQUIRED (理论不出现) 保持旧的纯文本渲染。
    if (OPERATION_CARD_STATUSES.has(responseStatus) && responseStatus !== 'WRITE_CONFIRM_REQUIRED') {
      if (isOperateTab) operateSessionId.value = res.sessionId ?? intentSessionForRequest;
      msg.operationResponse = res;
      msg.content = '';
      msg.loading = false;
      return 'handled';
    }

    if (responseStatus === 'SUCCESS' || responseStatus === 'COMPLETED') {
      if (res.pagination?.token) {
        msg.pagination = { ...res.pagination, sessionId: res.sessionId ?? intentSessionForRequest };
      }
      // Two response shapes:
      //   FRESH (cache miss): res.message = clean text, res.resultData.data
      //     = {download_url, summary, ...} ← Tool's structured result
      //   CACHED:              res.message = "(缓存结果) " + JSON.stringify(...)
      //     resultData is null on cache hit; parse JSON out of message.
      let displayMessage = res.message || res.formattedText || t('common.ask.handled');
      let downloadUrl: string | undefined;
      let summary: Record<string, unknown> | undefined;

      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      let preview: any = null;

      const toolData = res.resultData?.data;
      let productData: unknown = toolData;
      // Java is now the single frontend entry. It may internally route boss-facing
      // action questions to Python owner-action sections and return their payload
      // directly as resultData.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const resultDataAny = res.resultData as any;
      const isOwnerActionResponse = resultDataAny?.source === 'restaurant_owner_action'
        || resultDataAny?.advisorSource === 'restaurant_owner_action_advisor';
      if (isOwnerActionResponse) {
        // Owner-action keeps a separate session in resultData. Preserve the
        // normal analysis session so later data questions remain contextual.
        javaIntentSessionId.value = intentSessionForRequest;
        ownerActionSessionId.value = String(resultDataAny.sessionId || ownerActionSessionId.value || '');
        currentOwnerActionScenario.value = String(resultDataAny.scenario || ownerActionScenario || currentOwnerActionScenario.value || '');
        msg.source = 'restaurant_owner_action';
        msg.templateCode = `owner_action_${resultDataAny.scenario || 'general'}`;
        msg.logId = resultDataAny.log_id ?? resultDataAny.logId ?? null;
      } else if (isOperateTab) {
        // AI 读写分离: 操作 tab 会话独立维护, 不碰咨询 session。
        operateSessionId.value = res.sessionId ?? intentSessionForRequest;
      } else {
        // Tool responses often omit the top-level session even though Python
        // persisted the turn under the request session. Do not erase it.
        javaIntentSessionId.value = res.sessionId ?? intentSessionForRequest;
      }
      if (toolData?.download_url) {
        downloadUrl = toolData.download_url;
        summary = toolData.summary as Record<string, unknown> | undefined;
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        preview = (toolData as any).preview;
      }
      // Gold-backed restaurant tools (经营驾驶舱 销售问答) emit a chartConfig with a
      // full ECharts `option` so the answer renders a visualization (bar/pie/line),
      // not just text. These tools return their map DIRECTLY as resultData (no
      // `.data` wrapper), so chartConfig is on res.resultData itself; report-style
      // tools (buildSimpleResult) put it under resultData.data. Check both.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const _toolChart = (res.resultData as any)?.chartConfig ?? (toolData as any)?.chartConfig;
      if (_toolChart?.option) {
        msg.chartConfig = _toolChart as ChartConfig;
      }
      // P2 综合分析: tools may return MULTIPLE charts under resultData.charts.
      // Two shapes: (a) gold-style {type,title,option:{…ECharts}} and (b)
      // synthesis/restaurant_ops-style {chartType,title,xAxis:{data},series}
      // with ECharts fields INLINE (no .option). Normalize (b) → renderable
      // .option here so renderChartFromConfig (+normalizeChartLayout) can draw it.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const _toolCharts = (res.resultData as any)?.charts ?? (toolData as any)?.charts;
      if (Array.isArray(_toolCharts) && _toolCharts.length) {
        const built: ChartConfig[] = [];
        for (const c of _toolCharts as any[]) {
          if (!c) continue;
          if (c.option && typeof c.option === 'object') {
            built.push(c as ChartConfig);
            continue;
          }
          if (!c.series && !c.data) continue;
          const ct = c.chartType || c.type || 'bar';
          const opt = buildJavaIntentChartOption(c);
          built.push({ type: ct, title: c.title, option: opt } as ChartConfig);
        }
        if (built.length) msg.charts = built;
      }
      // P1 (2026-06-02): conversational-depth fields. Gold tools return their
      // map DIRECTLY as resultData (no .data wrapper) — same as chartConfig.
      // Report-style tools (buildSimpleResult) put them under resultData.data.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const _rd = res.resultData as any;
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const _td = toolData as any;
      const _warning = _rd?.warning ?? _td?.warning;
      if (typeof _warning === 'string' && _warning.trim()) {
        msg.warning = _warning.trim();
      }
      const _conversationContext = _rd?.conversationContext
        ?? _td?.conversationContext
        ?? _rd?.structuredContext
        ?? _td?.structuredContext;
      if (!isOwnerActionResponse && !isOperateTab) {
      }
      const _followups = _rd?.suggestedFollowups ?? _td?.suggestedFollowups;
      if (Array.isArray(_followups) && _followups.length > 0) {
        msg.suggestedFollowups = _followups
          .filter((f: unknown) => f && typeof (f as { question?: unknown }).question === 'string')
          .map((f: { label?: string; question: string; ownerActionScenario?: string }) => ({
            label: String(f.label ?? f.question),
            question: String(f.question),
            ownerActionScenario: f.ownerActionScenario,
          }));
      }
      const _glossary = _rd?.glossary ?? _td?.glossary;
      if (_glossary && typeof _glossary === 'object' && !Array.isArray(_glossary)) {
        msg.glossary = _glossary as Record<string, string>;
      }
      const _chartGuide = _rd?.chartGuide ?? _td?.chartGuide;
      if (typeof _chartGuide === 'string' && _chartGuide.trim()) {
        msg.chartGuide = _chartGuide;
      }
      if (isOwnerActionResponse && Array.isArray(resultDataAny.followUpSuggestions)) {
        msg.suggestedFollowups = ownerActionFollowups(resultDataAny.followUpSuggestions, resultDataAny.scenario);
      }
      if (isOwnerActionResponse && Array.isArray(resultDataAny.suggestedFollowups)) {
        msg.suggestedFollowups = resultDataAny.suggestedFollowups
          .filter((f: unknown) => f && typeof (f as { question?: unknown }).question === 'string')
          .map((f: { label?: string; question: string; ownerActionScenario?: string }) => ({
            label: String(f.label ?? f.question),
            question: String(f.question),
            ownerActionScenario: f.ownerActionScenario,
          }));
      }
      if (res.intentCode && !isOwnerActionResponse) {
        msg.feedbackTarget = {
          source: 'java-intent',
          userInput: query,
          intentCode: res.intentCode,
          sessionId: res.sessionId ?? javaIntentSessionId.value,
        };
      }
      if (!downloadUrl) {
        const rawMsg = res.message || '';
        const jsonStart = rawMsg.indexOf('{');
        if (jsonStart !== -1 && rawMsg.trim().endsWith('}')) {
          try {
            const parsed = JSON.parse(rawMsg.substring(jsonStart));
            // eslint-disable-next-line @typescript-eslint/no-explicit-any
            const inner: any = parsed.data?.data ?? parsed.data ?? parsed;
            if (res.intentCode === 'PRODUCT_TYPE_QUERY' && productData == null) {
              productData = inner;
              displayMessage = t('common.ask.handled');
            }
            if (typeof inner?.download_url === 'string') downloadUrl = inner.download_url;
            if (inner?.summary && typeof inner.summary === 'object') summary = inner.summary;
            if (inner?.preview && typeof inner.preview === 'object') preview = inner.preview;
            if (inner?.chartConfig?.option) msg.chartConfig = inner.chartConfig as ChartConfig;
            // P1 (2026-06-02): cached map carries depth fields too — capture from inner.
            if (Array.isArray(inner?.suggestedFollowups)) {
              msg.suggestedFollowups = inner.suggestedFollowups
                .filter((f: { question?: unknown }) => f && typeof f.question === 'string')
                .map((f: { label?: string; question: string; ownerActionScenario?: string }) => ({
                  label: String(f.label ?? f.question), question: String(f.question),
                  ownerActionScenario: f.ownerActionScenario,
                }));
            }
            if (inner?.glossary && typeof inner.glossary === 'object') msg.glossary = inner.glossary;
            if (typeof inner?.chartGuide === 'string') msg.chartGuide = inner.chartGuide;
            const cleanMsg = parsed.data?.message ?? parsed.message;
            if (typeof cleanMsg === 'string' && cleanMsg.trim()) displayMessage = cleanMsg;
          } catch {
            // Not JSON or malformed — keep raw message
          }
        }
      }

      if (res.intentCode === 'PRODUCT_TYPE_QUERY' && !isOwnerActionResponse) {
        const products = Array.isArray(productData) ? productData
          : productData && typeof productData === 'object' && 'content' in productData
            ? productData.content : undefined;
        if (Array.isArray(products) && products.every(p => typeof p?.name === 'string')) {
          // The catalog DTO also contains internal notes and costs. Only export the public list fields.
          const name = t('common.entity_fields.name.label_4198a6b3c066');
          const code = t('common.entity_fields.code.label_c178e46fea14');
          const unit = t('common.entity_fields.unit.label_80b19d68b149');
          msg.table = {
            columns: [name, code, unit],
            data: products.map(p => ({
              [name]: p.name,
              [code]: typeof p.code === 'string' ? p.code : '',
              [unit]: typeof p.unit === 'string' ? p.unit : '',
            })),
          };
        }
      }

      // Build inline chart from preview data — stacked bar per store
      // (堂食 + 外卖 = 汇总), shown directly in the chat bubble.
      if (preview?.block1_yoy && Array.isArray(preview.block1_yoy)) {
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        const rows = preview.block1_yoy as Array<any>;
        const storeNames = rows.map((r) => String(r.store_name || `store_${r.store_id}`));
        const dineIn = rows.map((r) => Number(r.dine_in) || 0);
        const takeout = rows.map((r) => Number(r.takeout) || 0);
        msg.chartConfig = {
          type: 'bar' as const,
          title: `${summary?.date_range || ''} 收入分布`,
          option: {
            tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
            legend: { data: ['堂食', '外卖'], top: 25 },
            grid: { left: '3%', right: '4%', bottom: '8%', containLabel: true, top: 60 },
            xAxis: {
              type: 'category',
              data: storeNames,
              axisLabel: { rotate: 20, fontSize: 11, interval: 0 },
            },
            yAxis: {
              type: 'value',
              name: '元',
              axisLabel: {
                // eslint-disable-next-line @typescript-eslint/no-explicit-any
                formatter: (v: any) => (v >= 10000 ? (v / 10000).toFixed(1) + 'w' : String(v)),
              },
            },
            series: [
              {
                name: '堂食',
                type: 'bar',
                stack: 'revenue',
                data: dineIn,
                itemStyle: { color: '#5470c6' },
              },
              {
                name: '外卖',
                type: 'bar',
                stack: 'revenue',
                data: takeout,
                itemStyle: { color: '#91cc75' },
              },
            ],
          } as Record<string, unknown>,
        };
      }

      if (typeof downloadUrl === 'string' && downloadUrl.length > 0) {
        const cacheKeyMatch = downloadUrl.match(/\/download\/(.+)$/);
        if (cacheKeyMatch) {
          const dateRange = String(summary?.date_range || 'report')
            .replace(' - ', '_').replace(/\s+/g, '');
          msg.downloadAttachment = {
            cacheKey: cacheKeyMatch[1],
            filename: `收入管理报表_${dateRange}.xlsx`,
            factoryId,
          };
        }
      }
      msg.content = customerSafeAnswer(displayMessage);
      msg.loading = false;
      // After Vue renders the chart container (v-if message.chartConfig),
      // mount the ECharts instance.
      if (msg.chartConfig) {
        const cfg = msg.chartConfig;
        nextTick(() => renderChartFromConfig(assistantId, cfg));
      }
      // P2: render the multi-chart stack (each into its own container id).
      if (msg.charts && msg.charts.length) {
        const cs = msg.charts;
        nextTick(() => cs.forEach((c, i) => renderChartFromConfig(`${assistantId}__${i}`, c)));
      }
      return 'handled';
    }

    // B230 (e0b83e23be): a choice among several business reports is still unresolved. In
    // automatic READ mode on 全部数据 let the existing tenant-scoped upload selector consider
    // the question. Narrow on purpose: any refusal, write, permission or knowledge-base signal,
    // a bound source, the operate tab or fewer than two report choices keeps the clarification.
    if (responseStatus === 'NEED_CLARIFICATION' && res.intentRecognized === false && !res.intentCode &&
        !sourceBound && !isOperateTab && activeAiTab.value === 'consult' &&
        selectedUploadId.value === ALL_DATA_SOURCE_ID && dataSources.value.length > 0 &&
        res.aiMode !== 'WRITE' && !res.writeNotAllowed && !res.requiredPermission && !res.kbOutcome &&
        (res.suggestedActions?.filter(a => a?.actionCode === 'SELECT_INTENT').length ?? 0) >= 2) {
      return 'fall-through';
    }

    if (responseStatus === 'NEED_MORE_INFO' || responseStatus === 'NEED_CLARIFICATION' ||
        responseStatus === 'CONVERSATION_CONTINUE') {
      // Clarifications are first-class conversational responses too. In
      // particular, the restaurant time-range question carries clickable
      // options and may already have trusted entity/metric slots. Do not drop
      // that metadata merely because the status is not SUCCESS yet.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const clarificationData = res.resultData as any;
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const clarificationToolData = clarificationData?.data as any;
      const clarificationContext = clarificationData?.conversationContext
        ?? clarificationToolData?.conversationContext
        ?? clarificationData?.structuredContext
        ?? clarificationToolData?.structuredContext;
      if (!isOperateTab) {
      }
      const clarificationFollowups = clarificationData?.suggestedFollowups
        ?? clarificationToolData?.suggestedFollowups;
      if (Array.isArray(clarificationFollowups) && clarificationFollowups.length > 0) {
        msg.suggestedFollowups = clarificationFollowups
          .filter((f: unknown) => f && typeof (f as { question?: unknown }).question === 'string')
          .map((f: { label?: string; question: string; ownerActionScenario?: string }) => ({
            label: String(f.label ?? f.question),
            question: String(f.question),
            ownerActionScenario: f.ownerActionScenario,
          }));
      }
      if (responseStatus === 'NEED_CLARIFICATION' && Array.isArray(res.suggestedActions)) {
        const picks = res.suggestedActions
          .filter((a) => a?.actionCode === 'SELECT_INTENT' && typeof a.actionName === 'string' && a.actionName.trim())
          .map((a) => String(a.actionName).trim())
          .slice(0, 8);
        if (picks.length > 0) msg.clarifyActions = picks;
      }
      const reply = customerSafeAnswer(res.message || res.formattedText || t('common.ask.moreDetails'));
      msg.content = responseStatus === 'NEED_CLARIFICATION' && !sourceBound && res.kbOutcome !== 'cannot_confirm'
        ? `${reply}\n\n${t('common.ask.rephrase')}`
        : reply;
      msg.loading = false;
      return 'handled';
    }

    if (
      responseStatus === 'WRITE_CONFIRM_REQUIRED' ||
      responseStatus === 'TOOL_DISABLED' ||
      responseStatus === 'PERMISSION_DENIED' ||
      responseStatus === 'FAILED' ||
      responseStatus === 'ERROR'
    ) {
      const failedText = customerSafeAnswer(res.message || res.formattedText || t('common.ask.analysisFailed'));
      // W2 / H5: 失败 / 拒绝类状态的文案说明没有执行任何写操作 (WRITE_CONFIRM_REQUIRED 只是「需要确认」, 不是失败)
      msg.content = responseStatus === 'WRITE_CONFIRM_REQUIRED' ? failedText : withNoWriteNote(failedText);
      msg.loading = false;
      return 'handled';
    }

    // A recognized Java response must never be reinterpreted by the Python
    // upload-analysis fallback. Unknown future statuses are still rendered
    // safely, while only a genuine no-match may fall through.
    if (!canContinueAfterMiss(res)) {
      msg.content = customerSafeAnswer(res.message || res.formattedText || t('common.ask.analysisFailed'));
      msg.loading = false;
      return 'handled';
    }

    // Java didn't recognize intent — fall to Python if uploaded data present.
    const hasDataSource =
      currentData.value.length > 0 ||
      hasUploadScope.value;
    if (isOperateTab || !hasDataSource) {
      msg.content = customerSafeAnswer(
        res.message || res.formattedText || t('common.ask.unrecognized'),
      );
      msg.loading = false;
      return 'handled';
    }
    return 'fall-through';
  } catch {
    const msg = chatHistory.value[idx()];
    if (msg) {
      msg.content = pageRequest ? t('common.ask.pageFailed') : t('common.ask.serviceUnavailable');
      msg.loading = false;
    }
    return 'handled';
  }
}

// P1 (2026-06-02): local meta-question resolver. Answers "这个字段什么意思" /
// "这张图说明什么" from the LAST assistant answer's glossary/chartGuide with
// ZERO LLM/API calls. Falls through (returns false) when it can't answer
// locally, so the normal pipeline runs instead.
const META_FIELD_PATTERNS = [/(.+?)\s*(是什么意思|什么意思|是啥|是什么|怎么算|怎么理解|指的是什么)/];
const META_CHART_PATTERNS = [/(这张图|这个图|图表|图)(说明|表示|代表|怎么看|看什么|什么意思)/];

function lastAssistantAnswer(): ChatMessage | undefined {
  for (let i = chatHistory.value.length - 1; i >= 0; i--) {
    const m = chatHistory.value[i];
    if (m.role === 'assistant' && !m.loading && !m.streaming) return m;
  }
  return undefined;
}

/** renderedAskCharts 存的是 Record<string, unknown>; 坐标轴先收窄成对象再读 name/data。 */
function isAxisOption(value: unknown): value is { name?: unknown; type?: unknown; data?: unknown } {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function precedingChartContext(uploadId: number | null, sessionId: string, automaticSource: boolean) {
  const previous = lastAssistantAnswer();
  if (!previous || previous.id === 'welcome' || (previous.sourceUploadId ?? null) !== uploadId) return undefined;
  // 「全部数据」有上传表时, 上一轮可能是自动选表 (Python, 带 analysisRequest) 或 Java 直接答 (无 analysisRequest);
  // 两种的图都算上一张图。非自动来源时, 自动选表那轮的图不跨过来。
  const previousAutomatic = Boolean(previous.analysisRequest?.autoSelectUpload);
  const answeredWithoutAnalysisStream = !previous.analysisRequest;
  if (previousAutomatic !== automaticSource && !(automaticSource && answeredWithoutAnalysisStream)) return undefined;
  const config = previous.chartConfig;
  const context: import('@/api/smartbi/analysis').AskChartContext = {
    session_id: sessionId, upload_id: previous.autoSourceUploadId ?? uploadId,
  };
  const instance = chartInstances.get(previous.id);
  const option = instance && renderedAskCharts.get(instance);
  if (!option || !config || answerTable(previous.blocks)) return context;
  const dimensionAxis = [option.xAxis, option.yAxis].flat().filter(isAxisOption).find(axis =>
    Array.isArray(axis.data) && axis.data.length > 0);
  const categories = extractChartLabels(option, config.type).filter(Boolean).slice(0, 50)
    .map(label => label.slice(0, 120));
  const dimension = dimensionAxis ? String(dimensionAxis.name ?? '').slice(0, 120) : '';
  if (categories.length) {
    context.chart = {
      dimension,
      categories,
      series: normalizeSeriesData(option, config.type).slice(0, 12).map(series => ({
        name: (series.name ?? '').slice(0, 120),
        values: series.data.slice(0, categories.length).map(point => {
          const value = point && typeof point === 'object' && 'value' in point ? point.value : point;
          return typeof value === 'number' && Number.isFinite(value) ? value : null;
        }),
      })),
    };
  }
  return context;
}

// ── B473: 统一入口「等待用户选择 / 补参」只有这一份状态 ──────────────────────────
// 服务端先问 (NEED_CLARIFICATION) 或缺参追问 (NEED_MORE_INFO / CONVERSATION_CONTINUE) 时记下:
// 选项会话 id、那一轮的表、原话、页签。按钮点选与打字回复都只经 consumePendingTurn 消费;
// 任何一项与当前 (开关 / 选表 / 页签 / 那条气泡) 不一致 => 作废并明确告诉用户, 绝不改投别的表或旧路径。
// 开关关时从不写入 (只在统一入口的等待终态里写), 所以关时行为与 main 一致。
interface PendingTurn {
  sessionId: string;
  uploadId: number;
  origQuery: string;
  tab: 'consult' | 'operate';
  contextVersion: number;
  kind: 'choice' | 'more_info';
  /** 那条先问气泡: 按钮只能点这一条上的。 */
  messageId: string;
}
const pendingTurn = ref<PendingTurn | null>(null);
// A round trip to the same source/tab must not revive a choice, even while its response is in flight.
let contextVersion = 0;
watch([selectedUploadId, activeAiTab], () => { contextVersion++; }, { flush: 'sync' });

type PendingReply =
  | { via: 'button'; messageId: string; index: number }
  | { via: 'text' };
type PendingResolution =
  | { ok: true; sessionId: string; origQuery: string; intentCode?: string; context?: Record<string, unknown> }
  | { ok: false };

/** 当前这一刻能不能走统一入口 (与 sendMessage 的判定同一处)。 */
function unifiedEligibleNow(uploadId: number | null, explicitlySelected: boolean): boolean {
  return uploadEntryOn.value && explicitlySelected && uploadId !== null && uploadId > 0
    && !(activeAiTab.value === 'operate' && hasAnyWrite.value);
}

/**
 * 唯一的消费函数。返回 null = 没有在等的选择 (打字走普通提问)。
 * 消费即清: 不论成败, pendingTurn 置空、那条气泡的按钮收起 (选项会话只能用一次)。
 */
function consumePendingTurn(reply: PendingReply): PendingResolution | null {
  const pending = pendingTurn.value;
  if (!pending) return reply.via === 'button' ? { ok: false } : null;
  pendingTurn.value = null;
  const bubble = chatHistory.value.find((m) => m.id === pending.messageId);
  const choice = reply.via === 'button' ? bubble?.clarifyChoices?.[reply.index] : undefined;
  const candidates = (bubble?.clarifyChoices ?? []).map((c) => c.intentCode);
  if (bubble) { bubble.clarifyActions = undefined; bubble.clarifyChoices = undefined; }
  const valid = unifiedEligibleNow(effectiveUploadId.value, hasExplicitUpload.value)
    && pending.uploadId === effectiveUploadId.value
    && pending.contextVersion === contextVersion
    && pending.tab === activeAiTab.value
    && (reply.via === 'text' || (reply.messageId === pending.messageId && !!choice));
  if (!valid) return { ok: false };
  if (reply.via === 'text' || !choice) return { ok: true, sessionId: pending.sessionId, origQuery: pending.origQuery };
  return {
    ok: true,
    sessionId: pending.sessionId,
    origQuery: pending.origQuery,
    intentCode: choice.intentCode,
    context: { ...choice.params, clarificationSelection: true, clarificationCandidates: candidates },
  };
}

/** 上一轮的选择已失效: 用户的话照显, 回一句固定文案, 不发任何请求。 */
function showPendingExpired(userText: string) {
  chatHistory.value.push({
    id: `u-${Date.now()}`, role: 'user', content: userText, timestamp: new Date(),
    sourceUploadId: effectiveUploadId.value,
  }, {
    id: `a-${Date.now()}`, role: 'assistant', content: t('common.ask.choiceExpired'), timestamp: new Date(),
    sourceUploadId: effectiveUploadId.value,
  });
  scrollToBottom(true);
}

function tryLocalMetaAnswer(query: string): boolean {
  const prev = lastAssistantAnswer();
  if (!prev) return false;
  const q = query.trim();

  // (a) "这张图说明什么 / 怎么看这张图" → chartGuide
  if (META_CHART_PATTERNS.some((re) => re.test(q)) && prev.chartGuide) {
    pushLocalAssistant(t('common.ask.previousChart', { detail: prev.chartGuide }));
    return true;
  }

  // (b) "X 什么意思" → glossary[X] (substring match, longest term wins)
  if (prev.glossary && Object.keys(prev.glossary).length > 0) {
    for (const pat of META_FIELD_PATTERNS) {
      const m = q.match(pat);
      if (m && m[1]) {
        const asked = m[1].trim();
        const terms = Object.keys(prev.glossary).sort((a, b) => b.length - a.length);
        const hit = terms.find((t) => asked.includes(t) || t.includes(asked));
        if (hit) {
          pushLocalAssistant(`「${hit}」：${prev.glossary[hit]}`);
          return true;
        }
      }
    }
    // (c) bare term lookup: query itself IS a glossary term (e.g. user types "差评率")
    const direct = Object.keys(prev.glossary).find((t) => t === q);
    if (direct) {
      pushLocalAssistant(`「${direct}」：${prev.glossary[direct]}`);
      return true;
    }
  }
  return false;
}

// Render a synthetic assistant bubble without any backend call.
function pushLocalAssistant(content: string) {
  // Echo the user's question first (mirror handleSendMessage's user-echo).
  chatHistory.value.push({
    id: `u-${Date.now()}`, role: 'user', content: inputQuery.value.trim(), timestamp: new Date(),
  });
  chatHistory.value.push({
    id: `a-${Date.now()}`, role: 'assistant', content, timestamp: new Date(),
  });
  inputQuery.value = '';
  nextTick(() => scrollToBottom());
}

// 发送消息
function sendBlockFollowUp(item: FollowUp, message: ChatMessage) {
  if (isTyping.value) return;
  const uploadId = message.autoSourceUploadId ?? message.sourceUploadId;
  if (uploadId && uploadId !== effectiveUploadId.value) {
    defaultUploadId.value = null;
    selectedUploadId.value = uploadId;
  }
  inputQuery.value = item.question;
  void sendMessage(item.label);
}

function availableUploadChoices(message: ChatMessage): UploadHistoryItem[] {
  if (activeAiTab.value !== 'consult' || selectedUploadId.value !== ALL_DATA_SOURCE_ID || message !== lastAssistantAnswer()) return [];
  return [...new Set(message.uploadChoices)].flatMap(id => {
    const source = dataSources.value.find(item => item.id === id);
    return source ? [source] : [];
  });
}

function chooseUploadAndAsk(message: ChatMessage, uploadId: number) {
  if (isTyping.value || !message.origQuery || !availableUploadChoices(message).some(item => item.id === uploadId)) return;
  sourcePickerValue.value = uploadId;
  inputQuery.value = message.origQuery;
  void sendMessage();
}

function handleSendMessage() {
  return sendMessage();
}

function canPageMessage(message: ChatMessage): boolean {
  const session = activeAiTab.value === 'operate' ? operateSessionId.value : javaIntentSessionId.value;
  return !hasExplicitUpload.value && !!message.pagination && message.pagination.sessionId === session && message === lastAssistantAnswer();
}

function sendPage(message: ChatMessage, action: PageAction) {
  if (isTyping.value || !authStore.factoryId || !message.pagination || !canPageMessage(message)) return;
  const label = t(action === 'NEXT' ? 'common.ask.nextPage' : 'common.ask.previousPage');
  void sendMessage(label, undefined, { action, token: message.pagination.token, sessionId: message.pagination.sessionId });
}

async function sendMessage(
  displayLabel?: string,
  templateCode?: string,
  pageRequest?: { action: PageAction; token: string; sessionId: string },
  unifiedChoice?: { intentCode: string; sessionId?: string; context?: Record<string, unknown> },
) {
  const query = pageRequest ? displayLabel : inputQuery.value.trim();
  if (!query) return;
  const uploadId = effectiveUploadId.value;
  const explicitlySelected = hasExplicitUpload.value;
  const defaultSelected = uploadId !== null && uploadId === defaultUploadId.value;
  const automaticSource = selectedUploadId.value === ALL_DATA_SOURCE_ID && dataSources.value.length > 0;
  const chartContext = !pageRequest && !templateCode && activeAiTab.value === 'consult'
    ? precedingChartContext(uploadId, getOrCreateChatSessionId(), automaticSource) : undefined;
  // B473: 统一入口 (开关开 + 显式选具体表 + 非操作页写账号)。开关关 (或没读到) 时恒为 false, 其余与改前逐字相同。
  const unified = !pageRequest && !templateCode && unifiedEligibleNow(uploadId, explicitlySelected);
  // 按钮点选已在 onClarifyClick 经 consumePendingTurn 验过; 到这里仍不满足 = 终态失效, 不落旧路径。
  if (unifiedChoice && !unified) {
    if (!pageRequest) inputQuery.value = '';
    showPendingExpired(displayLabel ?? query);
    return;
  }
  // 有在等的选择 / 补参: 打字回复只经同一个消费函数; 不一致 = 失效并告诉用户, 不发请求。
  let entrySessionId: string | undefined = unifiedChoice?.sessionId;
  if (!unifiedChoice) {
    const pending = pageRequest || templateCode ? null : consumePendingTurn({ via: 'text' });
    if (pageRequest || templateCode) pendingTurn.value = null;
    if (pending && !pending.ok) {
      inputQuery.value = '';
      showPendingExpired(query);
      return;
    }
    if (pending?.ok) entrySessionId = pending.sessionId;
  }
  // P1: try local glossary/chartGuide answer first (0 LLM).
  if (!explicitlySelected && !pageRequest && !templateCode && tryLocalMetaAnswer(query)) return;

  // Cancel any in-flight stream
  if (activeStreamController) {
    activeStreamController.abort();
    activeStreamController = null;
  }

  // 添加用户消息
  const userMessage: ChatMessage = {
    id: `user-${Date.now()}`,
    role: 'user',
    content: displayLabel ?? query,
    query: displayLabel ? query : undefined,
    timestamp: new Date(),
    sourceUploadId: effectiveUploadId.value,
    historyUploadId: explicitlySelected ? uploadId ?? undefined : undefined,
  };
  chatHistory.value.push(userMessage);

  // 清空输入
  if (!pageRequest) inputQuery.value = '';

  // 添加助手加载消息
  const assistantId = `assistant-${Date.now()}`;
  const loadingMessage: ChatMessage = {
    id: assistantId,
    role: 'assistant',
    content: '',
    timestamp: new Date(),
    loading: true,
    sourceUploadId: effectiveUploadId.value,
    historyUploadId: explicitlySelected ? uploadId ?? undefined : undefined,
    userMessageId: userMessage.id,
  };
  chatHistory.value.push(loadingMessage);

  // 滚动到底部 (force: user just sent message)
  scrollToBottom(true);

  isTyping.value = true;

  // An unbound factory turn goes through the same business decision as the panel.
  // 「全部数据」不算绑定来源: 先走业务决策 (READ), Java 放弃后才由后端自动选表 (ASK-ROOT-1126 #2268)。
  const sourceBound = explicitlySelected || defaultSelected
    || (selectedUploadId.value === null && currentData.value.length > 0);
  const sourceRoute = chooseAiQueryRoute({ tab: activeAiTab.value, hasAnyWrite: hasAnyWrite.value, sourceBound });
  const intentResult = !pageRequest && (templateCode || explicitlySelected || sourceRoute === 'upload-analysis')
    ? undefined : await tryJavaIntentChat(query, assistantId, sourceBound, automaticSource, pageRequest, chartContext);
  if (intentResult === 'handled') {
    pendingOwnerActionScenario.value = '';
    isTyping.value = false;
    scrollToBottom();
    return;
  }
  pendingOwnerActionScenario.value = '';

  // Pass the last 20 Q+A pairs as bounded conversation history so
  // backend LLM can resolve pronominal/temporal references ("这个月"/"它"/
  // "那家") from previous turns. Exclude the welcome message, loading
  // placeholder, and the current user message just pushed above.
  const historyForContext = historyForSource(
    chatHistory.value,
    uploadId,
    ['welcome', assistantId, userMessage.id],
    undefined,
    explicitlySelected,
  );

  // B355-S1B: 统一入口走 Java 流 (contractVersion + uploadId + sourceScope); 操作页 (有写权限) 的问题仍走旧路径:
  // 统一入口恒为只读模式, 操作页的写类问题会被拦成「请切换到操作页」而死循环。
  // entrySessionId 只来自 pendingTurn (点选 / 打字回复), 用完回到聊天会话。

  const autoSelectUpload = intentResult === 'fall-through' && automaticSource && !templateCode && !pageRequest;
  const requestParams = {
    query,
    templateCode,
    data: !autoSelectUpload && currentData.value.length > 0 ? currentData.value : undefined,
    fields: !autoSelectUpload && currentFields.value.length > 0 ? currentFields.value : undefined,
    table_type: autoSelectUpload ? undefined : currentTableType.value || undefined,
    uploadId: !autoSelectUpload && uploadId !== null ? String(uploadId) : undefined,
    uploadExplicitlySelected: !autoSelectUpload && uploadId !== null ? explicitlySelected : undefined,
    sourceScope: defaultSelected ? 'default_upload' as const : undefined,
    chartContext,
    // 自动选表需要租户数据读取 (后端否则 422); 其余未绑定来源的放弃轮不读租户数据。
    ...(intentResult === 'fall-through' && !sourceBound && !autoSelectUpload ? { allowTenantDataFallback: false } : {}),
    ...(autoSelectUpload ? { autoSelectUpload: true } : {}),
    history: historyForContext.length > 0 ? historyForContext : undefined,
    sessionId: entrySessionId ?? getOrCreateChatSessionId(),
    turnId: createChatSessionId(),
  };
  startAnalysisStream(assistantId, requestParams, unified
    ? { intentCode: unifiedChoice?.intentCode, context: unifiedChoice?.context } : undefined);
}

function startAnalysisStream(
  assistantId: string,
  requestParams: NonNullable<ChatMessage['analysisRequest']>,
  unifiedEntry?: UnifiedEntryOptions,
) {
  const { query } = requestParams;
  // Helper to find the assistant message
  const getMessageIndex = () => chatHistory.value.findIndex(m => m.id === assistantId);
  const assistant = chatHistory.value[getMessageIndex()];
  if (!assistant) return;
  assistant.analysisRequest = requestParams;
  assistant.unifiedEntry = unifiedEntry;
  // 发出这一轮时的页签 (等待选择的 pendingTurn 记它, 不记回复到达时的页签)
  const turnTab = activeAiTab.value;
  const turnContextVersion = contextVersion;

  // SSE degradation watchdog: 30s warning + 60s retry button (backend status 心跳会 reset)
  // 200K 行冷缓存聚合实测 35s — 30s 有 brief "网络不稳定" 警告是可接受的,60s 才 retry 兜底
  let firstChunkReceived = false;
  let partialAnswer = '';

  const startSseWatchdog = () => {
    clearSseDegradationTimers();
    // 30s: 显示 inline 警告 (每次 backend status 心跳都会 reset 此 timer)
    sseWarningTimer = setTimeout(() => {
      if (!firstChunkReceived) {
        sseWarningVisible.value = true;
        const idx = getMessageIndex();
        if (idx !== -1) {
          const msg = chatHistory.value[idx];
          msg.content = t('common.ask.reconnecting');
          msg.loading = true;
        }
        scrollToBottom();
      }
    }, 30000);
    // 60s: 显示 retry 按钮 (200K 行首次冷缓存 + LLM TTFT 最坏情况;缓存命中只需 12-15s)
    sseRetryTimer = setTimeout(() => {
      if (!firstChunkReceived) {
        sseRetryVisible.value = true;
        const idx = getMessageIndex();
        if (idx !== -1) {
          const msg = chatHistory.value[idx];
          msg.content = sseTimeoutText.value;
          msg.loading = false;
        }
        scrollToBottom();
      }
    }, 60000);
  };
  const clearSseWatchdog = clearSseDegradationTimers;
  const streamedChartKeys = new Set<string>();

  function appendAnalysisCharts(charts: ChartConfig[]) {
    const message = chatHistory.value[getMessageIndex()];
    if (!message || answerTable(message.blocks)) return;
    const added: Array<{ id: string; chart: ChartConfig }> = [];
    for (const chart of charts) {
      if (!firstUsableAnalysisChart([chart])) continue;
      const key = JSON.stringify(chart);
      if (streamedChartKeys.has(key)) continue;
      streamedChartKeys.add(key);
      if (!message.chartConfig) {
        message.chartConfig = chart;
        added.push({ id: assistantId, chart });
      } else {
        message.charts ??= [];
        const index = message.charts.push(chart) - 1;
        added.push({ id: `${assistantId}__${index}`, chart });
      }
    }
    void nextTick(() => {
      if (chatHistory.value[getMessageIndex()] !== message || answerTable(message.blocks)) return;
      for (const { id, chart } of added) renderChartFromConfig(id, chart);
    });
  }

  // Try streaming first, fall back to non-streaming
  const callbacks: Parameters<typeof chatAnalysisStream>[1] = {
    onStatus(status: string) {
      if (firstChunkReceived) return;
      const idx = getMessageIndex();
      if (idx !== -1) {
        const msg = chatHistory.value[idx];
        msg.content = status;
        msg.loading = true;
      }
      scrollToBottom();
      // 每次 status 都 reset watchdog — 连续心跳 = 后端还活着,只要 30s 内有新 status 或第一个 chunk 就不超时
      if (!firstChunkReceived) startSseWatchdog();
    },

    onChunk(text: string) {
      partialAnswer += text;
      // First chunk arrived — cancel watchdog and clear degradation UI
      if (!firstChunkReceived) {
        firstChunkReceived = true;
        clearSseWatchdog();
        sseWarningVisible.value = false;
        sseRetryVisible.value = false;
        const message = chatHistory.value[getMessageIndex()];
        if (message) {
          message.content = text;
          message.loading = false;
          message.streaming = true;
          scrollToBottom();
          return;
        }
      }
      // Buffer chunks for 16ms before flushing to reduce Vue reactivity triggers
      chunkTargetId = assistantId;
      chunkTargetIdx = -1; // invalidate cache so resolveTargetIdx re-lookups
      chunkBuffer += text;
      if (!chunkFlushTimer) {
        chunkFlushTimer = setTimeout(flushChunkBuffer, 16);
      }
    },

    onDataSource(info: { uploadId: number; label: string; autoSelected?: boolean }) {
      const idx = getMessageIndex();
      if (idx !== -1 && info?.autoSelected && info.label) {
        chatHistory.value[idx].autoSourceLabel = info.label;
        chatHistory.value[idx].autoSourceUploadId = info.uploadId;
      }
    },

    onCharts(charts: ChartConfig[]) {
      if (chunkFlushTimer) { clearTimeout(chunkFlushTimer); chunkFlushTimer = null; }
      flushChunkBuffer();
      flushTypewriterImmediate();
      appendAnalysisCharts(charts);
    },

    async onDone(result: AnalysisResult) {
      clearSseWatchdog();
      // Flush any remaining buffered chunks + typewriter queue
      if (chunkFlushTimer) { clearTimeout(chunkFlushTimer); chunkFlushTimer = null; }
      flushChunkBuffer();
      flushTypewriterImmediate();

      const idx = getMessageIndex();
      if (idx !== -1) {
        const msg = chatHistory.value[idx];
        if (result.uploadId && !msg.autoSourceLabel) {
          msg.autoSourceLabel = dataSources.value.find(source => source.id === result.uploadId)?.fileName;
        }
        // done carries the full answer, including any corrections made after streaming.
        const answerCorrected = (result as { answer_corrected?: boolean }).answer_corrected === true;
        const finalContent = result.answer || (!msg.loading && msg.content) || t('common.ask.analysisComplete');

        msg.blocks = result.success && !result.answer_replaced && !answerCorrected
          ? parseAnswerBlocks(result.blocks) : undefined;
        const structuredTable = answerTable(msg.blocks);

        msg.content = result.incompleteReason === 'language_mismatch' ? '' : customerSafeAnswer(finalContent);
        if (structuredTable) {
          let chartIndex = 0;
          msg.blockCharts = msg.blocks?.items.map((block, index) => {
            if (block.type !== 'table') return undefined;
            const chart = result.charts?.[chartIndex++];
            const averageColumn = block.columns[1];
            if (chart?.title && isGroupedDailyAverageTitle(chart.title) && averageColumn?.unit && msg.blocks) {
              const columns = [...block.columns];
              columns[1] = { ...averageColumn, displayHeading: t('common.ask.answer.dailyAverageWithUnit', { unit: averageColumn.unit }) };
              msg.blocks.items[index] = { ...block, columns };
            }
            return block.rowCount > 1 ? chartForAnswerTable(chart && firstUsableAnalysisChart([chart]), block) : undefined;
          });
          chartInstances.get(msg.id)?.dispose();
          chartInstances.delete(msg.id);
          msg.chartConfig = undefined;
          msg.charts?.forEach((_, index) => {
            const id = `${msg.id}__${index}`;
            chartInstances.get(id)?.dispose();
            chartInstances.delete(id);
          });
          msg.charts = undefined;
        } else if (result.success) {
          appendAnalysisCharts(result.charts ?? []);
        }
        msg.insights = result.insights;
        msg.table = result.table as ChatMessage['table'];
        msg.source = result.source;
        msg.templateCode = result.template_code;
        msg.logId = result.log_id ?? null;
        msg.cacheToken = result.cacheToken;
        msg.warning = (result as { warning?: string | null }).warning ?? null;
        msg.incompleteReason = result.incompleteReason ?? (result.incomplete === true ? 'unknown' : undefined);
        if (requestParams.autoSelectUpload && result.incompleteReason === 'choose_upload') {
          msg.uploadChoices = result.uploadChoices;
        }
        msg.incompleteAnswer = !result.success || !!msg.incompleteReason;
        msg.origQuery = query;
        msg.loading = false;
        msg.streaming = false;

        // Render chart if not already rendered via onCharts
        if (structuredTable) {
          await Promise.all(msg.blocks?.items.map((block, index) => block.type === 'table' && tableChartView(block, msg.blockCharts?.[index]) !== 'table'
            ? setBlockChart(msg, index, true) : undefined) ?? []);
        }
      }

      isTyping.value = false;
      activeStreamController = null;
      scrollToBottom();
    },

    onInterrupted() {
      clearSseWatchdog();
      if (chunkFlushTimer) { clearTimeout(chunkFlushTimer); chunkFlushTimer = null; }
      flushChunkBuffer();
      flushTypewriterImmediate();
      const msg = chatHistory.value[getMessageIndex()];
      if (msg) {
        msg.content = customerSafeAnswer(partialAnswer);
        msg.loading = false;
        msg.streaming = false;
        msg.incompleteAnswer = true;
        msg.incompleteReason = 'connection_interrupted';
        msg.origQuery = query;
      }
      isTyping.value = false;
      activeStreamController = null;
      scrollToBottom();
    },

    async onError(error: string) {
      if (partialAnswer) {
        callbacks.onInterrupted?.();
        return;
      }
      clearSseWatchdog();
      // Clear chunk buffer + typewriter on error
      if (chunkFlushTimer) { clearTimeout(chunkFlushTimer); chunkFlushTimer = null; }
      chunkBuffer = '';
      if (typewriterTimer) { clearTimeout(typewriterTimer); typewriterTimer = null; }
      typewriterQueue = '';
      console.error('AI 流式查询失败:', error);

      // Convert to user-friendly message
      let friendlyMessage = t('common.ask.queryError');
      if (error.includes('422') || error.includes('Unprocessable')) {
        friendlyMessage = t('common.ask.sourceRequired');
      } else if (error.includes('500') || error.includes('Internal Server')) {
        friendlyMessage = t('common.ask.serviceUnavailable');
      } else if (error.includes('timeout') || error.includes('503') || error.includes('504')) {
        friendlyMessage = t('common.ask.aiServiceUnavailable');
      } else if (error.includes('fetch') || error.includes('network') || error.includes('ERR_CONNECTION')) {
        friendlyMessage = t('common.ask.networkError');
      } else if (error && error.length < 100) {
        friendlyMessage = error;
      }
      // W2 / H5: 失败文案一律说明没有执行任何写操作
      friendlyMessage = withNoWriteNote(friendlyMessage);

      // Fall back to non-streaming
      try {
        const response = await chatAnalysis(requestParams);
        const idx = getMessageIndex();
        if (idx !== -1) {
          if (response.success) {
            const chart = firstUsableAnalysisChart(response.charts);
            chatHistory.value[idx] = {
              id: assistantId,
              role: 'assistant',
              content: response.answer || t('common.ask.analysisComplete'),
              timestamp: new Date(),
              chartConfig: chart,
              insights: response.insights,
              table: response.table as ChatMessage['table'],
              loading: false,
              sourceUploadId: requestParams.uploadId ? Number(requestParams.uploadId) : null,
              historyUploadId: chatHistory.value[idx].historyUploadId,
              userMessageId: chatHistory.value[idx].userMessageId,
            };
            await nextTick();
            if (chart) {
              renderChartFromConfig(assistantId, chart);
            }
          } else {
            chatHistory.value[idx] = {
              id: assistantId,
              role: 'assistant',
              content: friendlyMessage,
              timestamp: new Date(),
              loading: false
            };
          }
        }
      } catch {
        const idx = getMessageIndex();
        if (idx !== -1) {
          chatHistory.value[idx] = {
            id: assistantId,
            role: 'assistant',
            content: friendlyMessage,
            timestamp: new Date(),
            loading: false
          };
        }
      }

      isTyping.value = false;
      activeStreamController = null;
      scrollToBottom();
    },
  };

  if (!unifiedEntry) {
    activeStreamController = chatAnalysisStream(requestParams, callbacks);
    return;
  }

  // ── B355-S1B 统一入口: 同一套气泡渲染 (onStatus/onChunk/onDataSource/onCharts/onDone/onInterrupted 复用上面),
  // 终态恰好一个; 失败/拒绝/失效/先问由服务端原话显示, 绝不再静默改投直连上传问答 (没有 chatAnalysis 兜底)。
  const settleTerminal = () => {
    clearSseWatchdog();
    if (chunkFlushTimer) { clearTimeout(chunkFlushTimer); chunkFlushTimer = null; }
    chunkBuffer = '';
    if (typewriterTimer) { clearTimeout(typewriterTimer); typewriterTimer = null; }
    typewriterQueue = '';
    isTyping.value = false;
    activeStreamController = null;
  };
  const unifiedCallbacks: UploadEntryCallbacks = {
    onDegraded(notice) {
      const msg = chatHistory.value[getMessageIndex()];
      if (msg) msg.degradedNotice = notice;
    },
    onStatus: callbacks.onStatus,
    onChunk: callbacks.onChunk,
    onDataSource: callbacks.onDataSource,
    onCharts: callbacks.onCharts,
    onDone: callbacks.onDone,
    onInterrupted: callbacks.onInterrupted,
    onError(text: string) {
      if (partialAnswer) {
        callbacks.onInterrupted?.();
        return;
      }
      settleTerminal();
      const msg = chatHistory.value[getMessageIndex()];
      if (msg) {
        msg.content = withNoWriteNote(unifiedErrorText(text));
        msg.loading = false;
        msg.streaming = false;
        msg.incompleteAnswer = true;
        msg.origQuery = query;
      }
      scrollToBottom();
    },
    onOther(res) {
      settleTerminal();
      const msg = chatHistory.value[getMessageIndex()];
      if (msg) {
        const status = String(res.status || '').toUpperCase();
        const waiting = status === 'NEED_CLARIFICATION' || status === 'NEED_MORE_INFO' || status === 'CONVERSATION_CONTINUE';
        const picks = (status === 'NEED_CLARIFICATION' && Array.isArray(res.suggestedActions))
          ? res.suggestedActions
            .filter((a) => a?.actionCode === 'SELECT_INTENT' && typeof a.actionName === 'string' && a.actionName.trim())
            .map((a) => {
              const params = ((a as { parameters?: Record<string, unknown> }).parameters ?? {}) as Record<string, unknown>;
              const { intentCode, ...rest } = params;
              return { label: String(a.actionName).trim(), intentCode: String(intentCode ?? ''), params: rest };
            })
            .slice(0, 8)
          : [];
        msg.loading = false;
        msg.streaming = false;
        msg.origQuery = query;
        if (res.writeNotAllowed?.type === 'WRITE_NOT_ALLOWED_HERE') {
          msg.operationResponse = res;
          msg.content = '';
          pendingTurn.value = null;
        } else if (res.intentCode === 'UPLOAD_ENTRY_OFF') {
          // 入口设置在页面打开后变了: 三语固定文案, 重读开关 (之后的提问按新开关走)。
          msg.content = t('common.ask.uploadEntryChanged');
          msg.incompleteAnswer = true;
          void reloadUploadEntry(authStore.factoryId);
        } else if (waiting) {
          msg.content = customerSafeAnswer(res.message || res.formattedText || t('common.ask.moreDetails'));
          // 选项 / 缺参追问另开了会话: 记成唯一的 pendingTurn (点选与下一句文字回复都只经 consumePendingTurn)
          pendingTurn.value = res.sessionId ? {
            sessionId: res.sessionId,
            uploadId: Number(requestParams.uploadId),
            origQuery: query,
            tab: turnTab,
            contextVersion: turnContextVersion,
            kind: status === 'NEED_CLARIFICATION' ? 'choice' : 'more_info',
            messageId: assistantId,
          } : null;
          if (picks.length > 0) {
            msg.clarifyActions = picks.map((p) => p.label);
            msg.clarifyChoices = picks.filter((p) => p.intentCode);
            if (msg.clarifyChoices.length !== picks.length) msg.clarifyChoices = undefined;
          }
        } else if (status === 'COMPLETED' || status === 'SUCCESS') {
          // 选着表却由系统数据意图作答才说明「这是系统数据」; 通用知识 / 闲聊 (无意图码) 不加 (终审 C⑤)
          const answer = customerSafeAnswer(res.message || res.formattedText || '');
          msg.content = answeredBySystemIntent(res) ? `${t('common.ask.systemDataNotice')}
${answer}`.trim() : answer;
        } else {
          msg.content = withNoWriteNote(unifiedReasonText(res)
            ?? customerSafeAnswer(res.message || res.formattedText || t('common.ask.analysisFailed')));
          msg.incompleteAnswer = true;
        }
      }
      scrollToBottom();
    },
  };
  activeStreamController = streamUploadEntry(authStore.factoryId ?? '', {
    userInput: query,
    sessionId: requestParams.sessionId,
    uploadId: Number(requestParams.uploadId),
    turnId: requestParams.turnId,
    intentCode: unifiedEntry.intentCode,
    context: unifiedEntry.context,
  }, unifiedCallbacks);
}

/** 统一入口的传输错误文案: 服务端 error 事件的话原样显示; HTTP/网络类用现有词条。 */
function unifiedErrorText(text: string): string {
  if (!text) return t('common.ask.queryError');
  if (text.startsWith('服务请求失败') || text.startsWith('浏览器不支持')) return t('common.ask.serviceUnavailable');
  if (/fetch|network|ERR_CONNECTION|Failed to/i.test(text)) return t('common.ask.networkError');
  return text;
}

/** 服务端失败原因码 => 三语词条 (与前端「选择已失效」同一键); 不认识的码返回 undefined, 显示服务端原话。 */
const UNIFIED_REASON_KEYS: Record<string, string> = {
  UPLOAD_CHOICE_EXPIRED: 'common.ask.choiceExpired',
  UPLOAD_SOURCE_DENIED: 'common.ask.uploadSourceDenied',
  UPLOAD_STREAM_FAILED: 'common.ask.uploadStreamFailed',
};
function unifiedReasonText(res: IntentExecuteResponse): string | undefined {
  const code = (res as { metadata?: { reasonCode?: unknown } }).metadata?.reasonCode;
  const key = typeof code === 'string' ? UNIFIED_REASON_KEYS[code] : undefined;
  return key ? t(key) : undefined;
}

/** 这次 COMPLETED 是不是系统数据意图给的 (有意图码且不是上传分析); 通用知识 / 闲聊没有意图码。 */
function answeredBySystemIntent(res: IntentExecuteResponse): boolean {
  const code = typeof res.intentCode === 'string' ? res.intentCode.trim() : '';
  return code !== '' && !code.startsWith('UPLOAD_');
}

/**
 * 先问按钮: 只经 consumePendingTurn 消费 (与打字回复同一个函数)。
 * 不是当前在等的那条气泡 / 切了表 / 换了页签 / 开关已关 => 「上一轮的选择已失效」, 绝不改投别的表或旧路径。
 * 没有 clarifyChoices 的(旧)选项仍按问题文字发送 (开关关时只有这一条, 与 main 同)。
 */
function onClarifyClick(message: ChatMessage, index: number, label: string) {
  if (!message.clarifyChoices?.[index]) { triggerRelatedFollowup(label); return; }
  if (isTyping.value) return;
  const resolved = consumePendingTurn({ via: 'button', messageId: message.id, index });
  message.clarifyActions = undefined;
  message.clarifyChoices = undefined;
  if (!resolved || !resolved.ok) {
    showPendingExpired(label);
    return;
  }
  inputQuery.value = resolved.origQuery || label;
  void sendMessage(label, undefined, undefined, {
    intentCode: resolved.intentCode ?? '',
    sessionId: resolved.sessionId,
    context: resolved.context,
  });
}

/**
 * 设置分析上下文 (用于连续对话)
 * 可从 Excel 上传页面传入数据
 */
function setAnalysisContext(data: unknown[], fields: Array<{ original: string; standard: string }>, tableType?: string) {
  currentData.value = data;
  currentFields.value = fields;
  currentTableType.value = tableType || '';
}

// Format data source label with sheet name and row count
function formatDataSourceLabel(ds: UploadHistoryItem): string {
  const name = ds.fileName || t('common.ask.upload', { id: ds.id });
  const parts = [name];
  if (ds.sheetName) parts.push(ds.sheetName);
  if (ds.rowCount) parts.push(t('common.ask.count', { count: ds.rowCount }));
  return parts.join(' · ');
}

// 暴露给父组件调用。inputQuery / handleSendMessage / chatHistory 额外暴露供
// 单元测试驱动消息管线 (P1 AIQuery.depth.spec.ts)，生产代码不依赖。
defineExpose({ setAnalysisContext, inputQuery, handleSendMessage, chatHistory, activeAiTab });

// 渲染图表 (从 ChartConfig)
// Defensive chart-layout normalizer (Jun 2026): some Python templates emit
// ECharts options that leave no room for the title (it overlaps the plot) and
// rotate many long Chinese category labels too little (labels overlap each
// other). Applied to EVERY rendered option so both Python templates and gold
// tools render clean inside the fixed-height chart container — no re-
// materialization needed. Mutates `opt` in place.
function normalizeChartLayout(opt: Record<string, unknown>, width: number, timeSeries: boolean, conclusion?: string): void {
  if (!opt || typeof opt !== 'object') return;
  const titleObj = opt.title as {
    text?: string; subtext?: string; show?: boolean;
    textStyle?: Record<string, unknown>; subtextStyle?: Record<string, unknown>;
  } | undefined;
  const title = typeof titleObj?.text === 'string' ? titleObj.text.trim() : undefined;
  const structured = conclusion !== undefined;
  const compact = width <= 420;
  const plotWidth = Math.max(1, width - 32);
  if (titleObj && title) {
    if (conclusion?.includes(title.replace(/[。.!?！？]+$/, ''))) titleObj.show = false;
    else if (!Array.isArray(opt.series) || !opt.series.some(series => series?.name === title)) {
      titleObj.text = localizeAskChartTitle(title);
    }
    if (compact) {
      // Cached responsive options can still carry fixed title widths from the server.
      // Keep other media settings and fit the caption to this chart's actual width.
      if (Array.isArray(opt.media)) {
        for (const media of opt.media) {
          const style = media?.option?.title?.textStyle;
          if (style) {
            delete style.width;
            delete style.overflow;
          }
        }
      }
      const fit = { width: plotWidth, overflow: 'break' };
      Object.assign(titleObj, { left: 'center', top: 4,
        textStyle: { ...titleObj.textStyle, ...fit, fontSize: 14, lineHeight: 18 },
        subtextStyle: { ...titleObj.subtextStyle, ...fit, fontSize: 12, lineHeight: 16 } });
      const wrapped = new echarts.graphic.Text({ style: {
        text: titleObj.text, font: 'bold 14px sans-serif', lineHeight: 18, width: plotWidth, overflow: 'break',
      } });
      wrapped.getBoundingRect();
      const lines = wrapped.childrenRef().flatMap(line =>
        'text' in line.style && typeof line.style.text === 'string' ? [line.style.text] : []);
      const attached = attachClosingParenthesis(lines);
      if (attached !== lines) {
        titleObj.text = attached.join('\n');
        if (titleObj.textStyle) titleObj.textStyle.overflow = 'none';
      }
    }
  }
  const hasTitle = Boolean(title && titleObj?.show !== false);
  const textHeight = (text: string | undefined, font: string, lineHeight: number) => text
    ? new echarts.graphic.Text({ style: { text, font, lineHeight, width: plotWidth, overflow: 'break' } }).getBoundingRect().height
    : 0;
  const titleHeight = compact && hasTitle && titleObj ? Math.max(42,
    textHeight(titleObj.text, 'bold 14px sans-serif', 18) +
    textHeight(titleObj.subtext, '12px sans-serif', 16) + 22) : 48;
  if (hasTitle && Array.isArray(opt.series) && opt.series.length === 1 && opt.series[0]?.type === 'pie') {
    // 饼图不使用 grid。把整个饼图及其外侧标签的布局区域放在标题与底部图例之间。
    const pie = opt.series[0];
    pie.top = compact ? titleHeight : 48;
    pie.bottom = typeof opt.legend === 'object' && opt.legend !== null ? 30 : 8;
    pie.center = ['50%', '50%'];
    return;
  }
  const grid = (typeof opt.grid === 'object' && opt.grid && !Array.isArray(opt.grid)
    ? opt.grid : {}) as Record<string, unknown>;
  grid.containLabel = true;
  if (grid.left == null) grid.left = '4%';
  if (grid.right == null) grid.right = '5%';
  // Leave vertical room for the title so it never overlaps the plot.
  if (grid.top == null) grid.top = hasTitle ? 62 : 28;
  const yAxes = [opt.yAxis].flat().filter(axis => axis && typeof axis === 'object') as Record<string, unknown>[];
  // A value-axis `name` (e.g. "星级分") renders at the top-left and collides
  // with a centered title that already states the measure ("…(按 星级分)").
  // Drop the redundant axis name when a title is present.
  if (hasTitle) {
    for (const axis of yAxes) {
      if (axis.name) axis.name = '';
    }
  }
  if (Array.isArray(opt.series)) {
    let primaryAverage = false;
    for (const s of opt.series as Array<Record<string, unknown>>) {
      if (s && (s.type === 'bar' || s.type === 'line')) {
        s.labelLayout = { ...(s.labelLayout as Record<string, unknown> | undefined), hideOverlap: true };
        const markLine = s.markLine as { data?: unknown[] } | undefined;
        if (!Array.isArray(markLine?.data)) continue;
        // Current responses already carry the server-selected mean. Old responses
        // use type: average for each series and put both labels at the same edge.
        markLine.data = markLine.data.flatMap(marker => {
          if (!marker || typeof marker !== 'object' || !('type' in marker) || marker.type !== 'average') {
            return [marker];
          }
          if (primaryAverage) return [];
          primaryAverage = true;
          const label = 'label' in marker && marker.label && typeof marker.label === 'object' ? marker.label : {};
          return [{ ...marker, label: { ...label, position: 'insideEndTop', distance: 4, fontSize: 12 } }];
        });
      }
    }
  }

  // Fit category labels to the plot, reserving space for both value axes when present.
  const xa = (Array.isArray(opt.xAxis) ? opt.xAxis[0] : opt.xAxis) as
    Record<string, unknown> | undefined;
  let compactLabelBottom = 48;
  if (xa && xa.type === 'category' && Array.isArray(xa.data)) {
    const cats = xa.data as unknown[];
    const al = (typeof xa.axisLabel === 'object' && xa.axisLabel
      ? xa.axisLabel : {}) as Record<string, unknown>;
    xa.axisLabel = al;
    const labelSpace = width - (yAxes.length > 1 ? 108 : 78);
    const longestPx = Math.max(...cats.map(label => Array.from(String(label ?? ''))
      .reduce((total, char) => total + (/[^\x00-\x7f]/.test(char) ? 13 : /[MWmw]/.test(char) ? 11 : 7), 0)), 0);
    const horizontal = longestPx + 4 <= labelSpace / Math.max(cats.length, 1);
    Object.assign(al, { interval: horizontal && structured ? 0 : 'auto', rotate: horizontal ? 0 : 40,
      hideOverlap: !structured || !horizontal, width: horizontal ? undefined : 90,
      overflow: horizontal ? undefined : 'truncate' });
    const denseDates = timeSeries && cats.length > SHORT_TIME_SERIES_LIMIT;
    if (denseDates) {
      const count = Math.min(8, Math.max(2, Math.floor(labelSpace / 76)));
      const ticks = new Set(Array.from({ length: count }, (_, i) => Math.round(i * (cats.length - 1) / (count - 1))));
      Object.assign(al, { interval: (index: number) => ticks.has(index), rotate: 0,
        showMinLabel: true, showMaxLabel: true, hideOverlap: true, width: undefined, overflow: undefined });
      compactLabelBottom = 32;
    } else if (compact) {
      const categoryNames = cats.map(category => String(
        category && typeof category === 'object' && 'value' in category ? category.value : category ?? '',
      ));
      const fontFamily = typeof al.fontFamily === 'string' ? al.fontFamily : CS_TOKENS.fontFamily;
      const { bottom, ...fit } = fitCompactCategoryLabels(categoryNames, labelSpace,
        (text, fontSize) => echarts.format.getTextRect(text, `${fontSize}px ${fontFamily}`).width);
      compactLabelBottom = bottom;
      Object.assign(al, { ...fit, fontFamily, overflow: undefined, width: undefined, hideOverlap: false,
        ...(cats.length <= 6 && { showMinLabel: true, showMaxLabel: true }) });
    }
    if (yAxes.length <= 1 && structured) {
      Object.assign(grid, { containLabel: false, outerBoundsMode: 'none', left: 62, right: denseDates ? 42 : 16,
        top: hasTitle ? 48 : 35, bottom: horizontal || denseDates ? 42 : 76 });
    }
  }
  for (const axis of yAxes) {
    axis.axisLabel = { ...(axis.axisLabel as Record<string, unknown> | undefined), hideOverlap: true };
    if (axis.type === 'category') {
      Object.assign(axis.axisLabel as object, { interval: 'auto', ...(compact && { width: 100, overflow: 'truncate' }) });
    } else if (structured || compact) axis.splitNumber = 4;
  }
  if (opt.xAxis || opt.yAxis) {
    const legend = Array.isArray(opt.legend) ? opt.legend[0] : opt.legend;
    const hasLegend = legend && typeof legend === 'object' && legend.show !== false && Array.isArray(opt.series) && opt.series.length > 1;
    if (hasLegend) {
      Object.assign(legend, { orient: 'horizontal', top: 'auto', bottom: 0, left: 'center' });
      if (compact) Object.assign(legend, { type: 'scroll', left: 4, right: 4,
        textStyle: { ...legend.textStyle, width: Math.max(20, Math.floor(plotWidth / 2) - 32), overflow: 'truncate' } });
    }
    const zoom = Array.isArray(opt.dataZoom) ? opt.dataZoom : [];
    for (const slider of zoom) {
      if (slider.type === 'slider' && (compact || hasLegend)) Object.assign(slider, { bottom: hasLegend ? 25 : 4, height: 16 });
    }
    const bottom = (hasLegend ? 26 : 4) + (zoom.some(slider => slider.type === 'slider') ? 20 : 0);
    if (compact) {
      grid.top = hasTitle ? titleHeight : 30;
      grid.bottom = grid.containLabel ? bottom + 6 : bottom + compactLabelBottom;
    } else if (hasLegend) {
      grid.bottom = Math.max(typeof grid.bottom === 'number' ? grid.bottom : 0, bottom + 6);
    }
  }
  opt.grid = grid;
}

function renderChartFromConfig(messageId: string, chartConfig: ChartConfig, conclusion?: string, timeSeries = isTimeSeries(chartConfig)) {
  if (!chartConfig) return;

  // Try to get chart container — may need a small delay for Vue to render the v-if container
  const tryRender = (attempt = 0) => {
    if (!isComponentAlive) return;
    const chartDom = document.getElementById(`chart-${messageId}`);
    if (!chartDom) {
      if (attempt < 5) {
        setTimeout(() => tryRender(attempt + 1), 300);
      }
      return;
    }

    const xAxis = chartConfig.option?.xAxis;
    const categoryAxis = Array.isArray(xAxis) ? xAxis[0] : xAxis;
    chartDom.classList.toggle('dense-date-chart', timeSeries && Array.isArray(categoryAxis?.data)
      && categoryAxis.data.length > SHORT_TIME_SERIES_LIMIT);

    // 销毁旧图表
    const oldChart = chartInstances.get(messageId);
    if (oldChart) {
      oldChart.dispose();
    }

    const chart = echarts.init(chartDom, 'cretas');
    chartInstances.set(messageId, chart);

    // Use option directly if available (proper ECharts config from Python).
    // Bug #20 fix (Apr 17 2026): Python emits __FMT__/__ANIM__ sentinel strings
    // in place of callbacks. Resolve them via processEChartsOptions, otherwise
    // ECharts throws "TypeError: f is not a function" when trying to call the
    // sentinel string as a formatter.
    if (chartConfig.option && typeof chartConfig.option === 'object') {
      let lastWidth = 0;
      let lastLocale = '';
      const fit = () => {
        const width = chartDom.clientWidth || pageRef.value?.clientWidth || 768;
        if (lastWidth === width && lastLocale === locale.value) return;
        lastWidth = width;
        lastLocale = locale.value;
        const resolvedOption = processEChartsOptions(displayWeimeiMaterialData(chartConfig.option, factoryId.value) as Record<string, unknown>);
        normalizeChartLayout(resolvedOption, width, timeSeries, conclusion);
        chart.setOption(resolvedOption as echarts.EChartsOption);
        renderedAskCharts.set(chart, resolvedOption);
      };
      refitChart.set(chart, fit);
      fit();
      return;
    }

    // Fallback: chartConfig has raw data but no option — skip rendering
    console.warn('[AIQuery] chartConfig missing option, cannot render:', chartConfig);
  };

  tryRender();
}

function blockChartId(message: ChatMessage, index: number): string {
  return `${message.id}__block-${index}`;
}

async function setBlockChart(message: ChatMessage, index: number, show: boolean) {
  const id = blockChartId(message, index);
  chartInstances.get(id)?.dispose();
  chartInstances.delete(id);
  await nextTick();
  const chart = message.blockCharts?.[index];
  if (show && chart && document.getElementById(`chart-${id}`)) {
    const singleChart = message.blockCharts?.filter(Boolean).length === 1;
    const block = message.blocks?.items[index];
    renderChartFromConfig(id, chart, singleChart ? message.blocks?.conclusion.text : '',
      isTimeSeries(chart, block?.type === 'table' ? block : undefined));
  }
}

// 渲染图表 (兼容旧格式)
function renderChart(messageId: string, chartConfig: ChatMessage['chart']) {
  if (!chartConfig) return;

  const chartDom = document.getElementById(`chart-${messageId}`);
  if (!chartDom) return;

  // 销毁旧图表
  const oldChart = chartInstances.get(messageId);
  if (oldChart) {
    oldChart.dispose();
  }

  const chart = echarts.init(chartDom, 'cretas');
  chartInstances.set(messageId, chart);

  let option: echarts.EChartsOption;

  const xAxisData = chartConfig.data.xAxis as unknown[] | undefined;
  const seriesArr = (chartConfig.data.series as Array<Record<string, unknown>> | undefined) || [];

  if (chartConfig.type === 'line') {
    option = {
      tooltip: { trigger: 'axis', confine: true },
      legend: { bottom: 0 },
      grid: { left: '3%', right: '4%', bottom: '15%', top: '10%', containLabel: true },
      xAxis: { type: 'category', data: xAxisData as (string | number)[] },
      yAxis: { type: 'value' },
      series: seriesArr.map((s) => ({
        name: s.name as string,
        type: 'line',
        smooth: true,
        data: s.data as number[],
        areaStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
            { offset: 0, color: 'rgba(45, 139, 87, 0.3)' },
            { offset: 1, color: 'rgba(45, 139, 87, 0.05)' }
          ])
        }
      }))
    };
  } else if (chartConfig.type === 'bar') {
    option = {
      tooltip: { trigger: 'axis', confine: true },
      legend: { bottom: 0 },
      grid: { left: '3%', right: '4%', bottom: '15%', top: '10%', containLabel: true },
      xAxis: { type: 'category', data: xAxisData as (string | number)[] },
      yAxis: { type: 'value' },
      series: seriesArr.map((s, i) => ({
        name: s.name as string,
        type: 'bar',
        data: s.data as number[],
        itemStyle: {
          color: i === 0 ? '#2D8B57' : '#67C23A',
          borderRadius: [4, 4, 0, 0]
        }
      }))
    };
  } else if (chartConfig.type === 'pie') {
    option = {
      tooltip: { trigger: 'item', confine: true, formatter: `{b}: {c}${t('common.ask.tenThousandUnit')} ({d}%)` },
      legend: { orient: 'vertical', right: '10%', top: 'center' },
      series: [{
        type: 'pie',
        radius: ['40%', '70%'],
        center: ['40%', '50%'],
        data: seriesArr.map((s, i) => ({
          name: s.name as string,
          value: s.value as number,
          itemStyle: {
            color: ['#2D8B57', '#67C23A', '#E6A23C', '#F56C6C', '#909399'][i % 5]
          }
        })),
        emphasis: {
          itemStyle: {
            shadowBlur: 10,
            shadowOffsetX: 0,
            shadowColor: 'rgba(0, 0, 0, 0.5)'
          }
        }
      }]
    };
  } else {
    console.warn(`Unsupported chart type: ${chartConfig.type}`);
    return;
  }

  chart.setOption(option);
}

// 滚动到底部 — rAF 节流 + 用户上翻暂停
let scrollRafId: number | null = null;
let userIsScrollingUp = false;

function onChatScroll() {
  if (!chatContainerRef.value) return;
  const el = chatContainerRef.value;
  const isAtBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 120;
  userIsScrollingUp = !isAtBottom;
}

function scrollToBottom(force = false) {
  if (!force && userIsScrollingUp) return;
  if (scrollRafId !== null) return;
  scrollRafId = requestAnimationFrame(() => {
    if (chatContainerRef.value && (force || !userIsScrollingUp)) {
      chatContainerRef.value.scrollTop = chatContainerRef.value.scrollHeight;
    }
    scrollRafId = null;
  });
}

// chunk 缓冲 — 16ms 内累积后批量更新
let chunkBuffer = '';
let chunkFlushTimer: ReturnType<typeof setTimeout> | null = null;
let chunkTargetId = '';
// P2 PERF fix: Cache message index to avoid O(n) findIndex on every chunk/typewriter tick
let chunkTargetIdx = -1;

// Typewriter effect: drip characters from pending queue
let typewriterQueue = '';
let typewriterTimer: ReturnType<typeof setTimeout> | null = null;
const TYPEWRITER_DELAY = 20; // ms per character drip

/** Resolve cached index, re-lookup only if stale */
function resolveTargetIdx(): number {
  if (chunkTargetIdx >= 0 && chunkTargetIdx < chatHistory.value.length
      && chatHistory.value[chunkTargetIdx].id === chunkTargetId) {
    return chunkTargetIdx;
  }
  chunkTargetIdx = chatHistory.value.findIndex(m => m.id === chunkTargetId);
  return chunkTargetIdx;
}

function drainTypewriter() {
  if (!typewriterQueue || !chunkTargetId) {
    typewriterTimer = null;
    return;
  }
  const idx = resolveTargetIdx();
  if (idx === -1) {
    typewriterQueue = '';
    typewriterTimer = null;
    return;
  }
  // Drip 1-3 characters at a time for natural feel
  const chars = Math.min(typewriterQueue.length, typewriterQueue.length > 20 ? 3 : 1);
  const msg = chatHistory.value[idx];
  msg.content += typewriterQueue.slice(0, chars);
  msg.streaming = true;
  typewriterQueue = typewriterQueue.slice(chars);
  scrollToBottom();

  if (typewriterQueue.length > 0) {
    typewriterTimer = setTimeout(drainTypewriter, TYPEWRITER_DELAY);
  } else {
    typewriterTimer = null;
  }
}

function flushChunkBuffer() {
  if (!chunkBuffer || !chunkTargetId) return;
  const idx = resolveTargetIdx();
  if (idx !== -1) {
    const msg = chatHistory.value[idx];
    // If message was loading (status text), clear it before appending
    if (msg.loading) {
      msg.content = '';
      msg.loading = false;
    }
    msg.streaming = true;
    // Feed chunk into typewriter queue
    typewriterQueue += chunkBuffer;
    if (!typewriterTimer) {
      drainTypewriter();
    }
  }
  chunkBuffer = '';
  chunkFlushTimer = null;
}

/** Immediately flush any remaining typewriter chars (used on stream end) */
function flushTypewriterImmediate() {
  if (typewriterTimer) { clearTimeout(typewriterTimer); typewriterTimer = null; }
  if (!typewriterQueue || !chunkTargetId) return;
  const idx = resolveTargetIdx();
  if (idx !== -1) {
    chatHistory.value[idx].content += typewriterQueue;
  }
  typewriterQueue = '';
}

// 处理快捷问题
function handleQuickQuestion(question: string) {
  inputQuery.value = question;
  void sendMessage(askPromptLabel(question));
}

// 自动补全 — 从 autocompleteSuggestions 按 substring 过滤
function fetchAutocomplete(
  queryString: string,
  cb: (suggestions: { value: string; query: string }[]) => void,
) {
  const q = (queryString || '').trim().toLowerCase();
  const list = autocompleteSuggestions
    .map((query) => ({ value: askPromptLabel(query), query }))
    .filter(item => !q || item.value.toLowerCase().includes(q) || item.query.toLowerCase().includes(q))
    .slice(0, 15);
  cb(list);
}

// 选中建议后自动发送
function handleSuggestionSelect(item: { value: string; query: string }) {
  inputQuery.value = item.query;
  void sendMessage(item.value);
}

// 清空对话
function handleClearHistory() {
  // 销毁所有图表
  chartInstances.forEach(chart => chart.dispose());
  chartInstances.clear();

  // v2 conversation memory: 清空对话同时重置服务端 session_id, 让下一句问从零
  // 上下文开始(否则上轮 parent_answer_summary 还会注入到下一个 LLM prompt).
  resetChatSession();

  chatHistory.value = [{
    id: 'welcome',
    role: 'assistant',
    content: buildWelcomeMessage(),
    timestamp: new Date()
  }];
}

// 新话题重置会话和数据源，保留对话记录可见。
// 适用场景: 用户想换话题但希望前文还能滚动查看.
// 与"清空对话"的区别: 后者销毁图表+清屏+重置 session.
function handleNewTopic() {
  resetChatSession();
  resetDataSource(dataSources.value);
  // 加一条系统消息说明 (用 assistant 风格但内容是状态提示).
  chatHistory.value.push({
    id: `topic-reset-${Date.now()}`,
    role: 'assistant',
    content: t('common.ask.topicStarted'),
    timestamp: new Date()
  });
  scrollToBottom(true);
}

/** G1: 非餐饮租户 ≤ 8 列不设固定 min-width (自适应, 1440 宽不横滚); 餐饮保持 100。 */
function tableColumnMinWidth(columnCount: number): string | undefined {
  return false ? '100' : columnMinWidth(columnCount);
}

/** N2: 悬停出现的「复制」按钮 —— 复制这条消息的正文 (助手 / 用户都有)。 */
async function handleCopyMessage(message: ChatMessage) {
  if (message.loading || message.streaming) return;
  let text = message.content || '';
  if (message.role === 'assistant') {
    const template = document.createElement('template');
    template.innerHTML = renderAiMarkdown(customerSafeAnswer(text));
    template.content.querySelectorAll('br').forEach(node => node.replaceWith('\n'));
    template.content.querySelectorAll('th,td').forEach(node => node.append('\t'));
    template.content.querySelectorAll('p,li,tr,pre,h1,h2,h3,h4,h5,h6').forEach(node => node.append('\n'));
    text = (template.content.textContent ?? '').trim();
  }
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success(t('common.ask.answer.copied'));
  } catch {
    ElMessage.error(t('common.ask.copyFailed'));
  }
}

// 格式化时间
function formatTime(date: Date): string {
  return localeDate(date, { hour: '2-digit', minute: '2-digit' });
}

// 处理键盘事件
function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault();
    handleSendMessage();
  }
}
</script>

<template>
  <FactoryAnalysisChat v-if="isFactoryAnalysisMode" />
  <div v-else ref="pageRef" class="ai-query-page">
    <div class="page-header">
      <div class="header-left">
        <h1>
          <el-icon><ChatDotRound /></el-icon>
          {{ t('common.ask.title') }}
        </h1>
        <div class="header-agent" data-testid="header-agent">
          <img class="header-agent-avatar" :src="agentAvatarSrc" alt="" width="32" height="32" />
          <span class="header-agent-name">{{ t('common.ask.agent') }}</span>
        </div>
      </div>
      <div class="header-right">
        <el-select
          v-if="dataSources.length > 0 && !false"
          v-model="sourcePickerValue"
          :placeholder="defaultUpload ? formatDataSourceLabel(defaultUpload) : t('common.ask.sourceSelect')"
          class="data-source-select"
        >
          <el-option
            v-if="!isRestaurantTenant"
            :key="ALL_DATA_SOURCE_ID"
            :label="t('common.ask.allData')"
            :value="ALL_DATA_SOURCE_ID"
            data-testid="ds-option-all"
          />
          <el-option
            v-for="ds in dataSources"
            :key="ds.id"
            :label="formatDataSourceLabel(ds)"
            :value="ds.id"
          >
            <el-tooltip :content="formatDataSourceLabel(ds)" placement="left" :show-after="500">
              <span style="display:block;max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{{ formatDataSourceLabel(ds) }}</span>
            </el-tooltip>
          </el-option>
        </el-select>
        <el-button :icon="Delete" @click="handleClearHistory">{{ t('common.ask.clear') }}</el-button>
        <el-tooltip :content="t('common.ask.topicHint')" placement="bottom">
          <el-button :icon="ChatRound" @click="handleNewTopic">{{ t('common.ask.topic') }}</el-button>
        </el-tooltip>
      </div>
    </div>

    <!-- AI 读写分离 (2026-07-23): 咨询/操作 双 tab。仅有写权限账号可见;
         纯只读账号不渲染 tabs UI, 保持原单栏外观 (mode=READ)。 -->
    <div v-if="hasAnyWrite" class="ai-mode-tabs">
      <el-segmented
        v-model="activeAiTab"
        :options="[{ label: t('common.ask.consult'), value: 'consult' }, { label: t('common.ask.operate'), value: 'operate' }]"
      />
      <span class="ai-mode-hint">
        {{ activeAiTab === 'consult' ? t('common.ask.consultHint') : t('common.ask.operateHint') }}
      </span>
    </div>
    <div class="chat-container">
      <!-- 物化分析面板：仅在选择了数据源时展示，位于对话历史区上方 -->
      <MaterializedAnalysisPanel
        v-if="selectedUploadId && !false"
        :upload-id="selectedUploadId"
      />

      <!-- 对话历史区 -->
      <!-- AI 对话标准 (docs/ux/ai-chat-standard.md §3): 非餐饮租户走 .ai-std 版式 ——
           助手全宽无头像无气泡、不打时间戳、一套系统字体栈; 餐饮租户保持原样 (不在本次标准范围内)。 -->
      <div class="chat-history" :class="{ 'ai-std': !false }" ref="chatContainerRef" @scroll="onChatScroll">
        <div class="chat-thread" data-testid="aiq-thread">
        <div
          v-for="(message, msgIdx) in chatHistory"
          :key="message.id"
          class="chat-message"
          :class="message.role"
        >
          <div v-if="false" class="message-avatar">
            <el-icon v-if="message.role === 'user'"><User /></el-icon>
            <el-icon v-else><Cpu /></el-icon>
          </div>
          <div class="message-content">
            <div v-if="false" class="message-header">
              <span class="role-name">{{ message.role === 'user' ? t('common.ask.me') : t('common.ask.assistant') }}</span>
              <span class="message-time">{{ formatTime(message.timestamp) }}</span>
            </div>
            <div class="message-body" :data-testid="message.role === 'assistant' ? 'aiq-assistant-body' : 'aiq-user-bubble'">
              <AiDegradedNotice v-if="message.role === 'assistant' && !message.loading" :notice="message.degradedNotice" />
              <!-- W1: 非餐饮租户加载中用骨架屏 (3 条, 92% / 78% / 62%) + 一行进度文字, 不用单个转圈 -->
              <div
                v-if="message.loading && !false"
                class="loading-skeleton"
                data-testid="aiq-loading-skeleton"
                role="status"
                aria-live="polite"
              >
                <span
                  v-for="w in SKELETON_BAR_WIDTHS"
                  :key="w"
                  class="skeleton-bar"
                  data-testid="aiq-skeleton-bar"
                  :style="{ width: `${w}%` }"
                ></span>
                <div class="skeleton-caption">
                  <span>{{ message.content || t('common.ask.thinking') }}</span>
                  <span v-if="sseWarningVisible && !sseRetryVisible" class="sse-warning-hint">
                    <el-icon><Warning /></el-icon> {{ t('common.ask.connection') }}
                  </span>
                </div>
              </div>
              <div v-else-if="message.loading" class="loading-indicator">
                <el-icon class="is-loading"><Loading /></el-icon>
                <span>{{ message.content || t('common.ask.thinking') }}</span>
                <span v-if="sseWarningVisible && !sseRetryVisible" class="sse-warning-hint">
                  <el-icon><Warning /></el-icon> {{ t('common.ask.connection') }}
                </span>
              </div>
              <!-- SSE retry button shown after 15s timeout -->
              <div v-if="sseRetryVisible && !message.loading && !message.streaming && message.content === sseTimeoutText" class="sse-retry-area" data-testid="aiq-timeout">
                <span class="sse-retry-text">{{ message.content }}</span>
                <el-button type="primary" :size="uiBtnSize" :icon="Refresh" @click="handleIncompleteRetry(message)">{{ t('common.ask.retry') }}</el-button>
              </div>
              <template v-else>
                <!-- AI 读写分离: 咨询 tab 撞写意图 → 拦截卡 (前往操作页 / 只读提示) -->
                <AiReadOnlyWriteNotice
                  v-if="message.role === 'assistant' && message.operationResponse?.writeNotAllowed?.type === 'WRITE_NOT_ALLOWED_HERE'"
                  :message="message.operationResponse.message"
                  :result="message.operationResponse.writeNotAllowed"
                  :can-navigate="hasAnyWrite"
                  in-query
                  @operate="openOperateDraft(message)"
                />
                <div
                  v-else-if="message.role === 'assistant' && isReadBlockedMessage(message)"
                  class="read-blocked-card"
                >
                  <div class="read-blocked-message">
                    <el-icon><Warning /></el-icon>
                    {{ message.operationResponse?.message || t('common.ask.operationRequest') }}
                  </div>
                  <el-button
                    v-if="hasAnyWrite"
                    type="primary"
                    :size="uiBtnSize"
                    class="read-blocked-jump"
                    @click="handleJumpToOperate(message)"
                  >{{ t('common.ask.goOperate') }}</el-button>
                  <div v-else class="read-blocked-readonly">{{ t('common.ask.readOnly') }}</div>
                </div>
                <!-- AI 读写分离: 操作类状态 → 操作确认卡 (取代默认气泡) -->
                <AiOperationCard
                  v-else-if="message.role === 'assistant' && message.operationResponse"
                  :response="message.operationResponse"
                  :factory-id="factoryId ?? ''"
                />
                <!-- 非餐饮租户加载中: 状态文字已在骨架屏下面那一行, 不再把同一句话当正文渲染第二遍 -->
                <template v-else-if="message.role === 'assistant' && message.loading && !false"></template>
                <div v-else-if="message.role === 'assistant' && message.streaming" class="message-text streaming-text">{{ displayWeimeiMaterialAnswer(customerSafeAnswer(message.content), factoryId) }}</div>
                <AnswerBlocksView
                  v-else-if="message.role === 'assistant' && message.blocks"
                  :blocks="displayWeimeiMaterialData(message.blocks, factoryId)"
                  :chart-views="message.blocks.items.map((block, index) => block.type === 'table'
                    && message.blockCharts?.[index] ? tableChartView(block, message.blockCharts[index]) : undefined)"
                  :busy="isTyping"
                  @view="(index, show) => setBlockChart(message, index, show)"
                  @export="(table, notice, sheet) => exportMessageData(message, { table, notice, sheet })"
                  @follow-up="sendBlockFollowUp($event, message)"
                >
                  <template #chart="{ index, compact }">
                    <div class="message-chart structured-chart" :class="{ 'compact-series': compact }">
                      <div :id="`chart-${blockChartId(message, index)}`" class="chart-container"></div>
                    </div>
                  </template>
                  <template #chart-insight="{ index, visible }">
                    <div v-if="isCompleteAnswer(message)" v-show="visible" class="message-chart structured-chart">
                      <ChartInsightProvider
                        :key="`insight-${message.id}-${message.sourceUploadId ?? 'all'}`"
                        :chart="messageChartWithMeta(message, message.blockCharts?.[index])"
                        :perms="chartInsightPerms"
                        :factory-id="factoryId ?? ''"
                        hide-permission-denied
                        depth="detailed"
                      />
                    </div>
                  </template>
                </AnswerBlocksView>
                <div v-else-if="message.role === 'assistant'" class="message-text markdown-body ai-answer-markdown" v-html="renderAiMarkdown(displayWeimeiMaterialAnswer(customerSafeAnswer(message.content), factoryId))"></div>
                <div v-else class="message-text">{{ message.content }}</div>
                <!-- 「全部数据」问答的来源元数据 -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && message.autoSourceLabel"
                  class="message-auto-source"
                  data-testid="aiq-auto-source"
                >{{ t('common.ask.answer.source', { label: message.autoSourceLabel }) }}</div>

                <!-- AI Chat Unification (2026-05-13): user-clicked xlsx download -->
                <div v-if="message.role === 'assistant' && message.downloadAttachment" class="download-attachment-bar">
                  <el-button
                    type="primary"
                    :icon="Download"
                    :loading="message.downloadAttachment.downloading"
                    @click="handleAttachmentDownload(message)"
                  >{{ t('common.ask.downloadExcel') }}</el-button>
                </div>

                <div v-if="availableUploadChoices(message).length" class="truncated-retry-bar">
                  <el-button
                    v-for="source in availableUploadChoices(message)"
                    :key="source.id"
                    :size="uiBtnSize"
                    :disabled="isTyping"
                    class="upload-choice"
                    @click="chooseUploadAndAsk(message, source.id)"
                  >{{ formatDataSourceLabel(source) }}</el-button>
                </div>
                <div v-else-if="message.role === 'assistant' && !message.streaming && message.incompleteReason && message.incompleteReason !== 'choose_upload'" class="truncated-retry-bar">
                  <p role="status">{{ incompleteMessage(message.incompleteReason) }}</p>
                  <el-button
                    type="primary"
                    :size="uiBtnSize"
                    :icon="Refresh"
                    plain
                    @click="handleIncompleteRetry(message)"
                  >{{ t('common.ask.retry') }}</el-button>
                </div>

                <!-- P2 guardrail: warn when backend detected numeric hallucination -->
                <el-alert
                  v-if="message.role === 'assistant' && !message.streaming && message.warning"
                  :title="message.warning"
                  type="warning"
                  :closable="false"
                  show-icon
                  class="message-warning"
                />


                <!-- AI 洞察面板 (only show if insights has actual content) -->
                <div v-if="message.insights && ((message.insights.positive?.items?.length ?? 0) > 0 || (message.insights.negative?.items?.length ?? 0) > 0 || (message.insights.suggestions?.items?.length ?? 0) > 0)" class="message-insights">
                  <AIInsightPanel
                    :insight="message.insights"
                    :title="t('common.ask.insights')"
                    :collapsible="true"
                    :default-expanded="true"
                  />
                </div>

                <!-- 数据导出 (Sheet 7/20 客户建议: 图表数据可导出 xlsx 做高级分析) -->
                <div v-if="!answerTable(message.blocks) && messageHasExportableData(message)" class="chart-export-row">
                  <el-button text type="primary" @click="exportMessageData(message)">
                    <el-icon style="margin-right: 4px"><Download /></el-icon>{{ messageExportLabel(message) }}
                  </el-button>
                </div>

                <!-- 图表展示 (only show if chart has proper ECharts option) -->
                <div v-if="!answerTable(message.blocks) && ((message.chartConfig && message.chartConfig.option) || message.chart)" class="message-chart">
                  <div :id="`chart-${message.id}`" class="chart-container"></div>
                </div>
                <!-- Chart Insight for single-chart message (bar/line/pie wired; exotic→null→renders nothing) -->
                <p v-if="isCompleteAnswer(message) && !answerTable(message.blocks) && message.chartConfig?.template_scope"
                   class="chart-template-scope">
                  {{ t('common.ask.templateScope', message.chartConfig.template_scope) }}
                </p>
                <ChartInsightProvider
                  v-if="isCompleteAnswer(message) && !answerTable(message.blocks) && message.chartConfig?.option"
                  :key="`insight-${message.id}-${message.sourceUploadId ?? 'all'}`"
                  :chart="messageChartWithMeta(message)"
                  :perms="chartInsightPerms"
                  :factory-id="factoryId ?? ''"
                  hide-permission-denied
                  depth="detailed"
                />
                <!-- P2 综合分析: multi-chart stack (评价/门店/VIP/时段 …) -->
                <div v-if="message.charts && message.charts.length" class="message-chart">
                  <div
                    v-for="(c, ci) in message.charts"
                    :key="ci"
                    :id="`chart-${message.id}__${ci}`"
                    class="chart-container"
                  ></div>
                </div>
                <!-- Chart Insight for P2 multi-chart: each ChartInsightProvider has its own setup() → v-for safe -->
                <div
                  v-if="message.source === 'restaurant_owner_action' && message.chartGuide"
                  class="owner-chart-guide"
                >
                  <strong>{{ t('common.ask.chartGuideMany') }}</strong>{{ message.chartGuide }}
                </div>
                <template v-if="isCompleteAnswer(message) && message.charts && message.charts.length">
                  <ChartInsightProvider
                    v-for="(c, ci) in message.charts"
                    :key="`insight-${message.id}-${message.sourceUploadId ?? 'all'}__${ci}`"
                    :chart="messageChartWithMeta(message, c)"
                    :perms="chartInsightPerms"
                    :factory-id="factoryId ?? ''"
                    hide-permission-denied
                    depth="detailed"
                  />
                </template>

                <!-- P1 (2026-06-02): expandable 字段说明 / 怎么看这张图 (zero extra call). -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && !message.streaming && message.source !== 'restaurant_owner_action' && ((message.glossary && Object.keys(message.glossary).length > 0) || message.chartGuide)"
                  class="message-depth-block"
                >
                  <el-link
                    type="info"
                    underline="never"
                    class="depth-toggle"
                    @click="message.depthExpanded = !message.depthExpanded"
                  >
                    <el-icon><QuestionFilled /></el-icon>
                    {{ message.depthExpanded ? t('common.ask.hideGuide') : t('common.ask.showGuide') }}
                  </el-link>
                  <div v-show="message.depthExpanded" class="depth-content">
                    <div v-if="message.chartGuide" class="depth-chart-guide">
                      <strong>{{ t('common.ask.chartGuide') }}</strong>{{ message.chartGuide }}
                    </div>
                    <dl v-if="message.glossary && Object.keys(message.glossary).length > 0" class="depth-glossary">
                      <template v-for="(def, term) in message.glossary" :key="term">
                        <dt>{{ term }}</dt>
                        <dd>{{ def }}</dd>
                      </template>
                    </dl>
                  </div>
                </div>

                <!-- 表格展示: 一列都不隐藏 (V3 只换表头文字); ≤ 8 列自适应列宽不横滚 (G1) -->
                <div v-if="message.table" class="message-table" data-testid="aiq-table">
                  <el-table :data="displayWeimeiMaterialData(message.table.data, factoryId)" stripe border size="small" max-height="400" :scrollbar-tabindex="0">
                    <el-table-column
                      v-for="col in message.table.columns"
                      :key="col"
                      :label="resolveColumnLabel(col)"
                      :prop="col"
                      :min-width="tableColumnMinWidth(message.table.columns.length)"
                    />
                  </el-table>
                </div>

                <!-- Fix 3 (Apr 23 2026): deep-analysis CTA after template hits.
                     Only shown for assistant messages that were served from the
                     materialized cache — i.e. templated answer with structured
                     numbers but no LLM reasoning. LLM fallback answers already
                     contain analysis, so no CTA for those. -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && !message.streaming && message.source === 'materialized_cache'"
                  class="message-deep-analysis"
                >
                  <el-button
                    :size="uiBtnSize"
                    type="primary"
                    plain
                    :icon="ChatDotRound"
                    @click="triggerDeepAnalysis(message)"
                  >
                    {{ t('common.ask.deepDive') }}
                  </el-button>
                  <el-button
                    :size="uiBtnSize"
                    plain
                    @click="triggerImprovementSuggestions(message)"
                  >
                    {{ t('common.ask.improvements') }}
                  </el-button>
                </div>

                <!-- Related follow-ups: 3 cross-dim template-hit queries per code -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && !message.streaming && message.source === 'materialized_cache' && relatedFollowups(message.templateCode).length > 0"
                  class="message-related-followups"
                >
                  <span class="related-label">{{ t('common.ask.related') }}</span>
                  <el-button
                    v-for="(q, i) in relatedFollowups(message.templateCode)"
                    :key="i"
                    :size="uiBtnSize"
                    type="info"
                    plain
                    round
                    @click="triggerRelatedFollowup(q)"
                  >
                    {{ askPromptLabel(q) }}
                  </el-button>
                </div>

                <!-- P1 (2026-06-02): gold-tool dynamic follow-up chips.
                     Independent of materialized_cache source — gold answers
                     carry suggestedFollowups directly. -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && !message.streaming && (message.suggestedFollowups?.length ?? 0) > 0"
                  class="message-related-followups"
                >
                  <span class="related-label">{{ t('common.ask.followUp') }}</span>
                  <el-button
                    v-for="(f, i) in message.suggestedFollowups"
                    :key="i"
                    :size="uiBtnSize"
                    type="info"
                    plain
                    round
                    @click="triggerRelatedFollowup(f.question, f.ownerActionScenario)"
                  >
                    {{ f.label }}
                  </el-button>
                </div>

                <div
                  v-if="message.pagination && canPageMessage(message) && (message.pagination.canGoPrevious || message.pagination.canGoNext)"
                  class="message-related-followups"
                >
                  <span class="related-label">
                    {{ message.pagination.pageInfo.totalPages == null
                      ? t('common.ask.pageNumber', { page: message.pagination.displayPage })
                      : t('common.ask.pageOf', { page: message.pagination.displayPage, total: message.pagination.pageInfo.totalPages }) }}
                  </span>
                  <el-button v-if="message.pagination.canGoPrevious" :disabled="isTyping" plain @click="sendPage(message, 'PREVIOUS')">
                    {{ t('common.ask.previousPage') }}
                  </el-button>
                  <el-button v-if="message.pagination.canGoNext" :disabled="isTyping" plain @click="sendPage(message, 'NEXT')">
                    {{ t('common.ask.nextPage') }}
                  </el-button>
                </div>

                <!-- 澄清选项: 竖排占满列宽, 点了按问题发送 (标准 F4: 澄清不出反馈) -->
                <div
                  v-if="message.role === 'assistant' && !message.loading && !message.streaming && (message.clarifyActions?.length ?? 0) > 0"
                  class="message-clarify-actions"
                >
                  <button
                    v-for="(a, i) in message.clarifyActions"
                    :key="i"
                    type="button"
                    class="clarify-action-btn"
                    :data-testid="`suggested-action-${i}`"
                    @click="onClarifyClick(message, i, a)"
                  >
                    {{ a }}
                  </button>
                </div>

                <!-- Feedback for both LLM and template answers (Apr 24 2026 extended).
                     Template hits get a logId via _log_template_hit_safe in chat.py. -->
                <div
                  v-if="canRateAnswer(message)"
                  class="message-feedback"
                  data-testid="aiq-feedback"
                >
                  <span class="feedback-label">{{ t('common.ask.feedback') }}</span>
                  <el-button
                    v-if="message.logId || message.feedbackTarget"
                    :size="uiBtnSize"
                    :type="message.feedbackValue === 1 ? 'success' : 'default'"
                    :aria-pressed="message.feedbackValue === 1"
                    :disabled="message.feedbackPending"
                    plain
                    @click="sendFeedback(message, 1)"
 > {{ t('common.ask.helpful') }}</el-button>
                  <el-button
                    :size="uiBtnSize"
                    :type="message.feedbackValue === -1 ? 'danger' : 'default'"
                    :aria-pressed="message.feedbackValue === -1"
                    :disabled="message.feedbackPending"
                    plain
                    @click="sendFeedback(message, -1)"
 > {{ t('common.ask.inaccurate') }}</el-button>
                </div>
              </template>
            </div>
            <!-- N2: 悬停 (或键盘聚焦) 时出现「复制」; 助手和用户消息都有 -->
            <div v-if="!false && !message.loading && !message.streaming && message.content" class="message-actions">
              <el-button text :size="uiBtnSize" data-testid="aiq-copy" @click="handleCopyMessage(message)">{{ t('common.ask.answer.copy') }}</el-button>
            </div>
          </div>
        </div>

        <!-- Template section - shown when only welcome message exists (no real conversation) -->
        <div v-if="showStarterQuestions" class="template-section">
          <h3 class="template-title">
            <el-icon><Cpu /></el-icon> {{ t('common.ask.templateSelect') }}
          </h3>

          <!-- Category tabs -->
          <div class="template-categories">
            <el-button
              v-for="cat in templateCategories"
              :key="cat"
              :type="selectedCategory === cat ? 'primary' : 'default'"
              :size="uiBtnSize"
              round
              @click="selectedCategory = selectedCategory === cat ? '' : cat"
            >
              {{ t(`common.ask.category.${cat}`) }}
            </el-button>
            <el-button
              v-if="selectedCategory"
              :size="uiBtnSize"
              text
              @click="selectedCategory = ''"
            >
              {{ t('common.ask.allTemplates') }}
            </el-button>
          </div>

          <!-- Template cards grid -->
          <div class="template-grid">
            <button
              v-for="tpl in filteredTemplates"
              :key="tpl.id"
              type="button"
              class="template-card"
              @click="useTemplate(tpl)"
            >
              <div class="template-card-header">
                <el-icon :size="20"><component :is="tpl.icon" /></el-icon>
                <span class="template-label">{{ t(`common.ask.template.${tpl.id}.label`) }}</span>
              </div>
              <p class="template-desc">{{ t(`common.ask.template.${tpl.id}.description`) }}</p>
            </button>
          </div>
        </div>
        </div><!-- /.chat-thread -->
      </div>

      <!-- 快捷问题 (hide when conversation has started to save space) -->
      <div v-if="showStarterQuestions" class="quick-questions" data-tour="ask.examples" :data-tour-data="quickQuestions.length ? 'ready' : 'empty'">
        <span class="label">{{ t('common.ask.quick') }}</span>
        <div class="questions-list">
          <el-button
            v-for="(q, index) in quickQuestions"
            data-tour="ask.example-question"
            :key="index"
            :size="uiBtnSize"
            round
            @click="handleQuickQuestion(q)"
          >
            {{ askPromptLabel(q) }}
          </el-button>
        </div>
      </div>

      <!-- 输入区域 -->
      <div class="input-area" :class="{ 'ai-std-input': !false }" data-testid="aiq-input-area" data-tour="ask.input">
        <el-autocomplete
          data-tour="ask.question"
          data-tour-control="input"
          data-tour-action="type"
          v-model="inputQuery"
          ref="inputRef"
          class="query-autocomplete"
          :size="false ? 'default' : 'large'"
          :fetch-suggestions="fetchAutocomplete"
          :placeholder="queryPlaceholder"
          :aria-label="t('common.ask.input')"
          :disabled="isTyping"
          :trigger-on-focus="true"
          popper-class="query-autocomplete-popper"
          value-key="value"
          clearable
          @keydown="handleKeydown"
          @select="handleSuggestionSelect"
        >
          <template #default="{ item }">
            <div class="suggestion-item">
              <span class="suggestion-text">{{ item.value }}</span>
 <!-- 「秒回」是命中缓存的内部标记 (E1「快速响应」徽标同类): 业务用户不看, ?aiDebug=1 才显示; 餐饮保持原样 -->
 <span v-if="aiDebug || false" class="suggestion-tag"> {{ t('common.ask.instant') }}</span>
            </div>
          </template>
        </el-autocomplete>
        <el-button
          type="primary"
          :icon="Promotion"
          :loading="isTyping"
          :disabled="!inputQuery.trim()"
          @click="handleSendMessage"
        >
          {{ t('common.ask.send') }}
        </el-button>
      </div>

      <!-- 措施③ "猜你想问" 推荐区: 输入框下方. 列出该工厂已物化的模板, 点 chip
           直接命中物化缓存 (0 token, ~230ms). 仅在有已物化模板时展示. -->
      <div v-if="showStarterQuestions && recommendChips.length > 0" class="recommend-area">
        <span class="recommend-label">
          <el-icon><MagicStick /></el-icon> {{ t('common.ask.recommended') }}
        </span>
        <div class="recommend-chips">
          <el-button
            v-for="chip in recommendChips"
            :key="chip.code"
            class="recommend-chip"
            :size="uiBtnSize"
            round
            :type="chip.isRecommended ? 'primary' : 'default'"
            :plain="!chip.isRecommended"
            :disabled="isTyping"
            @click="handleRecommendChip(chip)"
          >
            {{ recommendationLabel(chip) }}
            <!-- 「已物化 N」是缓存命中数, 开发者遥测: 只有 ?aiDebug=1 才显示 -->
            <el-tag
              v-if="aiDebug && chip.materializationCount > 0"
              class="recommend-chip-badge"
              size="small"
              :type="chip.isRecommended ? 'success' : 'info'"
              effect="plain"
              round
            >{{ t('common.ask.materialized', { count: chip.materializationCount }) }}</el-tag>
          </el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.ai-query-page {
  padding: 20px;
  height: calc(100vh - var(--header-height, 64px) - 80px);
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.truncated-retry-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;

  p { margin: 0; }

  .upload-choice {
    height: auto;
    max-width: 100%;
    margin-inline-start: 0;
    overflow-wrap: anywhere;
    white-space: normal;
  }
}

.ai-query-page :deep(:is(.el-button, .el-switch, .el-select__wrapper, .el-segmented__item)),
.message-clarify-actions button {
  min-width: 40px;
  min-height: 40px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 16px;
  flex-shrink: 0;
  flex-wrap: wrap;  // E1 Apr 17 2026: mobile 窄屏 header-left + header-right 换行, 避免标题被挤竖排
  gap: 8px;

  .header-right {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    min-width: 0;
  }

  .header-right :deep(.el-button + .el-button) { margin-inline-start: 0; }
  .data-source-select { width: min(280px, 100%); }

  .header-agent {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 6px;
    .header-agent-avatar { width: 32px; height: 32px; border-radius: 50%; object-fit: cover; }
    .header-agent-name { font-size: 14px; color: var(--el-text-color-secondary); }
  }
  .header-left {
    flex-shrink: 0;
    min-width: 0;  // allow flex child to shrink below content size

    h1 {
      display: flex;
      align-items: center;
      gap: 8px;
      margin: 12px 0 0;
      font-size: 20px;
      font-weight: 600;
      white-space: nowrap;  // 禁止 "AI 智能问答" 4 字竖排换行

      .el-icon {
        color: var(--color-primary);
      }
    }

    .ai-page-subtitle {
      max-width: 72ch;
      margin: 6px 0 0 28px;
      color: var(--el-text-color-secondary, #909399);
      font-size: 12px;
      line-height: 1.55;
    }
  }
}

.restaurant-ai-contract {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
  margin-bottom: 12px;
  padding: 9px 12px;
  color: var(--el-text-color-regular, #606266);
  font-size: 11px;
  background: var(--el-bg-color, #fff);
  border: 1px solid var(--el-border-color-lighter, #e4e7ed);
  border-radius: 9px;
}

.restaurant-ai-contract > span:not(.restaurant-ai-contract__label) {
  padding: 3px 8px;
  background: var(--el-fill-color-light, #f5f7fa);
  border-radius: 999px;
}

.restaurant-ai-contract__label {
  color: var(--color-primary, #1b65a8);
  font-weight: 700;
  letter-spacing: 0.04em;
}

.chat-container {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--el-bg-color, #fff);
  border-radius: 12px;
  border: 1px solid var(--el-border-color-lighter, #e4e7ed);
  box-shadow: 0 10px 30px rgba(12, 25, 41, 0.06);
  overflow: hidden;
}

// 对话历史
.chat-history {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20px;
}

.chat-message {
  display: flex;
  gap: 12px;
  margin-bottom: 24px;

  &.user {
    flex-direction: row-reverse;

    .message-content {
      align-items: flex-end;
    }

    .message-header {
      flex-direction: row-reverse;
    }

    .message-body {
      background: var(--color-primary);
      color: #fff;
      border-radius: 12px 0 12px 12px;
    }

    .message-text {
      color: #fff;
    }
  }

  &.assistant {
    .message-body {
      background: var(--el-fill-color-light, #f5f7fa);
      border-radius: 0 12px 12px 12px;
    }
  }

  .message-avatar {
    width: 40px;
    height: 40px;
    border-radius: 50%;
    background: var(--color-primary);
    display: flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;

    .el-icon {
      font-size: 20px;
      color: #fff;
    }
  }

  &.assistant .message-avatar {
    background: var(--el-color-success, #67C23A);
  }

  .message-content {
    display: flex;
    flex-direction: column;
    max-width: 70%;
  }

  .message-header {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-bottom: 4px;

    .role-name {
      font-size: 13px;
      font-weight: 500;
      color: var(--el-text-color-primary, #303133);
    }

    .message-time {
      font-size: 12px;
      color: var(--el-text-color-secondary, #909399);
    }
  }

  .message-body {
    padding: 12px 16px;
  }

  .message-text {
    font-size: 14px;
    line-height: 1.8;
    color: var(--el-text-color-primary, #303133);
    white-space: pre-wrap;

    // Markdown body styles for assistant messages
    &.markdown-body {
      font-size: 16px;
      line-height: 1.55;
      white-space: normal;

      // 客户反馈 (Sheet 7/21): 大小标题需颜色区分, 快速识别重点。
      :deep(h1), :deep(h2), :deep(h3) { font-weight: 600; }
      :deep(h1), :deep(h2) {
        color: var(--el-color-primary, #2D8B57);
      }
      :deep(h3) { color: var(--el-text-color-primary, #303133); }
      :deep(li) { margin: 0.15em 0; }
      :deep(strong) { font-weight: 600; }
      :deep(code) { background: rgba(0,0,0,0.06); padding: 2px 4px; border-radius: 3px; font-size: 13px; }
      :deep(pre) { background: rgba(0,0,0,0.04); padding: 8px 12px; border-radius: 6px; overflow-x: auto; }
      :deep(blockquote) { border-left: 3px solid var(--color-primary); padding-left: 12px; color: var(--el-text-color-regular, #606266); }
      :deep(th), :deep(td) { border: 1px solid var(--el-border-color, #dcdfe6); padding: 4px 8px; font-size: 13px; }
      :deep(th) { background: var(--el-fill-color-light, #f5f7fa); }
    }

    // Streaming plain text — pre-wrap preserves newlines, no markdown overhead
    // Blinking cursor gives "AI is typing" perception (like Power BI Copilot)
    &.streaming-text {
      white-space: pre-wrap;

      &::after {
        content: '▍';
        display: inline;
        animation: cursor-blink 0.6s steps(2) infinite;
        color: var(--el-color-primary, #2D8B57);
        font-weight: 300;
        margin-left: 1px;
      }
    }
  }

  @keyframes cursor-blink {
    0% { opacity: 1; }
    50% { opacity: 0; }
    100% { opacity: 1; }
  }

  .loading-indicator {
    display: flex;
    align-items: center;
    gap: 8px;
    color: var(--el-text-color-secondary, #909399);

    .el-icon {
      font-size: 16px;
    }

    .sse-warning-hint {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      margin-left: 8px;
      color: var(--el-color-warning, #E6A23C);
      font-size: 12px;
      animation: fade-in 0.3s ease-in;
    }
  }

  .sse-retry-area {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 4px 0;

    .sse-retry-text {
      color: var(--el-text-color-secondary, #909399);
      font-size: 14px;
    }
  }

  @keyframes fade-in {
    from { opacity: 0; }
    to { opacity: 1; }
  }

  .message-insights {
    margin-top: 16px;
    max-width: 500px;
  }

  .message-auto-source {
    margin-top: 8px;
    font-size: 12px;
    color: var(--el-text-color-secondary);
  }

  .message-warning {
    margin-top: 12px;
    max-width: 640px;
    font-size: 13px;
  }

  .chart-export-row {
    margin-top: 10px;
    font-size: 13px;
  }

  .message-chart {
    margin-top: 16px;

    .chart-container {
      height: 250px;
      width: 100%;
      min-width: 0;
    }

    .chart-container.dense-date-chart {
      height: 330px;
    }

    &.structured-chart {
      margin-top: 0;

      :deep(:is(.chart-insight-loading, .chart-insight-implication, .chart-insight-suggestion, .feedback-ack)) {
        font-size: 13px;
      }

      .chart-container {
        height: 390px;
        min-width: 0;

        @container (max-width: 420px) {
          height: 330px;
        }
      }
    }

    &.compact-series .chart-container {
      height: 190px;

      @container (max-width: 420px) {
        height: 280px;
      }
    }
  }

  /* P1 (2026-06-02): expandable 字段说明 / 怎么看这张图 block. */
  .owner-chart-guide {
    margin-top: 10px;
    padding: 10px 12px;
    border-left: 3px solid #2d8b57;
    background: #f4fbf7;
    color: #303133;
    font-size: 13px;
    line-height: 1.65;
  }

  .message-depth-block {
    margin-top: 8px;
  }
  .depth-toggle {
    font-size: 12px;
  }
  .depth-content {
    margin-top: 6px;
    padding: 8px 12px;
    background: #f5f7fa;
    border-radius: 6px;
    font-size: 13px;
    line-height: 1.6;
  }
  .depth-chart-guide {
    margin-bottom: 6px;
    color: #303133;
  }
  .depth-glossary dt {
    font-weight: 600;
    color: #303133;
    margin-top: 4px;
  }
  .depth-glossary dd {
    margin: 0 0 4px 0;
    color: #606266;
  }

  .message-table {
    margin-top: 16px;
    max-width: 500px;
  }

  // Fix 3 (Apr 23 2026): deep-analysis CTA after template answers
  .message-deep-analysis {
    display: flex;
    gap: 8px;
    margin-top: 12px;
    flex-wrap: wrap;
  }

  .message-clarify-actions {
    display: flex;
    flex-direction: column;
    gap: 8px;
    width: 100%;
    margin-top: 12px;
    .clarify-action-btn {
      width: 100%;
      min-height: 48px;
      padding: 10px 16px;
      text-align: left;
      font-size: 15px;
      color: var(--el-text-color-primary);
      background: var(--el-fill-color-lighter);
      border: 1px solid var(--el-border-color);
      border-radius: 12px;
      cursor: pointer;
      &:hover { border-color: var(--el-color-primary); }
    }
  }
  .message-related-followups {
    display: flex;
    gap: 6px;
    margin-top: 10px;
    flex-wrap: wrap;
    align-items: center;

    .related-label {
      font-size: 12px;
      color: var(--el-text-color-secondary, #909399);
      margin-right: 4px;
    }
  }

  // Phase 1 (Apr 23 2026): feedback for LLM answers
  .message-feedback {
    display: flex;
    gap: 8px;
    margin-top: 12px;
    align-items: center;
    flex-wrap: wrap;

    .el-button {
      min-height: 44px;
      margin-inline-start: 0;
    }

    .feedback-label {
      font-size: 12px;
      color: var(--el-text-color-secondary);
    }
  }
}

// ── AI 对话标准 (docs/ux/ai-chat-standard.md §3, 桌面 1440 宽) ──────────────
// 只作用于 .chat-history.ai-std (= 非餐饮租户); 上面 .chat-message 的原样式不动, 餐饮租户继续用它。
.chat-history.ai-std {
  // T1: 对话区一套系统字体栈 (⛔ 不改全局 --font-family)
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;

  // L1: 消息列居中, 最宽 768px, 不铺满 1440
  .chat-thread {
    max-width: 768px;
    margin: 0 auto;
  }

  .template-section {
    padding-left: 0;
    padding-right: 0;
  }

  .template-label {
    font-size: 16px;
  }

  .template-desc {
    font-size: 13px;
  }

  .chat-message {
    gap: 0;

    :deep(.chart-insight-container) { border-inline-start: 0; }

    .message-content {
      min-width: 0;
    }

    // L1: 助手消息无头像、无气泡 —— 正文直接排在页面上
    &.assistant {
      display: block;

      .message-content {
        width: 100%;
        max-width: 100%;
      }

      .message-body {
        padding: 0;
        background: transparent;
        box-shadow: none;
        border: 0;
        border-radius: 0;
      }
    }

    // L2: 只有用户消息是浅色气泡, 靠右, 最宽 min(70%, 560px), 圆角 12, 内边距 10px 12px
    &.user {
      margin-bottom: 8px;

      .message-content {
        max-width: min(70%, 560px);
      }

      .message-body {
        padding: 10px 12px;
        background: var(--el-fill-color, #f0f2f5);
        color: var(--el-text-color-primary, #303133);
        border-radius: 12px;
      }

      .message-text {
        color: var(--el-text-color-primary, #303133);
      }
    }

    // T2 / T4: 正文 16px, 行高 1.6, 字距 0; 标题 18-20px
    .message-text {
      font-size: 16px;
      line-height: 1.6;
      letter-spacing: 0;

      &.markdown-body {
        :deep(h1) { font-size: 20px; }
        :deep(h2) { font-size: 18px; }
        :deep(h3) { font-size: 18px; }
        :deep(code) { font-size: 13px; }
        :deep(th), :deep(td) { font-size: 13px; }
      }
    }

    .sse-retry-area .sse-retry-text {
      font-size: 16px;
    }

    // L5 / G1: 结果表格占满正文列
    .message-table {
      max-width: 100%;
    }

    // N2: 悬停 / 键盘聚焦时出现「复制」
    .message-actions {
      display: flex;
      min-height: 32px;
      opacity: 0;
      transition: opacity 0.15s ease;
    }

    &.user .message-actions {
      justify-content: flex-end;
    }

    &:hover .message-actions,
    &:focus-within .message-actions {
      opacity: 1;
    }
  }

  // W1: 骨架屏 —— 3 条, 高 14, 圆角 5, 1.5s 闪烁
  .loading-skeleton {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 4px 0;
  }

  .skeleton-bar {
    display: block;
    height: 14px;
    border-radius: 5px;
    background: linear-gradient(
      90deg,
      var(--el-fill-color, #f0f2f5) 25%,
      var(--el-fill-color-darker, #e6e8eb) 37%,
      var(--el-fill-color, #f0f2f5) 63%
    );
    background-size: 400% 100%;
    animation: aiq-skeleton-shimmer 1.5s ease-in-out infinite;
  }

  .skeleton-caption {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 4px;
    font-size: 13px;
    color: var(--el-text-color-secondary, #909399);
  }
}

@keyframes aiq-skeleton-shimmer {
  0% { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}

// S4: 输入框圆角 8、单行高 40-44、最高 200、内边距 12、正文 16px
.input-area.ai-std-input {
  .query-autocomplete {
    :deep(.el-input__wrapper) {
      min-height: 40px;
      max-height: 200px;
      padding: 1px 12px;
      border-radius: 8px;
    }

    :deep(.el-input__inner) {
      font-size: 16px;
    }
  }
}

// 快捷问题
.quick-questions {
  padding: 12px 20px;
  border-top: 1px solid var(--el-border-color-light, #ebeef5);
  background: var(--el-fill-color-lighter, #fafafa);

  .label {
    font-size: 13px;
    color: var(--el-text-color-secondary, #909399);
    margin-right: 12px;
  }

  .questions-list {
    display: inline-flex;
    flex-wrap: wrap;
    gap: 8px;
  }

  &--restaurant {
    padding: 14px 20px 12px;
    background: #fbfcfd;

    .restaurant-question-head {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 10px;

      .label {
        display: block;
        margin: 0 0 2px;
        color: var(--el-text-color-primary, #303133);
        font-size: 14px;
        font-weight: 600;
      }

      p {
        margin: 0;
        color: var(--el-text-color-secondary, #909399);
        font-size: 12px;
        line-height: 1.5;
      }

      .el-button {
        flex-shrink: 0;
      }
    }

    .restaurant-primary-questions {
      display: grid;
      grid-template-columns: repeat(4, minmax(0, 1fr));
      gap: 8px;
      margin-bottom: 8px;

      .el-button {
        width: 100%;
        min-height: 34px;
        margin-left: 0;
        border-radius: 8px;
        white-space: normal;
        line-height: 1.35;
        transition: color 160ms ease, border-color 160ms ease, background-color 160ms ease;
      }
    }

    .questions-grouped {
      padding-top: 10px;
      border-top: 1px dashed var(--el-border-color-light, #e4e7ed);
    }
  }

  // P1-B: grouped layout for restaurant tenants
  &--grouped {
    padding-bottom: 16px;

    .label {
      display: block;
      margin-bottom: 10px;
      font-size: 13px;
      font-weight: 500;
      color: var(--el-text-color-secondary, #909399);
    }

    .questions-grouped {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .questions-group {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;

      .group-label {
        font-size: 12px;
        color: var(--el-text-color-placeholder, #c0c4cc);
        font-weight: 600;
        min-width: 52px;
        text-align: right;
        padding-right: 4px;
        flex-shrink: 0;
      }
    }
  }
}

// 输入区域
.input-area {
  display: flex;
  gap: 12px;
  padding: 16px 20px;
  border-top: 1px solid var(--el-border-color-lighter, #ebeef5);
  background: var(--el-bg-color, #fff);

  .query-autocomplete {
    flex: 1;
    min-width: 0;

    :deep(.el-input__wrapper) {
      border-radius: 8px;
    }
  }

  :deep(.el-textarea) {
    flex: 1;

    .el-textarea__inner {
      resize: none;
      border-radius: 8px;
    }
  }

  .el-button {
    align-self: flex-end;
    height: 40px;
    padding: 0 24px;
  }
}

// 措施③ "猜你想问" 推荐区
.recommend-area {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 10px 20px 14px;
  background: var(--el-bg-color, #fff);

  .recommend-label {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    font-size: 13px;
    color: var(--el-text-color-secondary, #909399);
    white-space: nowrap;
    padding-top: 4px;
  }

  .recommend-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }

  .recommend-chip {
    display: inline-flex;
    align-items: center;

    .recommend-chip-badge {
      margin-left: 6px;
      transform: scale(0.85);
    }
  }
}

// 分析模板
.template-section {
  padding: 20px;
}

.template-title {
  margin: 0 0 16px;
  color: #303133;
  font-size: 18px;
  display: flex;
  align-items: center;
  gap: 6px;

  .el-icon {
    color: var(--color-primary);
  }
}

.template-categories {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.template-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
  gap: 12px;
}

.template-card {
  text-align: start;
  padding: 16px;
  background: var(--el-bg-color, #fff);
  border: 1px solid var(--el-border-color-light, #e4e7ed);
  border-radius: 8px;
  cursor: pointer;
  transition: transform 180ms ease, border-color 180ms ease, box-shadow 180ms ease;

  &:hover {
    border-color: var(--el-color-primary, #2D8B57);
    box-shadow: 0 4px 12px rgba(45, 139, 87, 0.15);
    transform: translateY(-2px);
  }
}

.template-card-header {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  color: var(--el-text-color-primary, #303133);
  font-weight: 600;
}

.template-label {
  font-size: 14px;
}

.template-desc {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary, #909399);
  line-height: 1.5;
}

// 响应式
@media (max-width: 768px) {
  .ai-query-page {
    padding: 12px;
    height: calc(100dvh - var(--header-height, 56px) - 24px);
  }

  .page-header {
    flex-direction: column;
    align-items: stretch;

    .header-left h1 {
      font-size: 18px;
      margin: 0;
    }

    .header-right {
      width: 100%;
    }

    .header-left .ai-page-subtitle {
      margin-left: 0;
    }
  }

  .chat-message {
    .message-content {
      max-width: 90%;
    }
  }

  .quick-questions, .recommend-area {
    padding: 4px 12px;
    min-width: 0;

    .questions-list, .recommend-chips {
      display: flex;
      // B109: 375 宽下推荐问句原来是一行横滑、第二个被右边裁掉；改成换行，不再横向滚动。
      flex-wrap: wrap;
      gap: 8px;
      min-width: 0;
      overflow-x: visible;
      padding: 3px;
    }

    :deep(.el-button) {
      flex: 0 1 auto;
      max-width: 100%;
      height: auto;
      min-height: 32px;
      margin-inline-start: 0;
      white-space: normal;
      text-align: start;
    }
  }

  .quick-questions--restaurant {
    .restaurant-question-head {
      flex-direction: column;
      gap: 6px;
    }

    .restaurant-primary-questions {
      grid-template-columns: 1fr;
    }
  }

  .template-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 540px) {
  .quick-questions, .recommend-area {
    .questions-list, .recommend-chips {
      display: grid;
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 6px;
      padding-inline: 0;
    }

    :deep(.el-button) {
      min-width: 0;
      padding: 6px 4px;
      border-radius: 10px;
      line-height: 1.35;
      text-align: center;
      text-wrap: balance;
      overflow-wrap: anywhere;
    }
  }

  .ai-query-page {
    height: auto;
    min-height: calc(100dvh - var(--header-height, 56px) - 70px);
  }

  .page-header {
    margin-bottom: 8px;
    .header-agent { display: none; }
    .data-source-select { width: 100%; }
    .header-right { gap: 4px 8px; }
    .header-right :deep(.el-button) { padding-inline: 8px; }
  }

  .chat-history {
    min-height: calc(55dvh + 1px);
    padding: 12px 16px;
    flex-basis: calc(55dvh + 1px);
  }

  .chat-container { overflow: clip; }
  .input-area { gap: 8px; padding: 6px 12px; }
  .input-area .el-button { padding-inline: 10px; }
  .ai-mode-hint, .quick-questions .label, .recommend-area .recommend-label {
    position: absolute;
    clip-path: inset(50%);
    width: 1px;
    height: 1px;
    overflow: hidden;
  }

  .chat-message .message-related-followups {
    flex-wrap: nowrap;
    overflow-x: auto;
    padding: 3px;
    :deep(.el-button) { flex: 0 0 auto; margin-inline-start: 0; }
  }

  .chat-history.ai-std .chat-message .message-actions { opacity: 1; }
  .message-text.markdown-body :deep(table) {
    display: block;
    max-width: 100%;
    overflow-x: auto;
  }
  .message-text.markdown-body :deep(:is(th, td)) { min-width: 5rem; }
}

@media (prefers-reduced-motion: reduce) {
  .quick-questions--restaurant .restaurant-primary-questions .el-button,
  .template-card { transition: none; }

  // W1: 「减少动态效果」时骨架屏静止
  .chat-history.ai-std .skeleton-bar { animation: none; }
}

// ── AI 读写分离 (2026-07-23) ──────────────────────────────────────────
.ai-mode-tabs {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  :deep(.el-segmented__item-label) { overflow: visible; }
}

.ai-mode-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.restaurant-context-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin: -4px 0 12px;
  padding: 8px 12px;
  border: 1px solid var(--el-color-primary-light-7);
  border-radius: 8px;
  background: var(--el-color-primary-light-9);
  color: var(--el-text-color-regular);
  font-size: 12px;
}

.restaurant-context-label {
  color: var(--el-color-primary);
  font-weight: 600;
}

.restaurant-context-retention {
  color: var(--el-text-color-secondary);
}

.read-blocked-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 12px;
  max-width: 560px;
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: 8px;
  background: var(--el-color-warning-light-9);
}

.read-blocked-message {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--el-color-warning-dark-2);
}

.read-blocked-readonly {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>

<style lang="scss">
.query-autocomplete-popper {
  .suggestion-item {
    display: flex;
    align-items: center;
    justify-content: space-between;
    line-height: 1.4;
    padding: 2px 0;
  }
  .suggestion-text {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .suggestion-tag {
    font-size: 12px;
    color: #67c23a;
    margin-left: 12px;
    flex-shrink: 0;
  }
}
</style>
