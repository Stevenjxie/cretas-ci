'use strict';

const { FACTORY_ANALYSIS_PATH } = require('./factory-analysis-scope');

const { pathnameOf, splitUrl } = require('../core/url-utils');

const AUTH_REQUESTS = [
  {
    id: 'ui-login',
    method: 'POST',
    path: /^\/api\/mobile\/auth\/unified-login\/?$/,
  },
];

function isPositiveInteger(value) {
  return Number.isSafeInteger(value) && value > 0;
}

function isRecord(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function boundedReadContext(value) {
  if (!isRecord(value) || Object.keys(value).length > 32) return false;
  try {
    return new TextEncoder().encode(JSON.stringify(value)).length <= 8192;
  } catch {
    return false;
  }
}

const LEGACY_READ_INTENTS_WITHOUT_SESSION = new Set([
  'ADDITIVE_COMPLIANCE_QUALITY',
  'CUSTOMER_QUALITY_STANDARD',
  'HACCP_STATUS_QUERY',
  'INCOME_STATEMENT_QUERY',
  'PRODUCTION_DEMAND_QUERY',
  'QUALITY_CHIEF_WORKDESK',
  'SPRINT10_SHIPMENT_PENDING_TODAY',
]);

/**
 * The shared workdesk recognizer always sends this exact READ envelope. Keep
 * this contract separate from the older intent fixtures below: those fixtures
 * deliberately cover legacy mount queries that predate the mode/session
 * fields, while this entry must never make a write or preview look read-only.
 */
function workdeskIntentReadBodyMatches(body) {
  if (!isRecord(body) || body.mode !== 'READ' || typeof body.userInput !== 'string'
    || !body.userInput.trim() || body.userInput.length > 1000
    || (Object.hasOwn(body, 'sessionId')
      && (typeof body.sessionId !== 'string' || !body.sessionId.trim() || body.sessionId.length > 128))) {
    return false;
  }
  const allowedKeys = new Set(['mode', 'userInput', 'sessionId', 'context', 'parameters', 'intentCode']);
  if (Object.keys(body).some((key) => !allowedKeys.has(key))) return false;
  if (!Object.hasOwn(body, 'sessionId')
    && !LEGACY_READ_INTENTS_WITHOUT_SESSION.has(body.intentCode)
    && body.userInput !== '今天 HACCP 监控全通过吗?') return false;
  if (Object.hasOwn(body, 'context') && !boundedReadContext(body.context)) return false;
  if (Object.hasOwn(body, 'parameters') && !boundedReadContext(body.parameters)) return false;
  if (Object.hasOwn(body, 'intentCode')
    && (typeof body.intentCode !== 'string' || !body.intentCode.trim() || body.intentCode.length > 128)) return false;
  return true;
}

function isoDateTimestamp(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value) || value.length !== 10) return NaN;
  const timestamp = Date.parse(value);
  return value.startsWith('0000') || !Number.isFinite(timestamp)
    || new Date(timestamp).toISOString().slice(0, 10) !== value ? NaN : timestamp;
}

