import assert from 'node:assert/strict';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from '@playwright/test';
import * as XLSX from 'xlsx';

const [output, version = 'after', port = '5179'] = process.argv.slice(2);
const origin = `http://127.0.0.1:${port}`;
await mkdir(output, { recursive: true });
const dates = Array.from({ length: 10 }, (_, i) => `2026-08-${15 + i}`);
const result = (text, emphasis, items) => ({ schema: 1, conclusion: { text, emphasis }, items });
const calculation = (formula) => ({
  type: 'details', kind: 'calculation', title: '系统按数据计算，看怎么算的',
  fields: ['日期', '产量'], filter: '仅有日期和有效指标的明细行', scope: '纳入计算：270 行',
  formula, dateRange: ['2026-08-08', '2026-11-05'],
});
const cell = (value, display = value.toFixed(2)) => ({ value, display });
const codes = ['C01', 'A01', 'B01', ...Array.from({ length: 21 }, (_, i) => `P${String(i + 1).padStart(2, '0')}`)];
const quantities = [13543.2, 11880, 10216.8, ...codes.slice(3).map((_, i) => 130 + i)];
const total = quantities.reduce((sum, n) => sum + n, 0);
const average = [394.77, 396.98, 395.2, 400.94];
const months = ['2026-08', '2026-09', '2026-10', '2026-11'];
const groupedRows = codes.map((code, i) => [code, cell(quantities[i]), cell(quantities[i] / total * 100)]);
const ranked = codes.map((_, i) => i).sort((a, b) => quantities[b] - quantities[a]);
const groupChart = (labels, values, title) => ({ type: 'bar', title, option: {
  title: { text: title }, tooltip: { trigger: 'axis' }, animation: false,
  xAxis: { type: 'category', data: labels }, yAxis: { type: 'value', name: 'kg' },
  series: [{ name: '产量', type: 'bar', data: values }],
} });
const cases = [
  {
    id: 'metrics', question: '日最高和最低产量分别是多少？',
    answer: `日最高产量：416.10 kg（${dates.join(', ')} · 共 10 天并列）\n日最低产量：376.32 kg（2026-08-08）\n实际记录范围 2026-08-08 至 2026-11-05，共 90 天。`,
    blocks: result('日最高 416.10 kg，日最低 376.32 kg。', ['416.10 kg', '376.32 kg'], [
      { type: 'metrics', items: [{ label: '最高', display: '416.10 kg', context: `${dates.slice(0, 3).join('、')} 等 10 天` },
        { label: '最低', display: '376.32 kg', context: '2026-08-08' }] },
      { type: 'details', kind: 'dates', title: '看全部日期', items: [{ label: '最高', values: dates }] },
      { type: 'note', text: '实际记录范围 2026-08-08 至 2026-11-05，共 90 天。' },
      calculation('先汇总每天的记录，再求日极值。'),
    ]),
    charts: [groupChart(dates, dates.map(() => 416.1), '每日产量')],
  },
  {
    id: 'table', question: '每个产品的产量合计及占比',
    answer: groupedRows.map(([label, amount, share]) => `${label}: ${amount.display} kg (${share.display}%)`).join('\n'),
    blocks: result('C01 产量最高，为 13,543.20 kg。', ['13,543.20 kg'], [{
      type: 'table', columns: [{ label: '产品', kind: 'text' }, { label: '产量', kind: 'number', unit: 'kg' },
        { label: '占比', kind: 'percent', unit: '%' }],
      rows: ranked.map(i => groupedRows[i]), chartRowIndices: ranked,
      rowCount: groupedRows.length, previewRows: 10, initialView: 'table', tableCollapsed: false,
    }, calculation('按组求和，再除以全部明细合计。')]),
    charts: [groupChart(codes, quantities, '按产品汇总产量')],
  },
  {
    id: 'series', question: '每个月的日均产量是多少？',
    answer: months.map((month, i) => `${month}: ${average[i]} kg (${[24, 30, 31, 5][i]} 天)`).join('\n'),
    blocks: result('2026-11 的日均产量最高，为 400.94 kg。', ['400.94 kg'], [{
      type: 'table', columns: [{ label: '月', kind: 'text' }, { label: '日均产量', kind: 'number', unit: 'kg' },
        { label: '有记录天数', kind: 'number' }],
      rows: months.map((month, i) => [month, cell(average[i]), cell([24, 30, 31, 5][i], String([24, 30, 31, 5][i]))]),
      rowCount: 4, chartRowIndices: [0, 1, 2, 3], previewRows: 4, initialView: 'chart', tableCollapsed: false,
    }, { type: 'note', text: '部分周期的记录未覆盖整期，比较时请留意有记录天数。' },
    calculation('先按日期汇总，再除以当月有记录的天数。')]),
    charts: [groupChart(months, average, '2026-11 的日均产量最高，为 400.94 kg。')],
  },
  {
    id: 'fields', question: '蒸汽压力是多少？',
    answer: '这张表里没有蒸汽压力。',
    blocks: result('当前数据源没有「蒸汽压力」，无法回答。', [], [
      { type: 'details', kind: 'fields', title: '可用字段', fields: ['日期', '产品名称', '单位', '产量', '良品数'],
        followUps: [{ label: '看合计', question: '「产量」合计是多少？' }, { label: '看日均', question: '「产量」的日均是多少？' }] },
    ]),
  },
  {
    id: 'fallback', question: '为什么最高和最低差这么多？',
    answer: '两天相差 **39.78 kg**，这张表里查不到原因。\n\n表里有日期和产量，缺少设备、班次和停机的记录。可以先按产品拆分，再对照当天的工单。',
  },
];

