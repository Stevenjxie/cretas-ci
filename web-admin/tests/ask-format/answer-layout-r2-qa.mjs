import assert from 'node:assert/strict';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from '@playwright/test';

const [output, phase, port = '5189', scenario, onlyWidth, onlyLocale] = process.argv.slice(2);
const origin = `http://127.0.0.1:${port}`;
const routePath = '/smart-bi/analysis?tab=query';
const reports = [];
const locales = {
  'zh-CN': ['发送', '表', '图', '有用', '不准确', '当前数据源没有「蒸汽压力」，无法回答。', '可用字段', '看合计', '看日均', '查看「产量」合计', '查看「产量」日均', '每日产量'],
  'en-US': ['Send', 'Table', 'Chart', 'Helpful', 'Inaccurate', 'The data source does not contain steam pressure, so the question cannot be answered.', 'Available fields', 'See the total', 'See the daily average', 'What is the total for «产量»?', 'What is the daily average for «产量»?', 'Daily output'],
  'it-IT': ['Invia', 'Tabella', 'Grafico', 'Utile', 'Imprecisa', 'La fonte non contiene i campi necessari per rispondere.', 'Campi disponibili', 'Vedi il totale', 'Vedi la media giornaliera', 'Qual è il totale di «产量»?', 'Qual è la media giornaliera di «产量»?', 'Produzione giornaliera'],
};
const uploadTimeSeries = JSON.parse(await readFile(new URL('./fixtures/upload-time-series.json', import.meta.url), 'utf8'));
const products = ['C01', 'A01', 'B01'];
const fields = ['日期', '产品ID', '产品名称', '单位', '产量', '良品数', '来源主键'];
const clearChat = { 'zh-CN': '清空对话', 'en-US': 'Clear chat', 'it-IT': 'Svuota chat' };
const event = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
const number = value => ({ value, display: value.toFixed(2) });

function fixture(id, words, locale) {
  const wire = uploadTimeSeries[locale][id === 'no-share' ? 'product' : id];
  if (wire) return { ...wire, cacheToken: 'fixture-only' };
  const [, , , , , refusal, available, total, average, totalQuestion, averageQuestion, dailyTitle] = words;
  const shares = id === 'shares';
  const labels = products;
  const title = dailyTitle;
  const values = [13543.20, 11880, 10216.80];
  const conclusion = id === 'missing' ? refusal : `${labels[0]} · ${values[0]}`;
  const table = { type: 'table', columns: [{ label: fields[1], kind: 'text' },
    { label: fields[4], kind: 'number', unit: 'kg' }, ...(shares ? [{ label: '%', kind: 'percent' }] : [])],
  rows: labels.map((label, i) => [label, number(values[i]), ...(shares ? [number([38, 33.33, 28.67][i])] : [])]),
  rowCount: labels.length, previewRows: labels.length, initialView: 'table', tableCollapsed: false };
  const details = { type: 'details', kind: 'fields', title: available, fields,
    followUps: [{ label: total, question: totalQuestion }, { label: average, question: averageQuestion }] };
  const charts = id === 'missing' ? [] : [{ type: 'bar', title, option: {
    animation: false, title: { text: title }, xAxis: { type: 'category', data: labels }, yAxis: { type: 'value' },
    series: [{ type: 'bar', data: values }],
  } }];
  return { success: true, answer: conclusion, charts, cacheToken: 'fixture-only',
    blocks: { schema: 1, conclusion: { text: conclusion, emphasis: [] }, items: [id === 'missing' ? details : table] } };
}