function pointFocusValueMatches(value) {
  if (typeof value !== 'number' && typeof value !== 'string') return false;
  const text = String(value).trim();
  const decimal = /^[+-]?(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?$/.exec(text);
  if (!decimal || !(decimal[1] || decimal[2]) || !Number.isFinite(Number(text))) return false;
  const fraction = decimal[2] || '';
  const coefficient = (decimal[1] + fraction).replace(/^0+/, '');
  const significant = coefficient.replace(/0+$/, '');
  const exponent = Number(decimal[3] || 0);
  if (!Number.isSafeInteger(exponent)) return false;
  if (!significant) return true;
  // Count decimal positions without rounding the wire value to a JS number.
  const scale = fraction.length - exponent - (coefficient.length - significant.length);
  return Math.max(significant.length, scale, significant.length - scale) <= 24;
}

function factoryAnalysisPointFocusMatches(point) {
  if (!isRecord(point)) return false;
  const required = ['metric', 'date', 'process', 'unit', 'value'];
  const allowed = [...required, 'comparisonStart', 'comparisonEnd'];
  if (!required.every(key => Object.hasOwn(point, key)) || Object.keys(point).some(key => !allowed.includes(key))) return false;
  if (!['good', 'defect_rate'].includes(point.metric)) return false;
  if (typeof point.process !== 'string' || !point.process.trim() || point.process.length > 200
    || typeof point.unit !== 'string' || !point.unit.trim() || point.unit.length > 40
    || !pointFocusValueMatches(point.value)) return false;
  const day = isoDateTimestamp(point.date);
  if (!Number.isFinite(day) || point.date < '2000-01-01' || point.date > '2100-12-31') return false;
  if (!Object.hasOwn(point, 'comparisonStart') && !Object.hasOwn(point, 'comparisonEnd')) return true;
  const start = isoDateTimestamp(point.comparisonStart);
  const end = isoDateTimestamp(point.comparisonEnd);
  return start <= day && day <= end && end - start < 366 * 86_400_000;
}

function factoryAnalysisBodyMatches(body) {
  if (!body || typeof body !== 'object' || typeof body.question !== 'string'
    || !body.question.trim() || body.question.length > 1000) return false;
  const keys = Object.keys(body).sort();
  if (keys.length === 3 && keys[0] === 'pointFocus' && keys[1] === 'question' && keys[2] === 'source') {
    return body.source === 'business' && factoryAnalysisPointFocusMatches(body.pointFocus);
  }
  const followupKeys = ['contextId', 'question'];
  if (keys.length === followupKeys.length && keys.every((key, index) => key === followupKeys[index])) {
    return typeof body.contextId === 'string' && body.contextId.length > 0 && body.contextId.length <= 128;
  }
  const clarificationKeys = ['analysisSubject', 'contextId', 'question'];
  if (keys.length === clarificationKeys.length && keys.every((key, index) => key === clarificationKeys[index])) {
    return typeof body.contextId === 'string' && body.contextId.length > 0 && body.contextId.length <= 128
      && typeof body.analysisSubject === 'string' && body.analysisSubject.trim().length > 0
      && body.analysisSubject.length <= 200;
  }
  const requiredInitial = ['analysisSubject', 'endMonth', 'periodType', 'question', 'source', 'startMonth', 'year'];
  if (!requiredInitial.every((key) => keys.includes(key))) return false;
  const allowedInitial = new Set([...requiredInitial, 'uploadId', 'inspectionUploadId', 'costUploadId']);
  if (keys.some((key) => !allowedInitial.has(key))) return false;
  if (body.source !== 'business' && body.source !== 'upload') return false;
  if (!Number.isSafeInteger(body.year) || body.year < 2000 || body.year > 2100) return false;
  if (!['all', 'year', 'month_range'].includes(body.periodType)) return false;
  if (!Number.isInteger(body.startMonth) || body.startMonth < 1 || body.startMonth > 12
    || !Number.isInteger(body.endMonth) || body.endMonth < body.startMonth || body.endMonth > 12) return false;
  if (body.analysisSubject !== null && (typeof body.analysisSubject !== 'string' || body.analysisSubject.length > 200)) return false;
  if (body.source === 'upload') {
    if (!keys.includes('uploadId') || !isPositiveInteger(body.uploadId)) return false;
    const hasInspection = keys.includes('inspectionUploadId');
    const hasCost = keys.includes('costUploadId');
    if (hasInspection !== hasCost) return false;
    return !hasInspection || (isPositiveInteger(body.inspectionUploadId) && isPositiveInteger(body.costUploadId)
      && new Set([body.uploadId, body.inspectionUploadId, body.costUploadId]).size === 3);
  }
  return !keys.includes('uploadId') && !keys.includes('inspectionUploadId') && !keys.includes('costUploadId');
}

function chartInsightReadonlyPost(baseUrl, isActiveScenario, getResponseFactoryId) {
  const origin = splitUrl(baseUrl).origin;
  return {
    id: 'smartbi-chart-insight',
    method: 'POST',
    // The Web Admin gateway strips /smartbi-api before forwarding to Python.
    path: /^\/smartbi-api\/api\/smartbi\/chart-insight$/u,
    bodyMatches(body, url) {
      const factoryId = getResponseFactoryId();
      return isActiveScenario() && splitUrl(url).origin === origin
        && typeof factoryId === 'string' && factoryId.length > 0 && !/^LSMDEMO/iu.test(factoryId)
        && isRecord(body) && Object.hasOwn(body, 'factory_id') && body.factory_id === factoryId;
    },
    rationale: 'Chart insights only: same-tenant derived cache/corpus upsert and tenant LLM quota usage. No business mutation.',
  };
}

// Every entry must point to a server contract that is query-only. Do not add
// generic prefixes. AI chat is deliberately absent; only the bounded READ
// workdesk envelope below is allowed through the mutation guard.
const READONLY_POST_WHITELIST = [
  {
    id: 'proposal-comparison-evaluate',
    method: 'POST',
    path: /^\/api\/mobile\/[A-Za-z0-9_-]{1,64}\/proposal-comparisons\/evaluate\/?$/,
    bodyMatches: proposalComparisonBodyMatches,
    rationale: 'PR1509 typed pure supplied-facts comparison; no business reads/writes, execution, reservation, Tool or approval. Strict bounded body only.',
  },
  {
    id: 'smartbi-factory-analysis',
    method: 'POST',
    path: FACTORY_ANALYSIS_PATH,
    bodyMatches: factoryAnalysisBodyMatches,
    rationale: 'Root-approved Java factory analysis contract; authenticated planner reads existing tenant-qualified chart facts and returns no business mutation.',
  },
  {
    id: 'smartbi-factory-details',
    method: 'POST',
    path: /^\/smartbi-api\/api\/smartbi\/financial-dashboard\/factory-details\/?$/,
    rationale: 'Read-only tenant-qualified original-row details from a short-lived server snapshot.',
  },
  {
    id: 'smartbi-factory-recommendations',
    method: 'POST',
    path: /^\/smartbi-api\/api\/smartbi\/financial-dashboard\/factory-recommendations\/?$/,
    rationale: 'Read-only tenant-qualified metrics and bounded chart ranking; handler performs no business writes.',
  },
  {
    id: 'smartbi-factory-document-export',
    method: 'POST',
    path: /^\/smartbi-api\/api\/smartbi\/financial-dashboard\/export-(?:excel|pdf|ppt)\/?$/,
    rationale: 'Pure in-memory document generation from supplied qualified chart snapshots; no database writes.',
  },
  {
    id: 'purchase-order-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/purchaseOrder\/?$/,
    rationale: 'Query-only list summary for purchase order rows.',
  },
  {
    id: 'sales-order-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/salesOrder\/?$/,
    rationale: 'Query-only list summary for sales order rows.',
  },
  {
    id: 'production-plan-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/productionPlan\/?$/,
    rationale: 'Query-only list summary for production plan rows.',
  },
  {
    id: 'internal-transfer-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/internalTransfer\/?$/,
    rationale: 'Query-only list summary for internal transfer rows.',
  },
  {
    // 2026-08-28 菜单巡检抓到: /hr/attendance 一加载就发这个 POST, 被写入护栏拦下,
    // 报成 WRITE_ON_LOAD。查下来它是**读性质**的 —— 后端 DemoReadOnlyInterceptor 把
    // `/list-summary/` 整个前缀标注为「列表底部合计/一表一分析上下文 (读性质 POST)」,
    // 与上面四条同一个 ListSummaryController。⇒ 缺的是白名单条目, 不是产品缺陷。
    // ⛔ 仍然逐个实体登记, 不写成 `list-summary/.*` 通配 —— 通配会让将来某个
    //    写形态的 entityType 悄悄溜进只读跑批。
    id: 'attendance-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/attendance\/?$/,
    rationale: 'Query-only list summary for attendance rows.',
  },
  {
    // 2026-08-28 菜单巡检抓到: /smart-bi/data-completeness 一加载就发这个 POST。
    // 逐行看过实现 (backend/python/client_requirement/completeness_calculator.py:333):
    // 它只 compute 并返回, **整个文件 0 处 INSERT/UPDATE/DELETE/commit**。
    // 用 POST 只是因为要带 entity_types 列表, 不是因为它写数据。
    id: 'client-requirement-completeness-compute',
    method: 'POST',
    path: /^\/smartbi-api\/api\/client-requirement\/completeness\/compute\/?$/,
    rationale: 'Query-only completeness computation; the handler performs no writes.',
  },
  {
    id: 'inventory-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/inventory\/?$/,
    rationale: 'Query-only list summary for inventory rows.',
  },
  {
    id: 'shipment-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/shipment\/?$/,
    rationale: 'Query-only list summary for shipment rows.',
  },
  {
    id: 'return-order-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/returnOrder\/?$/,
    rationale: 'Query-only list summary for return-order rows.',
  },
  {
    id: 'quality-inspection-list-summary',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/list-summary\/qualityInspection\/?$/,
    rationale: 'Query-only list summary for quality-inspection rows.',
  },
  {
    id: 'workflow-resolve-by-outputs',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/product-process-workflows\/resolve-by-outputs\/?$/,
    rationale: 'Read-only workflow resolution; backend service is @Transactional(readOnly = true).',
  },
  {
    id: 'attachment-chip-counts',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/attachments\/batch-3chip-counts\/?$/,
    rationale: 'Batch query for attachment counts; no attachment mutation.',
  },
  {
    id: 'indicator-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'INDICATOR_QUERY'
      && typeof body.userInput === 'string'
      && body.userInput.startsWith('查询指标 ')
      && body.skipSlotFilling === true
      && typeof body.sessionId === 'string'
      && body.sessionId.startsWith('indicator-card-')
      && body.context
      && typeof body.context.indicator_code === 'string'
      && body.context.indicator_code.length > 0
      && Object.keys(body.context).length === 1
      && Object.keys(body).length === 5
    ),
    rationale: 'Read-only indicator lookup with an explicit non-tool-writing intent contract.',
  },
  {
    id: 'purchaser-weekly-plan-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'PURCHASER_WEEKLY_PLAN'
      && body.userInput === '下周采购什么?'
      && Object.keys(body).length === 2
    ),
    rationale: 'Purchaser workdesk mount query mapped to the read-only stock_alert tool.',
  },
  {
    id: 'sales-forecast-7day-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'SALES_FORECAST_7DAY'
      && body.userInput === '7 天销售预测'
      && Object.keys(body).length === 2
    ),
    rationale: 'Purchaser workdesk read-only seven-day demand forecast.',
  },
  {
    id: 'price-history-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'PRICE_HISTORY_QUERY'
      && typeof body.userInput === 'string'
      && body.userInput.endsWith(' 价格历史')
      && body.parameters
      && typeof body.parameters.materialTypeId === 'string'
      && body.parameters.materialTypeId.length > 0
      && body.parameters.monthsBack === 6
      && Object.keys(body.parameters).length === 2
      && Object.keys(body).length === 3
    ),
    rationale: 'Purchaser workdesk read-only material price history lookup.',
  },
  {
    id: 'material-today-receiving-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'MATERIAL_TODAY_RECEIVING_QUERY'
      && body.userInput === '今天要收什么货?'
      && Object.keys(body).length === 2
    ),
    rationale: 'Warehouse workdesk read-only receiving list mounted query.',
  },
  {
    id: 'material-disposal-recommendation-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'MATERIAL_DISPOSAL_RECOMMENDATION'
      && body.userInput === '临期物料建议'
      && Object.keys(body).length === 2
    ),
    rationale: 'Warehouse workdesk read-only expiring-material recommendation query.',
  },
  {
    id: 'receive-quality-check-today-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'RECEIVE_QUALITY_CHECK_TODAY'
      && body.userInput === '今日待质检批次'
      && Object.keys(body).length === 2
    ),
    rationale: 'Warehouse workdesk read-only pending-quality-check query.',
  },
  {
    id: 'daily-customer-followup-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'DAILY_CUSTOMER_FOLLOWUP'
      && body.userInput === '今天该跟谁?'
      && Object.keys(body).length === 2
    ),
    rationale: 'Sales workdesk read-only daily customer follow-up query.',
  },
  {
    id: 'shipment-pending-today-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'SPRINT10_SHIPMENT_PENDING_TODAY'
      && body.userInput === '今日 SO 待发'
      && body.parameters
      && Object.keys(body.parameters).length === 0
      && Object.keys(body).length === 3
    ),
    rationale: 'Sales workdesk read-only pending-shipment query mode.',
  },
  {
    id: 'production-demand-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'PRODUCTION_DEMAND_QUERY'
      && body.userInput === '今天要起产什么?'
      && Object.keys(body).length === 2
    ),
    rationale: 'Production-manager workdesk read-only production-demand query.',
  },
  {
    id: 'quality-chief-workdesk-query',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: (body) => Boolean(
      body
      && body.intentCode === 'QUALITY_CHIEF_WORKDESK'
      && body.userInput === '今天哪些批次待放行?'
      && Object.keys(body).length === 2
    ),
    rationale: 'Quality-chief workdesk read-only pending-release query.',
  },
  {
    id: 'workdesk-intent-read-session',
    method: 'POST',
    path: /^\/api\/mobile\/[^/]+\/ai-intents\/execute\/?$/,
    bodyMatches: workdeskIntentReadBodyMatches,
    rationale: 'Bounded useWorkdeskIntent READ session; only mode/userInput/sessionId/context/parameters/intentCode are accepted.',
  },
  {
    id: 'smartbi-chart-smart-recommend',
    method: 'POST',
    path: /^\/smartbi-api\/api\/chart\/smart-recommend\/?$/,
    rationale: 'Read-only SmartBI chart recommendation over supplied data.',
  },
  {
    id: 'smartbi-chart-recommend',
    method: 'POST',
    path: /^\/smartbi-api\/api\/chart\/recommend\/?$/,
    rationale: 'Read-only SmartBI heuristic chart recommendation.',
  },
  {
    id: 'smartbi-chart-batch',
    method: 'POST',
    path: /^\/smartbi-api\/api\/chart\/batch\/?$/,
    rationale: 'Read-only SmartBI batch chart configuration build.',
  },
  {
    id: 'smartbi-chart-build',
    method: 'POST',
    path: /^\/smartbi-api\/api\/chart\/build\/?$/,
    rationale: 'Read-only SmartBI chart configuration build.',
  },
  {
    id: 'smartbi-insight-quick-summary',
    method: 'POST',
    path: /^\/smartbi-api\/api\/insight\/quick-summary\/?$/,
    rationale: 'Read-only SmartBI statistical summary.',
  },
  {
    id: 'smartbi-insight-generate',
    method: 'POST',
    path: /^\/smartbi-api\/api\/insight\/generate\/?$/,
    rationale: 'Read-only SmartBI insight generation.',
  },
  {
    id: 'smartbi-insight-generate-stream',
    method: 'POST',
    path: /^\/smartbi-api\/api\/insight\/generate-stream\/?$/,
    rationale: 'Read-only SmartBI streaming insight generation.',
  },
];

