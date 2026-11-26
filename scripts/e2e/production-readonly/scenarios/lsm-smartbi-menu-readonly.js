'use strict';

const { runReadOnlyPageScenario } = require('./_shared');

const id = 'lsm-smartbi-menu-readonly';
const HUB = '/smart-bi/analysis-hub';
const extra = [
  ['财务', `${HUB}?tab=finance`], ['销售', `${HUB}?tab=sales`],
  ['趋势', `${HUB}?tab=trend`], ['KPI 看板', `${HUB}?tab=kpi`],
  ['指标中心', `${HUB}?tab=kpi&sub=indicator`], ['工厂图表', `${HUB}?tab=factory`],
  ['AI 问答', '/smart-bi/analysis?tab=query'],
  ['生产数据分析', '/production/analysis-query?tab=data-analysis'],
  ['BOM 用量对比', '/production/analysis-query?tab=bom-achievement'],
  ['工序投入产出', '/production/analysis-query?tab=process-io'],
  ['人效分析', '/production/analysis-query?tab=labor-efficiency'],
  ['成本分析', '/production-analytics/cost'], ['质量分析', '/quality/inspections'],
];

async function capture(page, ctx, label, screenshots) {
  await page.waitForLoadState('networkidle', { timeout: 6000 }).catch(() => {});
  const evidence = await page.locator('main').first().evaluate(el => {
    const visible = node => node.getBoundingClientRect().width > 0 && node.getBoundingClientRect().height > 0;
    const text = el.innerText;
    return {
      charts: [...el.querySelectorAll('canvas, [_echarts_instance_] svg')].filter(visible).length,
      analyses: [...el.querySelectorAll('.chart-insight, .insight-content, [data-testid="blacklake-chart-analysis"]')].filter(visible).length,
      summary: text.includes('综合分析'),
      dateInputs: [...el.querySelectorAll('input')].filter(node => visible(node) && /^\d{4}-\d{2}-\d{2}$/.test(node.value)).map(node => node.value),
      sourceLines: text.split('\n').filter(line => /黑湖|数据来源|数据源|暂无|缺少|无数据|暂未|加载失败/.test(line)).slice(0, 16),
    };
  }, undefined, { timeout: 5000 }).catch(error => ({ captureError: error.message.split('\n')[0] }));
  const url = new URL(page.url());
  const screenshot = await ctx.screenshot(`${id}-${screenshots.length + 1}`, { fullPage: true });
  screenshots.push(screenshot);
  return { label, route: url.pathname + url.search, ...evidence, screenshot };
}

module.exports = {
  id, defaultEnabled: false,
  validateFactory(factoryId) {
    if (factoryId !== 'LIUSHANMEN') throw new Error('This census requires the LIUSHANMEN login');
  },
  async run(ctx) {
    const pages = [];
    const result = await runReadOnlyPageScenario(ctx, {
      id, path: '/smart-bi/dashboard',
      async inspect(page) {
        const screenshots = [];
        const title = page.locator('.app-sidebar .el-sub-menu__title').filter({ hasText: /^数据与分析$/ }).first();
        const group = title.locator('..');
        await title.waitFor({ timeout: 15000 });
        if (!await group.evaluate(el => el.classList.contains('is-opened'))) await title.click();
        const leaves = group.locator('.el-menu-item');
        const menu = await leaves.locator('.menu-title-copy').allTextContents();
        for (const label of menu) {
          try {
            const before = page.url();
            if (!await group.evaluate(el => el.classList.contains('is-opened'))) await title.click();
            const leaf = leaves.filter({ has: page.getByText(label, { exact: true }) }).first();
            const active = await leaf.evaluate(el => el.classList.contains('is-active'));
            await leaf.click({ timeout: 5000 });
            if (!active) await page.waitForURL(url => url.href !== before, { timeout: 5000 });
            pages.push(await capture(page, ctx, label, screenshots));
          } catch (error) {
            pages.push({ label, captureError: error.message.split('\n')[0] });
          }
        }
        for (const [label, path] of extra) {
          await page.goto(new URL(path, ctx.baseUrl).href, { waitUntil: 'domcontentloaded' });
          await page.locator('main').first().waitFor({ timeout: 10000 }).catch(() => {});
          pages.push(await capture(page, ctx, label, screenshots));
        }
        return { menu, screenshots, assessment: menu.length && pages.every(row => !row.captureError)
          ? undefined : { result: 'UNVERIFIED', rootCauseClass: 'tool' } };
      },
    });
    result.pageEvidence.push(...pages);
    return result;
  },
};
