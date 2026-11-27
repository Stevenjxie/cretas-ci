import { chromium } from 'playwright';
import { expect } from '@playwright/test';
import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

const [out, phase] = process.argv.slice(2);
if (!out || !['before', 'after'].includes(phase)) throw new Error('Pass an evidence directory and before/after');
await mkdir(out, { recursive: true });
const origin = 'http://127.0.0.1:31762';
const collectedAt = '2026-11-26T00:00:00Z';
const unit = (name, cost, workOrderCount) => ({ unit: name, cost, workOrderCount, zeroMaterialCostOrders: 0 });
const metrics = {
  totalCost: 123456.78, materialCost: 120000, laborCost: 3456.78, unitCosts: [unit('KG', 9, 2)],
  costMissingOrders: 0, materialCostMissingOrders: 0, laborCostMissingOrders: 0, unitCostMissingOrders: 0,
  workOrderCount: 3, inputByUnit: [{ unit: 'KG', quantity: 100 }], issuedMaterialCost: 120000,
  yieldRate: 81.69, yieldComparableOrders: 2, overheadMissingCount: 3, priceMissingCount: 0, valuationIssueCount: 0,
};
const products = [
  { ...metrics, productCode: 'QA-P1', productName: '香卤牛肉家庭分享装', unitCosts: [unit('KG', 5, 3), unit('盒', 70, 1)] },
  { ...metrics, productCode: 'QA-P2', productName: '香卤鸭掌家庭分享装', totalCost: 180, unitCosts: [unit('KG', 19, 2)] },
  { ...metrics, productCode: 'QA-P3', productName: '小份拼盘', totalCost: 120, unitCosts: [] },
];
const data = {
  sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: collectedAt, issueCollectedAt: collectedAt,
  stale: false, permissionMessage: null, summary: metrics, products,
  daily: Array.from({ length: 14 }, (_, i) => ({ ...metrics, totalCost: metrics.totalCost - i * 890,
    costDate: `2026-11-${String(i + 11).padStart(2, '0')}`, hasMaterialCredit: false })),
  workOrders: [{ ...products[0], workOrderCode: 'QA-WO-001', costDate: '2026-11-24', outputQty: 10,
    outputUnit: 'KG', unitCost: 5, yieldUnavailableReason: null }],
  materialIssues: [],
};
const ok = data => ({ success: true, data });
const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN'] });
const results = [];
try {
  for (const width of [375, 768, 1440]) {
    const page = await browser.newPage({ viewport: { width, height: width === 375 ? 812 : 1024 }, locale: 'zh-CN' });
    const errors = [];
    const requests = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.clock.setFixedTime(new Date('2026-11-26T04:00:00Z'));
    await page.route('**/*', route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) return route.abort();
      const path = url.pathname;
      if (!/^(\/smartbi-api)?\/api\//.test(path)) return route.continue();
      if (path.endsWith('/external-production/overview')) return route.fulfill({ json: ok({
        sourceSystem: 'blacklake', sourceLabel: '黑湖', snapshotCollectedAt: collectedAt, latestReportDate: '2026-11-24',
      }) });
      if (path.endsWith('/external-cost')) {
        requests.push(url.searchParams.get('configuredSource'));
        return route.fulfill({ json: ok(url.searchParams.get('endDate') === '2026-11-24' ? data : null) });
      }
      if (path.endsWith('/chart-insight')) return route.fulfill({ json: { success: false, code: 'RESULT_UNAVAILABLE' } });
      return route.fulfill({ json: ok({}) });
    });
    await page.goto(`${origin}/tests/e2e/lsm-fixed-bi/fixture.html#/production-analytics/cost`, { waitUntil: 'commit' });
    const board = page.getByTestId('blacklake-fixed-board');
    await expect(board.getByTestId('blacklake-synthesis')).toContainText('每日工单总成本', { timeout: 60_000 });
    await expect(board.locator('canvas').first()).toBeVisible();
    await board.getByRole('button', { name: '核对工单与领料明细' }).click();
    const workOrder = board.getByText('QA-WO-001', { exact: true }).filter({ visible: true });
    await expect(workOrder).toBeVisible();
    const chart = board.getByRole('img', { name: /产品平均单位成本.*KG/ });
    const trend = board.getByRole('img', { name: /每日工单总成本/ });
    const options = el => el.evaluate(async node => {
      const echarts = (await import('/src/utils/echarts.ts')).default;
      const instance = echarts.getInstanceByDom(node);
      return instance?.getOption();
    });
    const geometry = await board.evaluate(node => ({
      boardWidth: node.clientWidth, boardScrollWidth: node.scrollWidth, pageWidth: document.documentElement.scrollWidth,
    }));
    const trendOption = await options(trend);
    const barOption = await chart.count() ? await options(chart) : null;
    const cards = board.getByTestId('blacklake-mobile-work-orders');
    const productCards = board.getByTestId('blacklake-mobile-product-costs');
    const card = await cards.isVisible();
    const productCard = await productCards.isVisible();
    results.push({ width, ...geometry, card, productCard, requests, errors,
      hideTrendLabelOverlap: trendOption?.xAxis[0].axisLabel.hideOverlap,
      numericTicks: barOption?.xAxis[0].axisLabel.show, barValues: barOption?.series[0].data });
    if (width !== 1440) {
      await board.screenshot({ path: join(out, `${phase}-${width}.png`), animations: 'disabled' });
      const detail = board.locator('.el-card').filter({ has: page.getByRole('heading', { name: '工单成本明细' }) });
      await detail.screenshot({ path: join(out, `${phase}-${width}-detail.png`), animations: 'disabled' });
    }
    expect(errors).toEqual([]);
    expect(requests).toEqual(['true', 'true']);
    if (phase === 'after') {
      expect(geometry.pageWidth).toBeLessThanOrEqual(width);
      expect(geometry.boardScrollWidth).toBe(geometry.boardWidth);
      expect(trendOption.xAxis[0].axisLabel.hideOverlap).toBe(width <= 768);
      expect(barOption.xAxis[0].axisLabel.show).toBe(width > 768);
      expect(barOption.series[0].label.show).toBe(width <= 768);
      expect(barOption.series[0].data).toEqual([19, 5]);
      await expect(board.getByText('1 个产品缺少单位成本')).toBeVisible();
      await expect(board.getByRole('heading', { name: '产品工单总成本' })).toHaveCount(0);
      expect(card).toBe(width <= 768);
      expect(productCard).toBe(width <= 768);
      if (card) {
        await expect(cards).toContainText('123,456.78');
        await expect(cards).toContainText('81.7%');
        await expect(productCards).toContainText('70.0000/盒');
        await expect(productCards).toContainText('2 / 3 单可比');
      }
      await board.locator('.unit-switch').getByText('盒', { exact: true }).click();
      const switched = board.getByRole('img', { name: /产品平均单位成本.*盒/ });
      await expect(switched).toBeVisible();
      expect((await options(switched)).series[0].data).toEqual([70]);
    }
    await page.close();
  }
} finally {
  await writeFile(join(out, `${phase}.json`), JSON.stringify(results, null, 2));
  await browser.close();
}

if (phase === 'before') {
  expect(results.filter(row => row.width <= 768).map(row => ({
    width: row.width, fits: row.boardWidth === row.boardScrollWidth, workOrderCards: row.card,
    productCards: row.productCard, trendLabels: row.hideTrendLabelOverlap, unitCosts: row.barValues,
  }))).toEqual([375, 768].map(width => ({
    width, fits: true, workOrderCards: true, productCards: true, trendLabels: true, unitCosts: [19, 5],
  })));
}
