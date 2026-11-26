import { chromium, expect } from '@playwright/test';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const out = process.env.LSM_FIXED_BI_EVIDENCE;
if (!out) throw new Error('Set LSM_FIXED_BI_EVIDENCE');
await mkdir(out, { recursive: true });
const mode = process.argv[2] || 'after';
const base = mode === 'before' ? 'http://127.0.0.1:31763' : 'http://127.0.0.1:31762';
const blacklake = 'FIXTURE-BLACKLAKE';
const collected = '2026-11-26T00:01:14Z';
const hub = '/smart-bi/analysis-hub';
const production = '/production/analysis-query';
const fixtures = [
  ['dashboard', '/smart-bi/dashboard', '成品入库良品为 100 KG'],
  ['report', '/analytics/ai-reports', '产品 A · P1'],
  ['overview', '/analytics/overview', '每日工单总成本为 180 元'],
  ['indicators', '/analytics/indicators', '成品入库良品为 100 KG'],
  ['finance', hub + '?tab=finance', '每日工单总成本为 180 元'],
  ['sales', hub + '?tab=sales', null],
  ['trend', hub + '?tab=trend', '成品入库良品为 100 KG'],
  ['kpi', hub + '?tab=kpi', '成品入库良品为 100 KG'],
  ['indicator', hub + '?tab=kpi&sub=indicator', '成品入库良品为 100 KG'],
  ['factory', hub + '?tab=factory', '物料领料净量为 25 KG'],
  ['alerts', '/analytics/alert-dashboard', '产品 A · P1'],
  ['supply', '/analytics/supply-chain', '物料领料净量为 25 KG'],
  ['price', '/warehouse/material-price-trend', '物料 A · M1领料加权均价为 2 元/KG'],
  ['variance', '/production/cost-variance', '每日工单总成本为 180 元'],
  ['exceptions', '/production/cost-deviation-cases', '每日工单总成本为 180 元'],
  ['cost-summary', '/production-analytics/cost-summary', '每日工单总成本为 180 元'],
  ['production', production + '?tab=data-analysis', '成品入库良品为 100 KG'],
  ['bom', production + '?tab=bom-achievement', '物料领料净量为 25 KG'],
  ['process', production + '?tab=process-io', '出料良品为 350 KG'],
  ['labor', production + '?tab=labor-efficiency', null],
  ['cost', '/production-analytics/cost', '每日工单总成本为 180 元'],
  ['quality', '/quality/inspections', '报工不良率'],
  ['comparison', '/external-software', undefined],
  ['ask', '/smart-bi/analysis?tab=query', undefined],
  ['ask-default', '/smart-bi/analysis', undefined],
  ['upload', '/smart-bi/upload', undefined],
  ['templates', '/smart-bi/query-templates', undefined],
  ['completeness', '/smart-bi/data-completeness', undefined],
  ['mapping', '/smart-bi/mapping-review', undefined],
  ['feedback', '/smart-bi/food-kb-feedback', undefined],
];
const workspaceEntries = [
  ['AI经营报告', '/analytics/ai-reports', '产品 A · P1'],
  ['经营指标', '/analytics/indicators', '成品入库良品为 100 KG'],
  ['经营驾驶舱', '/smart-bi/dashboard', '成品入库良品为 100 KG'],
  ['经营分析', hub, '每日工单总成本为 180 元'],
  ['异常预警', '/analytics/alert-dashboard', '产品 A · P1'],
  ['进销存总览', '/analytics/supply-chain', '物料领料净量为 25 KG'],
  ['成本损耗异常', '/production/cost-deviation-cases', '每日工单总成本为 180 元'],
  ['成本汇总', '/production-analytics/cost-summary', '每日工单总成本为 180 元'],
  ['分析概览', '/analytics/overview', '每日工单总成本为 180 元'],
];
const row = (date, qty, defect, unit = 'KG', processName = '成品入库') => ({
  reportDate: date, productCode: 'P1', productName: '产品 A', processName, unit,
  goodQty: qty, defectQty: defect, defectRate: defect / (defect + qty) * 100, reportCount: 2,
});
const nowRows = [row('2026-11-23', 40, 0), row('2026-11-24', 60, 5),
  row('2026-11-24', 200, 2, '盒'), row('2026-11-24', 350, 0, 'KG', '出料')];
const priorRows = [row('2026-10-14', 80, 8)];
const prices = {
  materialCost: 140, materialCostMissingOrders: 0, laborCost: 40, laborCostMissingOrders: 0,
  totalCost: 180, costMissingOrders: 0, unitCosts: [], unitCostMissingOrders: 1,
  inputByUnit: [{ unit: 'KG', quantity: 25 }], issuedMaterialCost: 50, yieldRate: null,
  yieldComparableOrders: 0, workOrderCount: 1, priceMissingCount: 0, valuationIssueCount: 0, overheadMissingCount: 1,
};
const issue = { lineId: 'I1', issueDate: '2026-11-23', workOrderCode: 'WO1', materialCode: 'M1',
  materialName: '物料 A', unit: 'KG', quantity: 25, effectiveUnitPrice: 2, issueCost: 50, priceSource: 'reported' };
