'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { classifyMutation } = require('../core/mutation-guard');
const { workdeskIntentReadBodyMatches } = require('../config/readonly-post-whitelist');

test('allows only exact authentication and documented query POST contracts', () => {
  assert.equal(classifyMutation('GET', 'https://admin.example/api/mobile/F006/skus').kind, 'safe-method');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/auth/unified-login').kind, 'auth');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/purchaseOrder').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/smartbi/financial-dashboard/factory-details').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/internalTransfer').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/inventory').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/shipment').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/returnOrder').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/qualityInspection').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/product-process-workflows/resolve-by-outputs').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/chart/smart-recommend').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/chart/recommend').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/chart/batch').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/chart/build').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/insight/quick-summary').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/insight/generate').kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/insight/generate-stream').kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    {
      userInput: '查询指标 stock_turnover',
      intentCode: 'INDICATOR_QUERY',
      context: { indicator_code: 'stock_turnover' },
      sessionId: 'indicator-card-stock_turnover-1',
      skipSlotFilling: true,
    },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今天要起产什么?', intentCode: 'PRODUCTION_DEMAND_QUERY' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今天哪些批次待放行?', intentCode: 'QUALITY_CHIEF_WORKDESK' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今天该跟谁?', intentCode: 'DAILY_CUSTOMER_FOLLOWUP' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今日 SO 待发', intentCode: 'SPRINT10_SHIPMENT_PENDING_TODAY', parameters: {} },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今天要收什么货?', intentCode: 'MATERIAL_TODAY_RECEIVING_QUERY' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '临期物料建议', intentCode: 'MATERIAL_DISPOSAL_RECOMMENDATION' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '今日待质检批次', intentCode: 'RECEIVE_QUALITY_CHECK_TODAY' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '7 天销售预测', intentCode: 'SALES_FORECAST_7DAY' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    {
      userInput: '猪肉 价格历史',
      intentCode: 'PRICE_HISTORY_QUERY',
      parameters: { materialTypeId: 'RM-001', monthsBack: 6 },
    },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation(
    'POST',
    'https://admin.example/api/mobile/F006/ai-intents/execute',
    undefined,
    { userInput: '下周采购什么?', intentCode: 'PURCHASER_WEEKLY_PLAN' },
  ).kind, 'readonly-post');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/ai/chat').kind, 'business-mutation');
  assert.equal(classifyMutation('PUT', 'https://admin.example/api/mobile/F006/skus/1').kind, 'business-mutation');
  assert.equal(classifyMutation('DELETE', 'https://admin.example/api/mobile/F006/boms/276').kind, 'business-mutation');
});

test('allows only the exact read-only indicator intent payload', () => {
  const url = 'https://admin.example/api/mobile/F006/ai-intents/execute';
  assert.equal(classifyMutation('POST', url).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '查询指标 stock_turnover',
    intentCode: 'APPROVAL_ACTION_EXECUTE',
    sessionId: 'indicator-card-stock_turnover-1',
    skipSlotFilling: true,
    context: { indicator_code: 'stock_turnover' },
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '查询指标 stock_turnover',
    intentCode: 'INDICATOR_QUERY',
    sessionId: 'indicator-card-stock_turnover-1',
    skipSlotFilling: false,
    context: { indicator_code: 'stock_turnover' },
  }).kind, 'business-mutation');
});

test('allows only the exact purchaser workdesk mount query payload', () => {
  const url = 'https://admin.example/api/mobile/F006/ai-intents/execute';
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '下周采购什么?',
    intentCode: 'PURCHASER_WEEKLY_PLAN',
    preview: true,
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '下周采购什么?',
    intentCode: 'PROCUREMENT_ORDER_CREATE',
  }).kind, 'business-mutation');
});

test('rejects altered purchaser forecast and price-history query payloads', () => {
  const url = 'https://admin.example/api/mobile/F006/ai-intents/execute';
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '7 天销售预测',
    intentCode: 'SALES_FORECAST_7DAY',
    preview: true,
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    userInput: '猪肉 价格历史',
    intentCode: 'PRICE_HISTORY_QUERY',
    parameters: { materialTypeId: 'RM-001', monthsBack: 6, execute: true },
  }).kind, 'business-mutation');
});

