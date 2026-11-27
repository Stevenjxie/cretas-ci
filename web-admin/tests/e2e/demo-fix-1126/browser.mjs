import { chromium, expect } from '@playwright/test';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const output = process.env.CRETAS_DEMO_FIX_EVIDENCE_DIR;
if (!output) throw Error('Set CRETAS_DEMO_FIX_EVIDENCE_DIR');
await mkdir(output, { recursive: true });
const base = 'http://127.0.0.1:31761';
const fixture = '/tests/e2e/demo-fix-1126/fixture.html';
const snapshotCollectedAt = '2026-11-26T00:00:00Z';
const ok = data => ({ success: true, data, message: '' });
const charts = {};
const insights = ['低谷可能是没接到单、设备检修或原料没到。', '占比 42.28%。'];
const prices = { totalCost: 1234.56, materialCost: 1011.23, laborCost: 223.33,
  costMissingOrders: 0, materialCostMissingOrders: 0, laborCostMissingOrders: 0,
  unitCosts: [], unitCostMissingOrders: 0, inputByUnit: [], issuedMaterialCost: null,
  yieldRate: null, yieldComparableOrders: 0, workOrderCount: 1, priceMissingCount: 0, valuationIssueCount: 0,
  overheadMissingCount: 0 };
const row = (reportDate, goodQty) => ({
  reportDate, goodQty, productCode: 'P-FIXTURE', productName: '夹具产品', unit: 'KG',
  processName: '成品入库', defectQty: 0, defectRate: 0, reportCount: 1,
});
const item = (templateCode, measure, kpiValues, data = {}, labels = ['A', 'B'], values = [52, 12]) => ({
  templateCode, uploadId: 42, domain: 'factory', analysisType: 'materialized',
  analysisResult: { data }, kpiValues, insights, uploadLabel: '本地夹具.xlsx',
  chartConfigs: [{ animation: false, yAxis: { type: 'value', name: measure }, xAxis: { type: 'category', data: labels },
    series: [{ name: measure, type: templateCode === 'monthly_trend' ? 'line' : 'bar', data: values }] }],
});