const ok = data => ({ success: true, data, message: '' });
const browser = await chromium.launch({ headless: false });
const context = await browser.newContext({ viewport: { width: 1480, height: 960 }, timezoneId: 'Asia/Singapore' });
const page = await context.newPage();
const evidence = [];
const nativeSnapshots = {};
const runtimeErrors = [];
const calls = [];
let forceOverviewFailure = false;
let navigation = 0;
page.on('pageerror', error => runtimeErrors.push({ route: page.url().split('#')[1], message: error.message }));
await page.clock.setFixedTime(new Date('2026-11-26T04:00:00Z'));
await context.route('**/*', async route => {
  const url = new URL(route.request().url());
  if (url.origin !== base) return route.abort();
  const path = url.pathname;
  if (!/^(\/smartbi-api)?\/api\//.test(path)) return route.continue();
  const query = Object.fromEntries(url.searchParams);
  calls.push({ path, query, method: route.request().method() });
  const json = body => route.fulfill({ json: body });
  const tenant = query.factory_id;
  const inPeriod = day => (!query.startDate || day >= query.startDate) && (!query.endDate || day <= query.endDate);
  if (path.endsWith('/external-production/overview')) return json(tenant !== blacklake ? ok(null) : forceOverviewFailure
    ? { success: false, data: null } : ok({ sourceSystem: 'blacklake', sourceLabel: '黑湖', snapshotCollectedAt: collected,
      stale: false, latestReportDate: '2026-11-24', latestActivityDate: '2026-11-24', latestOutput: [],
      weekOutput: [], weekStart: '2026-11-23', weekEnd: '2026-11-26' }));
  if (path.endsWith('/external-production')) return json(ok(tenant === blacklake ? {
    sourceSystem: 'blacklake', sourceLabel: '黑湖', snapshotCollectedAt: collected, stale: false,
    rows: [...priorRows, ...nowRows].filter(item => inPeriod(item.reportDate)),
    yieldRate: null, cost: null, unavailableMessage: '黑湖缺少投入',
  } : null));
  if (path.endsWith('/external-cost')) return json(ok(tenant === blacklake ? {
    sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: collected, issueCollectedAt: collected,
    stale: false, permissionMessage: null, summary: inPeriod('2026-11-24') ? prices : null,
    daily: inPeriod('2026-11-24') ? [{ ...prices, costDate: '2026-11-24', hasMaterialCredit: false }] : [],
    products: inPeriod('2026-11-24') ? [{ ...prices, productCode: 'P1', productName: '产品 A' }] : [],
    workOrders: [], materialIssues: inPeriod(issue.issueDate) ? [issue] : [],
  } : null));
  if (path.endsWith('/feature-config')) return json(ok([{ moduleId: 'integrations', integrations:
    path.includes(blacklake) ? { blacklake: { authorized: true } } : {} }]));
  if (path.endsWith('/external-integrations')) return json(ok([{ system: 'blacklake', label: '黑湖', connected: true,
    status: 'ACTIVE', lastCollectedAt: '2026-11-26 08:01', datasets: [] }]));
  if (path.endsWith('/report-comparison')) return json(ok({ system: 'blacklake', label: '黑湖', available: true,
    from: '2026-11-11', to: '2026-11-24', rows: nowRows.map(item => ({
      ...item, externalGoodQty: item.goodQty, externalUnit: item.unit, externalReportCount: item.reportCount, state: 'EXTERNAL_ONLY',
    })) }));
  if (path.endsWith('/data-issues')) return json(ok({ issues: [], rows: [], counts: [] }));
  if (path.endsWith('/analysis-results')) return json({ items: [], missingCodes: [], neverMaterializedCodes: [] });
  if (path.endsWith('/uploads')) return json(ok({ content: [] }));
  if (path.endsWith('/data-range')) return json({ minDate: null, maxDate: null, dayCount: 0 });
  if (path.endsWith('/factory-overview/sales')) return json(ok({
    orderCount: 3, effectiveOrderCount: 3, orderAmount: 98765, inFlightCount: 1,
  }));
  if (path.endsWith('/factory-analysis')) {
    const request = route.request().postDataJSON();
    if (!path.includes(blacklake) || request.source !== 'business' || request.uploadId) {
      throw new Error('Blacklake ask sent an unexpected tenant or source');
    }
    return json(ok({ factoryId: blacklake, source: 'business', sourceLabel: '黑湖',
      question: request.question, status: 'answered', answer: '外部对照同期成品入库良品 100 KG。',
      period: { label: '2026-11-11 至 2026-11-24', year: 2026, periodType: 'date_range',
        startMonth: 11, endMonth: 11, startDate: '2026-11-11', endDate: '2026-11-24' },
      facts: [{ id: 'F1', candidateId: 'blacklake-production', label: '成品入库良品', value: 100, unit: 'KG', source: '黑湖' }],
      selectedIds: [], recommendations: [], catalog: [], limitations: [], sourceErrors: [], followUpQuestions: [],
      contextId: 'test-local-context', subjects: [],
    }));
  }
  if (path.endsWith('/factory-recommendations')) return json(ok({ recommendations: [], defaultSelection: [], unavailable: [] }));
  if (path.endsWith('/chart-insight')) return json({ success: false, code: 'RESULT_UNAVAILABLE', data: null });
  if (path.includes('/executive')) return json(ok({ kpiCards: [], charts: {}, rankings: {}, alerts: [], aiInsights: [] }));
  if (path.endsWith('/indicators/applicability')) return json(ok({ overallStatus: 'COMPLETE', products: [], metrics: [] }));
  if (path.endsWith('/actual-metrics/by-product')) return json(ok({ products: [] }));
  return json(ok({}));
});

async function open(factory, path) {
  // A hash-only navigation can briefly keep the previous module visible
  // while its replacement chunk loads. Each capture starts on a new document.
  await page.goto(`${base}/tests/e2e/lsm-fixed-bi/fixture.html?factory=${factory}&capture=${++navigation}#${path}`,
    { waitUntil: 'domcontentloaded' });
  await page.locator('main > :not(p)').first().waitFor({ state: 'attached', timeout: 30_000 });
}

async function verifyWorkspace() {
  await page.goto(`${base}/tests/e2e/lsm-fixed-bi/fixture.html?factory=${blacklake}&workspace#/smart-bi/dashboard`);
  const groupTitle = page.locator('.app-sidebar .el-sub-menu__title').filter({ hasText: /^数据与分析$/ });
  const group = groupTitle.locator('..');
  const workspace = page.locator('main.app-content');
  const board = workspace.getByTestId('blacklake-fixed-board');
  const summary = board.getByTestId('blacklake-synthesis');
  const failures = [];
  for (const [index, [name, path, fact]] of workspaceEntries.entries()) {
    const startErrors = runtimeErrors.length;
    if (!await group.evaluate(node => node.classList.contains('is-opened'))) await groupTitle.click();
    await group.locator('.el-menu-item').filter({
      has: page.locator('.menu-title-copy').filter({ hasText: new RegExp(`^${name}$`) }),
    }).click();
    await expect.poll(() => new URL(page.url()).hash.slice(1).split('?')[0]).toBe(path);
    await expect(summary).toContainText(fact, { timeout: 20_000 });
    const cards = board.getByTestId('blacklake-fixed-chart');
    await expect(cards.first().locator('canvas').first()).toBeVisible();
    expect(await board.getByTestId('blacklake-chart-analysis').count()).toBe(await cards.count());
    expect(runtimeErrors.slice(startErrors)).toEqual([]);

    // A connected chart can still sit far below the first screen in the real
    // workspace. Measure before any assertion or screenshot can scroll it.
    const geometry = await workspace.evaluate(element => {
      const source = element.querySelector('[data-testid="fixed-bi-source"]');
      const heading = element.querySelector('[data-testid="blacklake-fixed-board"] h2');
      const analysis = element.querySelector('[data-testid="blacklake-synthesis"] h3');
      return {
        sourceHeight: source.getBoundingClientRect().height,
        headingTop: heading.getBoundingClientRect().top,
        synthesisTop: analysis.getBoundingClientRect().top,
        viewportHeight: window.innerHeight,
      };
    });
    const image = `workspace-${index + 1}.png`;
    await page.screenshot({ path: resolve(out, image), animations: 'disabled' });
    evidence.push({ name, path, image, charts: await cards.count(), ...geometry });
    if (geometry.headingTop < 0 || geometry.headingTop >= geometry.viewportHeight
      || geometry.synthesisTop < 0 || geometry.synthesisTop >= geometry.viewportHeight) failures.push(name);
  }
  expect(failures, '工作台各入口首屏应显示黑湖看板和综合分析标题').toEqual([]);
}

async function verifyFixture() {
  for (const [name, path, fact] of fixtures) {
    const start = calls.length;
    const startErrors = runtimeErrors.length;
    await open(blacklake, path);
    if (mode !== 'before' && fact !== undefined) {
      const summary = page.getByTestId('blacklake-synthesis');
      await expect(summary).toContainText('2026-10-26 至 2026-11-24', { timeout: 20_000 });
      if (fact) {
        await expect(summary).toContainText(fact);
        await expect(page.getByTestId('blacklake-fixed-chart').first().locator('canvas').first()).toBeVisible();
      } else {
        await expect(page.getByTestId('blacklake-fixed-chart')).toHaveCount(0);
        await expect(summary).toContainText('未提供');
      }
      expect(await page.getByTestId('blacklake-chart-analysis').count()).toBe(await page.getByTestId('blacklake-fixed-chart').count());
      expect(calls.slice(start).filter(call => /\/external-(production|cost)$/.test(call.path))
        .every(call => call.query.configuredSource === 'true')).toBe(true);
      expect(calls.slice(start).every(call => !/factory-overview|analysis-results|factory-recommendations/.test(call.path))).toBe(true);
      expect(runtimeErrors.slice(startErrors)).toEqual([]);
    } else if (mode !== 'before' && name.startsWith('ask')) {
      await expect(page.getByTestId('factory-analysis-source')).toContainText('黑湖同步数据', { timeout: 20_000 });
    } else {
      await page.waitForLoadState('networkidle', { timeout: 4500 }).catch(() => {});
    }
    const screenshot = `${mode}-${name}.png`;
    expect(new URL(page.url()).hash.slice(1)).toBe(path);
    const title = await page.locator('main h1:visible, main h2:visible').first().textContent({ timeout: 1500 }).catch(() => null);
    await page.screenshot({ path: resolve(out, screenshot), fullPage: true, animations: 'disabled' });
    evidence.push({ name, path, title, image: screenshot,
      charts: await page.locator('main canvas:visible').count(),
      analyses: await page.getByTestId('blacklake-chart-analysis').count(),
      summary: await page.getByTestId('blacklake-synthesis').isVisible() });
  }
  if (mode !== 'before') {
    await open(blacklake, hub + '?tab=finance');
    await page.getByRole('tab', { name: '销售', exact: true }).click();
    await expect(page.getByTestId('blacklake-synthesis')).toContainText('黑湖快照未提供销售订单');
    await page.getByRole('tab', { name: 'KPI·指标', exact: true }).click();
    await page.getByText('指标中心', { exact: true }).click();
    await expect(page.getByRole('heading', { name: '指标中心', exact: true })).toBeVisible();
    await open(blacklake, '/smart-bi/dashboard');
    await page.getByRole('button', { name: '外部对照同期' }).click();
    await expect(page.getByTestId('blacklake-synthesis')).toContainText('2026-11-11 至 2026-11-24');
    await expect(page.getByTestId('blacklake-synthesis')).toContainText('成品入库良品为 100 KG');
    await page.getByRole('button', { name: '用黑湖数据问数' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByTestId('factory-analysis-source')).toContainText('黑湖同步数据');
    await dialog.locator('textarea').fill('11 月 11 日至 24 日成品入库良品量');
    await dialog.getByTestId('factory-analysis-submit').click();
    await expect(dialog.getByTestId('factory-analysis-answer')).toContainText('100 KG');
    await expect(dialog.getByTestId('factory-analysis-turn-scope')).toContainText('黑湖');
    await page.screenshot({ path: resolve(out, 'after-ask-panel.png'), animations: 'disabled' });
    await page.keyboard.press('Escape');
    await page.getByText('本系统', { exact: true }).click();
    await expect(page.getByTestId('blacklake-fixed-board')).toHaveCount(0);
    await expect(page.getByTestId('fixed-bi-source')).toContainText('当前仅使用 Cretas 本系统数据');
    forceOverviewFailure = true;
    await page.reload({ waitUntil: 'domcontentloaded' });
    await expect(page.getByText('暂时无法核实本厂分析数据来源', { exact: true })).toBeVisible();
    await expect(page.getByTestId('blacklake-fixed-board')).toHaveCount(0);
    forceOverviewFailure = false;
  }
  for (const factory of ['F006', 'FIXTURE-WEIMEI']) {
    await open(factory, '/smart-bi/dashboard');
    await expect(page.getByText('经营驾驶舱', { exact: true }).first()).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('system-sales-source-note')).toBeVisible();
    nativeSnapshots[factory] = await page.locator('.kpi-section .kpi-value').allTextContents();
    expect(nativeSnapshots[factory].length).toBeGreaterThan(0);
    expect(await page.getByTestId('fixed-bi-source').count()).toBe(0);
    await page.screenshot({ path: resolve(out, `${mode}-${factory}.png`), fullPage: true, animations: 'disabled' });
  }
}

try {
  if (mode === 'workspace') await verifyWorkspace();
  else await verifyFixture();
} finally {
  await writeFile(resolve(out, `${mode}-browser.json`), JSON.stringify({ evidence, nativeSnapshots, runtimeErrors, calls }, null, 2));
  await browser.close();
}