const event = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
const browser = await chromium.launch({ headless: false });
const metrics = [];
try {
  const requested = version === 'before' ? cases.slice(0, 1)
    : version === 'r1' ? cases.filter(fixture => ['table', 'series'].includes(fixture.id)) : cases;
  for (const fixture of requested) {
    await writeFile(join(output, `${fixture.id}-answer.txt`), fixture.answer);
    for (const width of [1440, 375]) {
      const page = await browser.newPage({ viewport: { width, height: width === 375 ? 812 : 1000 }, locale: 'zh-CN' });
      page.setDefaultTimeout(60_000);
      await page.addInitScript(() => {
        Object.defineProperty(navigator, 'clipboard', { value: {
          write: async ([item]) => {
            window.copiedTable = await (await item.getType('text/html')).text();
          },
          writeText: async text => { window.copiedPlain = text; },
        } });
      });
      const requests = [];
      const errors = [];
      await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin) return route.abort();
        if (!/^\/(api|smartbi-api)\//.test(url.pathname)) return route.continue();
        if (url.pathname.endsWith('/general-analysis-stream')) {
          const query = route.request().postDataJSON().query;
          requests.push(query);
          const followUp = query !== fixture.question;
          const answer = followUp ? '合计 35,640.00 kg。' : fixture.answer;
          const charts = followUp ? [] : fixture.charts ?? [];
          const blocks = !followUp && fixture.blocks;
          return route.fulfill({ contentType: 'text/event-stream',
            body: event('chunk', answer) + event('charts', charts) + event('done', { success: true, answer, charts, ...(blocks ? { blocks } : {}) }) });
        }
        if (url.pathname.endsWith('/ai-intents/execute')) {
          return route.fulfill({ json: { success: true, data: { status: 'NOT_RECOGNIZED', intentRecognized: false } } });
        }
        if (url.pathname.endsWith('/uploads')) {
          return route.fulfill({ json: { success: true, data: [{ id: 1, fileName: '生产记录.xlsx', status: 'COMPLETED' }] } });
        }
        return route.fulfill({ json: { success: true, data: [] } });
      });
      page.on('pageerror', error => errors.push(error.message));
      await page.goto(`${origin}/tests/ask-format/ask-format-qa.html?surface=page`, { waitUntil: 'domcontentloaded', timeout: 90_000 });
      await page.locator('.input-area input').fill(fixture.question);
      await page.getByTestId('aiq-input-area').getByText('发送').click();
      const structured = version !== 'before' && fixture.blocks;
      const body = structured ? page.getByTestId('ai-answer-blocks') : page.locator('.message-text.markdown-body').last();
      await body.filter({ hasText: structured ? fixture.blocks.conclusion.text : fixture.answer.split(/[：*\n]/)[0] }).waitFor({ timeout: 30000 });
      await page.evaluate(() => document.fonts.ready);
      if (fixture.id === 'series') await body.locator('canvas').waitFor();
      if (fixture.id === 'metrics' && structured) await body.locator('details[data-kind="dates"] summary').click();
      await body.evaluate(element => element.scrollIntoView({ block: 'start' }));
      const readout = await body.evaluate(element => ({
        pageWidth: document.documentElement.scrollWidth, width: element.clientWidth, scrollWidth: element.scrollWidth,
        fontSize: getComputedStyle(element).fontSize, lineHeight: getComputedStyle(element).lineHeight,
        minimum: Math.min(...[...element.querySelectorAll('*')].filter(node => node.getBoundingClientRect().height && node.childNodes.length
          && [...node.childNodes].some(child => child.nodeType === Node.TEXT_NODE && child.textContent.trim()))
          .map(node => parseFloat(getComputedStyle(node).fontSize))),
      }));
      if (structured) {
        assert.equal(readout.fontSize, '16px');
        assert.equal(readout.lineHeight, '24px');
        assert.ok(readout.minimum >= 13 && readout.scrollWidth <= readout.width && readout.pageWidth <= width, JSON.stringify(readout));
      }
      const image = `${version}-${fixture.id}-${width}.png`;
      let chartLayout;
      if (fixture.id === 'series' && structured) {
        chartLayout = await page.evaluate(() => window.structuredChartLayout());
        assert.ok(chartLayout.plotHeight >= (width === 375 ? 200 : 260), JSON.stringify(chartLayout));
        assert.equal(chartLayout.rotation, 0);
        assert.equal(chartLayout.titleVisible, false);
        const labels = await page.evaluate(names => window.chartLabelBoxes(names), months);
        const yTicks = await page.evaluate(() => window.chartLabelBoxes(['0', '100', '200', '300', '400', '500']));
        assert.equal(labels.length, 4, JSON.stringify(await page.evaluate(() => window.chartLabelBoxes([]))));
        assert.ok(yTicks.length >= 3);
        for (const [boxes, axis] of [[labels, 0], [yTicks, 1]]) {
          const ranges = boxes.map(box => {
            const coords = box.corners.map(corner => corner[axis]);
            return [Math.min(...coords), Math.max(...coords)];
          }).sort((a, b) => a[0] - b[0]);
          assert.ok(ranges.slice(1).every((range, index) => range[0] >= ranges[index][1]),
            `Axis ${axis} overlap: ${JSON.stringify(ranges)}`);
        }
        await body.locator('.chart-insight-finding').waitFor();
      }
      if (fixture.id === 'table' && structured) {
        assert.match(await body.locator('tbody tr').first().innerText(), /13,543\.20/);
        assert.equal(await body.locator('.chart-insight-finding').count(), 0);
      }
      await page.screenshot({ path: join(output, image), animations: 'disabled' });
      if (fixture.id === 'table' && structured) {
        assert.equal(await body.locator('tbody tr').count(), 10);
        assert.equal(await body.locator('.share-track').first().isVisible(), width === 1440);
        await body.getByRole('button', { name: '复制', exact: true }).click();
        await page.waitForFunction(() => window.copiedTable?.includes('P01'));
        const pendingDownload = page.waitForEvent('download');
        await body.getByRole('button', { name: '导出 Excel' }).click();
        const download = await pendingDownload;
        const file = join(output, `table-${width}.xlsx`);
        await download.saveAs(file);
        const workbook = XLSX.read(await readFile(file));
        const [sheet] = workbook.SheetNames;
        const rows = XLSX.utils.sheet_to_json(workbook.Sheets[sheet], { header: 1 });
        assert.equal(rows.length, 25);
        const [code, amount, share] = groupedRows[ranked.at(-1)];
        assert.deepEqual(rows.at(-1), [code, amount.value, share.value]);
        await body.getByRole('button', { name: '看全部 24 行' }).click();
        assert.equal(await body.locator('tbody tr').count(), 24);
      }
      if (fixture.id === 'series' && structured) {
        await body.getByRole('button', { name: '表', exact: true }).click();
        assert.equal(await body.locator('tbody tr').count(), 4);
        assert.equal(await body.locator('.chart-insight-finding').count(), 0);
        assert.match(await body.locator('tbody tr').last().innerText(), /400\.94\s+5/);
        await body.getByRole('button', { name: '图', exact: true }).click();
        await body.locator('canvas').waitFor();
      }
      if (fixture.id === 'fields' && structured) {
        await body.getByRole('button', { name: '看合计' }).click();
        await page.locator('.message-text.markdown-body').last().filter({ hasText: '合计' }).waitFor();
        assert.deepEqual(requests, [fixture.question, '「产量」合计是多少？']);
        assert.equal(await page.getByTestId('aiq-user-bubble').last().innerText(), '看合计');
      }
      assert.deepEqual(errors, []);
      assert.equal(requests.length, fixture.id === 'fields' && structured ? 2 : 1);
      metrics.push({ image, case: fixture.id, viewport: width, question: fixture.question, requests, ...readout, chartLayout });
      await page.close();
    }
  }
} finally {
  await writeFile(join(output, `${version}-blocks-metrics.json`), JSON.stringify(metrics, null, 2));
  await browser.close();
}