const browser = await chromium.launch({ channel: 'chrome', headless: false });
const context = await browser.newContext({ viewport: { width: 1600, height: 1000 }, timezoneId: 'Asia/Singapore' });
const page = await context.newPage();
const calls = [];
const violations = [];
const pageErrors = [];
page.on('pageerror', error => pageErrors.push(error.message));
await page.clock.setFixedTime(new Date('2026-11-26T04:00:00Z'));
await context.route('**/*', async route => {
  const url = new URL(route.request().url());
  const method = route.request().method();
  if (url.origin !== base) {
    violations.push(`External request: ${method} ${url.origin}`);
    return route.abort();
  }
  const path = url.pathname;
  if (!/^(\/smartbi-api)?\/api\//.test(path)) return route.continue();
  calls.push({ method, path, query: Object.fromEntries(url.searchParams) });
  const json = body => route.fulfill({ json: body });
  if (path.endsWith('/chart-insight') && method === 'POST') {
    if (route.request().postDataJSON()?.business_query_id === 'blacklake_good_daily') {
      violations.push('Daily chart requested a first-to-last narrative');
    }
    return json({ success: false, code: 'RESULT_UNAVAILABLE', data: null });
  }
  if (method !== 'GET') {
    violations.push(`Unexpected mutation: ${method} ${path}`);
    return route.abort();
  }
  if (path.endsWith('/analysis-results')) {
    const facts = url.searchParams.get('dashboard_facts') === 'true';
    return json({ items: [
      item('monthly_trend', '和面趟次', {
        peakValue: 90, peakPeriod: '2026-10-28', troughValue: 8, troughPeriod: '2026-10-10', unit: '元',
      }, {}, ['2026-10-10', '2026-10-28'], [8, 90]),
      item('top_n_by_dim', '用量(卷)', {
        topLabel: 'FIL20-C', topValue: 52, topSharePct: facts ? 39.10 : 42.28, dimCount: 1,
      }, { measure: '用量(卷)', ...(facts ? { fullTotal: 133 } : {}) }, ['FIL20-C', 'FIL44'], [52, 12]),
      item('anomaly_detection', '成本(元)', { min: 11, max: 52 }, { measure: '成本(元)' }),
    ], missingCodes: [], neverMaterializedCodes: ['category_distribution'] });
  }
  if (path.endsWith('/uploads')) {
    return json(ok({ content: [{ id: 42, status: 'COMPLETED', rowCount: 27, tableType: 'PRODUCTION' }] }));
  }
  const factory = url.searchParams.get('factory_id');
  if (path.endsWith('/external-production/overview')) {
    return json(ok(factory === 'FIXTURE-LSM' ? { sourceSystem: 'blacklake' } : null));
  }
  if (path.endsWith('/external-production')) {
    return json(ok(factory === 'FIXTURE-LSM' ? {
      sourceSystem: 'blacklake', sourceLabel: '黑湖', snapshotCollectedAt, stale: false,
      rows: [row('2026-10-28', 900), row('2026-11-24', 100)],
      unavailableMessage: '黑湖数据不含投入量，无法计算',
    } : null));
  }
  if (path.endsWith('/external-cost')) {
    return json(ok(factory === 'FIXTURE-LSM' ? {
      sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: snapshotCollectedAt,
      issueCollectedAt: null, stale: false, permissionMessage: null, summary: prices,
      daily: [], products: [], workOrders: [], materialIssues: [],
    } : null));
  }
  if (path.endsWith('/dashboard/quality')) return json(ok({ totalInspections: 0, passRate: null, pendingCount: 0 }));
  if (path.endsWith('/batches/finished')) {
    return json(ok([{ batchNumber: 'FIXTURE-BATCH-01', productName: '夹具成品', actualQty: 12,
      unit: '箱', completedAt: '2026-11-25T08:00:00' }]));
  }
  if (path.endsWith('/indicators')) return json(ok([]));
  if (path.endsWith('/indicators/applicability')) {
    return json(ok({ factoryId: path.split('/')[3], basis: 'CONFIGURATION_ONLY', overallStatus: 'COMPLETE', products: [], metrics: [] }));
  }
  if (path.endsWith('/actual-metrics/by-product')) {
    return json(ok({
      periodStart: url.searchParams.get('periodStart'), periodEnd: url.searchParams.get('periodEnd'),
      sourceVersion: 'actual-flow-v3', products: [],
    }));
  }
  if (path.endsWith('/data-range')) return json({ minDate: null, maxDate: null, dayCount: 0 });
  if (path.endsWith('/factory-overview/sales')) return json(ok({ orderCount: 0, effectiveOrderCount: 0 }));
  if (path.endsWith('/stream')) return route.fulfill({ contentType: 'text/event-stream', body: 'data: {"type":"done"}\n\n' });
  if (path.includes('/executive')) return json(ok({ kpiCards: [], charts, rankings: {}, alerts: [], aiInsights: [] }));
  return json(ok({}));
});

async function open(factory, path) {
  await page.goto(`${base}${fixture}?factory=${factory}#${path}`);
}
async function screenshot(name) {
  await page.screenshot({ path: resolve(output, name + '.png'), fullPage: true, animations: 'disabled' });
}

try {
  await open('FIXTURE-WM', '/smart-bi/dashboard');
  await expect(page.getByTestId('dashboard-sales-empty')).toHaveText('所选期间没有销售类数据');
  await expect(page.getByText('当前没有可分析的数据，请先上传Excel文件')).toHaveCount(0);
  await expect(page.getByText('区域销售分布')).toHaveCount(0);
  await expect(page.getByText('快捷问答')).toBeVisible();
  const templates = page.locator('.tpl-grid-section');
  await expect(templates).toContainText('FIL20-C排名第一（52 卷），占该表合计 133 卷的 39.10%');
  await expect(templates).toContainText('峰值 2026-10-28（90 次），谷值 2026-10-10（8 次）');
  await expect(templates).toContainText('¥52');
  await expect(templates).not.toContainText(/没接到单|设备检修|原料没到|42\.28%/);
  await screenshot('01-dashboard');

  await open('FIXTURE-LSM', '/cost');
  await expect(page.getByRole('region', { name: '黑湖生产成本分析' })).toContainText('1,234.56');
  await screenshot('02-blacklake-cost');
  await open('FIXTURE-LSM', '/production');
  const production = page.getByRole('region', { name: '黑湖生产数据分析' });
  await expect(production).toContainText('所选范围内有 2 个报工日，良品合计 1,000 KG。');
  await expect(production).not.toContainText(/下降|88\.9%/);
  for (const suffix of ['external-cost', 'external-production']) {
    expect(calls.find(call => call.path.endsWith('/' + suffix))?.query).toMatchObject({
      startDate: '2026-10-28', endDate: '2026-11-26', configuredSource: 'true',
    });
  }
  await screenshot('03-blacklake-production');

  await open('FIXTURE-LSM', '/analytics');
  await expect(page.locator('.stat-card').filter({ hasText: '合格率' }).locator('.stat-value')).toHaveText('暂无');
  await screenshot('04-quality');

  await open('FIXTURE-WM', '/indicators');
  await expect(page.getByText('FIXTURE-BATCH-01')).toBeVisible();
  await expect(page.getByText('2026-10-28 至 2026-11-26', { exact: true })).toBeVisible();
  await screenshot('05-indicator');
  await page.getByText('全部历史', { exact: true }).click();
  await expect(page.getByText(/请选择最近 90 个自然日内/)).toBeVisible();
  await expect(page.getByText('FIXTURE-BATCH-01')).toHaveCount(0);
  await screenshot('06-indicator-limit');
  expect(calls.filter(call => call.path.endsWith('/batches/finished'))).toHaveLength(1);
  expect(violations).toEqual([]);
  expect(pageErrors).toEqual([]);
} finally {
  await writeFile(resolve(output, 'browser-evidence.json'), JSON.stringify({ calls, violations, pageErrors }, null, 2));
  await browser.close();
}