test('does not allow a suffix or prefix near an allowlisted path', () => {
  assert.equal(classifyMutation('POST', 'https://admin.example/smartbi-api/api/smartbi/financial-dashboard/factory-details/extra').kind, 'business-mutation');
  assert.equal(classifyMutation('GET', 'https://admin.example/smartbi-api/api/smartbi/financial-dashboard/factory-details').kind, 'safe-method');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/list-summary/purchaseOrder/delete').kind, 'business-mutation');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/not-list-summary/purchaseOrder').kind, 'business-mutation');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/product-process-workflows/resolve-by-outputs/delete').kind, 'business-mutation');
});

test('allows only the exact factory analysis contract while generic chat remains blocked', () => {
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/ai/chat').kind, 'business-mutation');
  const url = 'https://admin.example/api/mobile/F006/smart-bi/factory-analysis';
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '汇总当前库存、生产和销售表现', source: 'business', year: 2026,
    periodType: 'all', startMonth: 1, endMonth: 12, analysisSubject: null,
  }).kind, 'readonly-post');
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '再看质量', contextId: 'rotated-context',
  }).kind, 'readonly-post');
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '关联生产、检验和成本做多表分析', contextId: 'clarification-context', analysisSubject: 'P1',
  }).kind, 'readonly-post');
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '分析', source: 'upload', year: 2026, periodType: 'all', startMonth: 1, endMonth: 12,
    analysisSubject: null,
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '分析', source: 'business', year: 2026, periodType: 'all', startMonth: 1, endMonth: 12,
    analysisSubject: null, role: 'factory_super_admin',
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', url, undefined, {
    question: '分析', contextId: 'clarification-context', analysisSubject: 'P1', actorId: 'unknown-actor',
  }).kind, 'business-mutation');
  assert.equal(classifyMutation('POST', 'https://admin.example/api/mobile/F006/smart-bi/factory-analysis/extra').kind, 'business-mutation');
});

const b645Url = 'https://admin.example/api/mobile/LIUSHANMEN/smart-bi/factory-analysis';
const b645Body = {
  question: '只看「成品入库良品」在 2026-10-28 这一点（2,682.13 KG）：这个数是怎么来的？和其他日期相比是否异常？可能原因是什么？\n该点原始行：日期=2026-10-28，产品=牛肉丝/片缓化料 · BCP2026100003，工序=成品入库，合格数=2,682.13 KG，不良数=0 KG',
  source: 'business',
  pointFocus: { metric: 'good', date: '2026-10-28', process: '成品入库', unit: 'KG', value: 2682.13 },
};

test('B645 allows the structured business chart point as readonly-post', () => {
  assert.equal(classifyMutation('POST', b645Url, undefined, b645Body).kind, 'readonly-post');
  assert.equal(classifyMutation('POST', b645Url, undefined, {
    ...b645Body,
    pointFocus: {
      metric: 'defect_rate', date: '2026-11-08', process: '砍排修油', unit: '盒', value: '11.8',
      comparisonStart: '2026-11-01', comparisonEnd: '2026-11-30',
    },
  }).kind, 'readonly-post');
});

test('B645 blocks unknown chart point metrics', () => {
  const body = { ...b645Body, pointFocus: { ...b645Body.pointFocus, metric: 'unknown' } };
  assert.equal(classifyMutation('POST', b645Url, undefined, body).kind, 'business-mutation');
});