function matchesEntry(entry, method, url, body = null) {
  return entry.method === method.toUpperCase()
    && entry.path.test(pathnameOf(url))
    && (!entry.bodyMatches || entry.bodyMatches(body, url));
}

function findAuthRequest(method, url) {
  return AUTH_REQUESTS.find((entry) => matchesEntry(entry, method, url)) || null;
}

function findReadonlyPost(method, url, entries = READONLY_POST_WHITELIST, body = null) {
  return entries.find((entry) => matchesEntry(entry, method, url, body)) || null;
}

module.exports = {
  AUTH_REQUESTS,
  READONLY_POST_WHITELIST,
  matchesEntry,
  findAuthRequest,
  findReadonlyPost,
  proposalComparisonBodyMatches,
  workdeskIntentReadBodyMatches,
  chartInsightReadonlyPost,
};

function proposalComparisonBodyMatches(body) {
  const exact = (value, keys) => value && typeof value === 'object' && !Array.isArray(value)
    && Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key));
  const text = (value, max) => typeof value === 'string' && value.trim().length > 0 && value.length <= max;
  const unit = value => ['PERSON_HOUR', 'MACHINE_HOUR'].includes(value);
  const amount = value => value === null || (typeof value === 'number' && Number.isFinite(value)
    && value >= 0 && value < 1e12);
  const time = value => typeof value === 'string' && value.length <= 64
    && /T.*(?:Z|[+-]\d\d:\d\d)$/.test(value) && Number.isFinite(Date.parse(value));
  const common = value => text(value.comparisonBasisId, 64) && typeof value.currency === 'string'
    && /^[A-Z]{3}$/.test(value.currency)
    && text(value.costUnit, 32) && unit(value.resourceUnit);
  if (!exact(body, ['comparisonBasisId', 'currency', 'costUnit', 'resourceUnit', 'windowStart',
    'windowEnd', 'requiredBy', 'availableResource', 'candidates']) || !common(body)
    || !time(body.windowStart) || !time(body.windowEnd)
    || !(body.requiredBy === null || time(body.requiredBy)) || !amount(body.availableResource)
    || !Array.isArray(body.candidates) || body.candidates.length < 2 || body.candidates.length > 20) return false;
  return body.candidates.every(candidate => exact(candidate, ['id', 'comparisonBasisId', 'currency',
    'costUnit', 'resourceUnit', 'cost', 'completionTime', 'requiredResource'])
    && typeof candidate.id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(candidate.id)
    && common(candidate) && amount(candidate.cost) && amount(candidate.requiredResource)
    && (candidate.completionTime === null || time(candidate.completionTime)));
}