await mkdir(output, { recursive: true });
const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN'] });
try {
  for (const [locale, words] of Object.entries(locales)) for (const width of [375, 768, 1440]) {
    if ((onlyLocale && locale !== onlyLocale) || (onlyWidth && width !== Number(onlyWidth))) continue;
    const page = await browser.newPage({ locale, viewport: { width, height: width === 375 ? 812 : 960 } });
    const [send, tableButton, chartButton, helpful, inaccurate, refusal, available, total, average, totalQuestion] = words;
    page.setDefaultTimeout(60_000);
    const errors = [];
    const requests = [];
    const votes = [];
    let id;
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', msg => { if (msg.type() === 'error') console.error(msg.text()); });
    await page.addInitScript(locale => {
      localStorage.setItem('cretas_user', JSON.stringify({ id: 1, username: 'fixture', userType: 'factory',
        factoryUser: { factoryId: 'F006', role: 'factory_super_admin', factoryType: 'FACTORY' } }));
      localStorage.setItem('cretas:web-locale:["factory",1,"F006"]', locale);
    }, locale);
    await page.route('**/*', route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) return route.abort();
      if (!/^\/(api|smartbi-api)\//.test(url.pathname)) return route.continue();
      if (url.pathname.endsWith('/general-analysis-stream')) {
        const query = route.request().postDataJSON().query;
        requests.push(query);
        const result = fixture(query === `Fixture ${id}` ? id : 'no-share', words, locale);
        return route.fulfill({ contentType: 'text/event-stream', body: event('chunk', result.answer)
          + event('charts', result.charts) + event('done', result) });
      }
      if (url.pathname.endsWith('/analysis-feedback')) {
        votes.push(route.request().postDataJSON());
        return route.fulfill({ json: { success: true, removed: true } });
      }
      const data = url.pathname.endsWith('/permissions/current') ? { analytics: 'rw', dashboard: 'r' }
        : url.pathname.endsWith('/ai-intents/execute') ? { status: 'NOT_RECOGNIZED', intentRecognized: false }
          : url.pathname.endsWith('/uploads') ? [{ id: 1, fileName: 'Fixture.xlsx', sheetName: 'Fixture', status: 'COMPLETED' }] : [];
      return route.fulfill({ json: { success: true, data } });
    });
    await page.goto(`${origin}${routePath}`, { waitUntil: 'domcontentloaded' });
    await page.locator('.app-layout .app-sidebar').waitFor({ state: 'attached' });
    await page.locator('.app-layout .workspace-tab-container.active').waitFor();
    for (id of scenario ? [scenario] : ['monthly', 'daily', 'batch', 'shares', 'no-share', 'missing']) {
      if (requests.length) await page.getByRole('button', { name: clearChat[locale], exact: true }).click();
      await page.locator('.input-area input').fill(`Fixture ${id}`);
      await page.getByTestId('aiq-input-area').getByRole('button', { name: send, exact: true }).click();
      const body = page.getByTestId('ai-answer-blocks');
      await body.waitFor().catch(async error => {
        console.error({ locale, width, id, requests, errors, answer: await page.locator('.chat-message').allInnerTexts() });
        throw error;
      });
      const message = page.locator('.chat-message').filter({ has: body });
      if (['daily', 'monthly'].includes(id)) await body.locator('canvas').waitFor();
      await page.evaluate(() => document.fonts.ready);
      await page.locator('.el-message').first().waitFor({ state: 'hidden' });
      await body.evaluate(element => element.scrollIntoView({ block: 'start' }));
      const result = await message.evaluate(async element => {
        const chartElement = element.querySelector('.chart-container');
        const echarts = chartElement && (await import('/src/utils/echarts.ts')).default.getInstanceByDom(chartElement);
        const option = echarts?.getOption();
        const xAxis = option?.xAxis[0];
        const plotHeight = echarts?.getModel().getComponent('grid').coordinateSystem.getRect().height;
        const dateLabels = echarts?.getZr().storage.getDisplayList().filter(item => !item.invisible && !item.ignore
          && /^\d{4}-\d{2}(?:-\d{2})?$/.test(item.style?.text ?? ''));
        const axisLabels = dateLabels?.map(item => item.style.text);
        const labelsFit = dateLabels?.every(item => {
          const { x, y, width, height } = item.getBoundingRect();
          const [a, , c, , e] = item.transform ?? [1, 0, 0, 1, 0, 0];
          const corners = [[x, y], [x + width, y], [x, y + height], [x + width, y + height]];
          const xs = corners.map(([u, v]) => a * u + c * v + e);
          return Math.min(...xs) >= 0 && Math.max(...xs) <= chartElement.clientWidth;
        });
        const table = element.querySelector('.result-table');
        return { viewportWidth: window.innerWidth, documentClientWidth: document.documentElement.clientWidth,
          documentWidth: document.documentElement.scrollWidth, bodyWidth: document.body.scrollWidth,
          assistantWidth: element.clientWidth, assistantScrollWidth: element.scrollWidth,
          chartHeight: chartElement?.getBoundingClientRect().height, plotHeight, rotation: xAxis?.axisLabel.rotate, axisLabels, labelsFit,
          chartType: option?.series[0]?.type, chartPoints: option?.series[0]?.data?.length,
          chartAboveTable: !!chartElement && !!table && chartElement.getBoundingClientRect().bottom <= table.getBoundingClientRect().top,
          visibleRows: [...element.querySelectorAll('tbody tr')].filter(row => row.getClientRects().length).length,
          viewSwitch: !!element.querySelector('.view-switch'),
          views: [...element.querySelectorAll('.view-switch button')].map(button => button.textContent.trim()),
          bars: [...element.querySelectorAll('.share-track span')].filter(bar => bar.getClientRects().length).map(bar => bar.style.width),
          feedback: [...element.querySelectorAll('.message-feedback button')].map(button => button.textContent.trim()),
          questionText: element.querySelector('.answer-blocks').innerText };
      });
      const image = `${phase}-${locale}-${width}-${id}.png`;
      await page.screenshot({ path: join(output, image), fullPage: true, animations: 'disabled' });
      reports.push({ locale, width, id, image, ...result });
      if (id === 'daily') {
        await body.getByRole('button', { name: tableButton, exact: true }).click();
        assert.equal(await body.locator('tbody tr').count(), 10);
        assert.equal(await body.locator('canvas').count(), 0);
        await body.getByRole('button', { name: chartButton, exact: true }).click();
        await body.locator('canvas').waitFor();
      }
      if (phase !== 'after') continue;
      assert.equal(result.viewportWidth, width);
      assert.equal(result.documentWidth, result.documentClientWidth);
      assert.ok(result.bodyWidth <= result.documentClientWidth);
      assert.ok(result.assistantScrollWidth <= result.assistantWidth);
      if (id === 'monthly') {
        assert.equal(result.chartType, 'bar');
        assert.equal(result.chartAboveTable, true);
        assert.equal(result.viewSwitch, false);
        assert.equal(result.visibleRows, 4);
        assert.ok(result.chartHeight < 220);
      }
      if (id === 'daily') {
        assert.deepEqual(result.views, [chartButton, tableButton]);
        assert.ok(result.chartHeight >= 220);
        assert.ok(result.plotHeight >= 220);
        assert.equal(result.rotation, 0);
        assert.ok(result.axisLabels.length > 0 && result.axisLabels.length <= 8, JSON.stringify(result.axisLabels));
        assert.equal(result.labelsFit, true);
        assert.equal(result.chartPoints, 90);
        assert.equal(result.visibleRows, 0);
        assert.equal(result.axisLabels.at(-1), uploadTimeSeries[locale].daily.charts[0].option.xAxis.data.at(-1));
      }
      if (id === 'batch') {
        assert.equal(result.visibleRows, 13);
        assert.equal(result.chartType, undefined);
      }
      if (id === 'shares') assert.deepEqual(result.bars, ['38%', '33.33%', '28.67%']);
      if (id === 'no-share') assert.deepEqual(result.bars, []);
      assert.deepEqual(result.feedback, id === 'missing' ? [] : [inaccurate]);
      if (id === 'missing') {
        assert.deepEqual(result.questionText.split('\n').filter(Boolean), [refusal, `${available} · ${fields.join(' · ')}`, total, average]);
        await body.getByRole('button', { name: total, exact: true }).click();
        await page.waitForFunction(() => document.querySelectorAll('[data-testid="ai-answer-blocks"]').length === 2);
        assert.equal(requests.at(-1), totalQuestion);
      }
      if (id === 'no-share') {
        assert.equal(await message.getByRole('button', { name: helpful, exact: true }).count(), 0);
        assert.equal(votes.length, 0);
        const response = page.waitForResponse(response => response.url().endsWith('/analysis-feedback'));
        await message.getByRole('button', { name: inaccurate, exact: true }).click();
        await response;
        assert.equal(votes.pop().cache_token, 'fixture-only');
      }
    }
    const requestsBeforeReload = requests.length;
    await page.reload();
    await page.locator('.input-area input').waitFor();
    assert.equal(await page.getByTestId('ai-answer-blocks').count(), 0);
    assert.equal(requests.length, requestsBeforeReload);
    const image = `${phase}-${locale}-${width}-refresh.png`;
    await page.screenshot({ path: join(output, image), fullPage: true, animations: 'disabled' });
    reports.push({ locale, width, id: 'refresh', image, priorAnswers: requestsBeforeReload, restoredAnswers: 0 });
    assert.deepEqual(errors, []);
    await page.close();
  }
} finally {
  await writeFile(join(output, `${phase}.json`), JSON.stringify(reports, null, 2));
  await browser.close();
}