test('B645 blocks requests outside the structured business chart point contract', () => {
  const { pointFocus } = b645Body;
  const { value, ...missingValue } = pointFocus;
  for (const [label, body] of [
    ['extra top-level key', { ...b645Body, contextId: 'ctx' }],
    ['upload source', { ...b645Body, source: 'upload' }],
    ['extra focus key', { ...b645Body, pointFocus: { ...pointFocus, extra: true } }],
    ['missing value', { ...b645Body, pointFocus: missingValue }],
    ['empty process', { ...b645Body, pointFocus: { ...pointFocus, process: '' } }],
    ['long process', { ...b645Body, pointFocus: { ...pointFocus, process: '工'.repeat(201) } }],
    ['long unit', { ...b645Body, pointFocus: { ...pointFocus, unit: 'K'.repeat(41) } }],
    ['impossible calendar date', { ...b645Body, pointFocus: { ...pointFocus, date: '2026-02-30' } }],
    ['year outside supported range', { ...b645Body, pointFocus: { ...pointFocus, date: '1999-12-31' } }],
    ['partial comparison', { ...b645Body, pointFocus: { ...pointFocus, comparisonStart: '2026-10-01' } }],
    ['comparison excludes point', { ...b645Body, pointFocus: { ...pointFocus, comparisonStart: '2026-10-29', comparisonEnd: '2026-10-31' } }],
    ['comparison too long', { ...b645Body, pointFocus: { ...pointFocus, comparisonStart: '2025-10-27', comparisonEnd: '2026-10-28' } }],
    ...[Infinity, '', true, '0x10', '1e-25', '1e24', '1234567890123456789012345'].map(
      invalid => [`invalid value ${String(invalid)}`, { ...b645Body, pointFocus: { ...pointFocus, value: invalid } }],
    ),
  ]) {
    assert.equal(classifyMutation('POST', b645Url, undefined, body).kind, 'business-mutation', label);
  }
});

test('allows only the bounded useWorkdeskIntent READ session envelope', () => {
  const url = 'https://admin.example/api/mobile/F006/ai-intents/execute';
  const valid = {
    mode: 'READ',
    userInput: '我是谁',
    sessionId: '7d6d3a9b-8bd6-4f3f-9f28-8f76a5c8d45c',
    context: { month: '2026-11' },
    parameters: {},
    intentCode: 'WHO_AM_I',
  };
  assert.equal(workdeskIntentReadBodyMatches(valid), true);
  assert.equal(classifyMutation('POST', url, undefined, valid).kind, 'readonly-post');
  const financeNativeRead = {
    userInput: '查询本月利润表',
    intentCode: 'INCOME_STATEMENT_QUERY',
    mode: 'READ',
  };
  assert.equal(workdeskIntentReadBodyMatches(financeNativeRead), true);
  assert.equal(classifyMutation('POST', url, undefined, financeNativeRead).kind, 'readonly-post');
  for (const altered of [
    { ...valid, mode: 'WRITE' },
    { ...valid, preview: true },
    { ...valid, previewOnly: true },
    { ...valid, execute: true },
    { ...valid, userInput: ' '.repeat(1001) },
    { ...valid, sessionId: '' },
    { ...valid, parameters: [] },
    { ...valid, context: { ...valid.context, ...Object.fromEntries(Array.from({ length: 32 }, (_, index) => [`k${index}`, index])) } },
    { ...valid, context: { oversized: '中'.repeat(3000) } },
    { ...valid, parameters: { oversized: '中'.repeat(3000) } },
  ]) {
    assert.equal(workdeskIntentReadBodyMatches(altered), false);
    assert.equal(classifyMutation('POST', url, undefined, altered).kind, 'business-mutation');
  }
});

test('uploaded three-table analysis allows only distinct explicit read-only source IDs', () => {
  const url = 'https://admin.example/api/mobile/F006/smart-bi/factory-analysis';
  const body = { question: '关联生产、质检和成本', source: 'upload', uploadId: 101,
    inspectionUploadId: 102, costUploadId: 103, year: 2026, periodType: 'all', startMonth: 1, endMonth: 12, analysisSubject: null };
  assert.equal(classifyMutation('POST', url, undefined, body).kind, 'readonly-post');
  const partial = { ...body }; delete partial.costUploadId;
  for (const changed of [partial, { ...body, source: 'business' }, { ...body, costUploadId: 101 },
    { ...body, inspectionUploadId: 103 }, { ...body, costUploadId: '103' }, { ...body, costUploadId: -1 },
    { ...body, execute: true }, { question: '再问', contextId: 'ctx', costUploadId: 103 }]) {
    assert.equal(classifyMutation('POST', url, undefined, changed).kind, 'business-mutation');
  }
});
