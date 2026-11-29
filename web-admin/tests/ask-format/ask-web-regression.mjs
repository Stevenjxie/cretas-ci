import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { chromium } from '@playwright/test';
import timeSeries from './fixtures/upload-time-series.json' with { type: 'json' };

const [phase, output, filter = '.*'] = process.argv.slice(2);
assert.ok(phase && output);
const origin = 'http://127.0.0.1:5197';
const events = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
const pick = (values, index) => values[index];
const locales = ['zh-CN', 'en-US', 'it-IT'];
const findings = JSON.parse(execFileSync('python', ['-X', 'utf8', '-c', [
  'import json, sys',
  'sys.path.append("smartbi")',
  'from types import SimpleNamespace',
  'from smartbi.services.insights.chart_facts import build_facts, render_fact',
  'ctx = SimpleNamespace(permission_tier="finance_visible", source_class="monetary", y_metric="cost", aggregation="sum", series_unit="万元", series_metric="cost", series_values=[123.45,76.55,53.1], series_labels=["Alpha", "Beta", "Gamma"], x_dim="product")',
  'fact = build_facts(ctx)[0]',
  'print(json.dumps({locale: render_fact(fact, locale) for locale in ("zh-CN", "en-US", "it-IT")}))',
].join('\n')], { cwd: new URL('../../../backend/python/', import.meta.url), encoding: 'utf8' }));

function scenario(id, locale, i) {
  if (id === 'B342') {
    const done = structuredClone(timeSeries[locale].monthly);
    delete done.blocks.items[0].timeSeries;
    done.charts[0].option.animation = false;
    return { question: pick(['每个月的日均产量是多少？', 'What is the daily average production by month?', 'Qual è la produzione media giornaliera per mese?'], i), done };
  }
  const finance = id === 'B316';
  const mean = pick(['均值', 'Average', 'Media'], i);
  const title = finance ? pick(['各产品成本', 'Cost by product', 'Costo per prodotto'], i)
    : pick(['产量与良品数', 'Production and good units', 'Produzione e pezzi conformi'], i);
  const labels = ['Alpha', 'Beta', 'Gamma'];
  const markLine = () => ({
    silent: true, label: { position: 'end', formatter: mean + ': {c}' },
    data: [{ type: 'average', name: mean }],
  });
  const series = finance ? [{ type: 'bar', name: title, data: [123.45, 76.55, 53.1] }]
    : [{ type: 'bar', name: pick(['产量', 'Production', 'Produzione'], i), data: [30, 42, 48], markLine: markLine() },
      { type: 'line', name: pick(['良品数', 'Good units', 'Pezzi conformi'], i), data: [31, 42, 47], markLine: markLine() }];
  const chart = { type: 'bar', title, option: {
    title: { text: title }, animation: false,
    legend: { show: !finance }, xAxis: { type: 'category', data: labels },
    yAxis: { type: 'value', name: finance ? '万元' : undefined }, series,
  } };
  return { question: title + '?', done: { success: true, answer: title, charts: [chart] } };
}

await mkdir(output, { recursive: true });
const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN'] });
const results = [];
try {
  for (const [i, locale] of locales.entries()) for (const width of [1440, 375]) for (const id of ['B316', 'B342', 'B317']) {
    const key = `${locale}-${width}-${id}`;
    if (!new RegExp(filter).test(key)) continue;
    const { question, done } = scenario(id, locale, i);
    const page = await browser.newPage({ viewport: { width, height: width === 375 ? 812 : 1000 }, locale, serviceWorkers: 'block' });
    const errors = [];
    const unexpected = [];
    let submits = 0;
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => {
      const request = route.request();
      const url = new URL(request.url());
      if (url.origin !== origin) return route.abort();
      if (!/^\/(api|smartbi-api)\//.test(url.pathname)) return route.continue();
      if (url.pathname.endsWith('/general-analysis-stream')) {
        assert.equal(request.postDataJSON().query, question);
        submits++;
        return route.fulfill({ contentType: 'text/event-stream',
          body: events('chunk', done.answer) + events('charts', done.charts) + events('done', done) });
      }
      const json = data => route.fulfill({ json: { success: true, data } });
      if (url.pathname.endsWith('/chart-insight')) {
        const finding = id === 'B316' ? findings[locale]
          : id === 'B342' ? done.blocks.conclusion.text
          : pick(['Alpha 产量 30，Gamma 产量 48。', 'Alpha output 30, Gamma output 48.', 'Produzione di Alpha 30, di Gamma 48.'], i);
        return json({ finding, source: 'rules' });
      }
      if (url.pathname.endsWith('/ai-intents/execute')) return json({ status: 'NOT_RECOGNIZED', intentRecognized: false });
      if (url.pathname.endsWith('/uploads')) return json([{ id: 73, fileName: 'Production.xlsx', status: 'COMPLETED' }]);
      if (/\/(feature-config|list-factory-templates|insight-log)$/.test(url.pathname)) return json([]);
      unexpected.push(request.method() + ' ' + url.pathname);
      return route.abort();
    });
    try {
      await page.goto(`${origin}/tests/ask-format/ask-format-qa.html?surface=page&locale=${locale}`, { timeout: 90_000 });
      const input = page.locator('.input-area input');
      await input.fill(question);
      await input.press('Enter');
      const answer = page.getByTestId('aiq-assistant-body').last();
      const chart = answer.locator('.chart-container').first();
      await chart.locator('canvas').first().waitFor({ timeout: 20_000 });
      await page.evaluate(() => document.fonts.ready);
      await answer.locator('.chart-insight-loading').waitFor({ state: 'hidden' });
      const labels = await page.evaluate(() => window.chartLabelBoxes([]));
      const series = await page.evaluate(() => window.chartRenderedSeries());
      const frame = await chart.boundingBox();
      const title = done.charts[0].title;
      const titleLines = labels.filter(({ label, corners }) => title.includes(label.trim()) && corners[0][1] < 60)
        .map(({ label }) => label.trim());
      const overflow = labels.filter(({ corners }) => corners.some(([x, y]) =>
        x < -1 || x > frame.width + 1 || y < -1 || y > frame.height + 1)).map(({ label }) => label);
      const averageLines = series.map(item => item.markLine?.data?.filter(marker => !Array.isArray(marker)
        && (marker.type === 'average' || marker.name === pick(['均值', 'Average', 'Media'], i))) ?? []);
      const meanLabels = labels.filter(({ label }) => label === pick(['均值: 40', 'Average: 40', 'Media: 40'], i));
      const finding = (await answer.locator('.chart-insight-finding').allTextContents()).join(' ');
      const warnings = await answer.locator('.message-warning, [role="status"], .subtle').allTextContents();
      const headings = await answer.locator('th').allTextContents();
      const rows = await answer.locator('tbody tr').allTextContents();
      const switchCount = await answer.locator('.view-switch').count();
      await chart.evaluate(el => el.scrollIntoView({ block: 'start', inline: 'nearest' }));
      await page.screenshot({ path: join(output, `${phase}-${key}.png`), fullPage: true, animations: 'disabled' });
      const checks = [];
      const check = (pass, detail) => { if (!pass) checks.push(detail); };
      check(submits === 1 && !errors.length && !unexpected.length, 'SSE/console/HTTP');
      if (id === 'B316') {
        check(finding.includes(pick(['123.45 万元', '1,234,500 CNY', '1.234.500 CNY'], i)), 'yuan display');
      }
      if (id === 'B342') {
        check(headings[1] === pick(['日均（kg）', 'Daily avg (kg)', 'Media giornaliera (kg)'], i), 'daily-average heading');
        check(rows.length === 4 && switchCount === 0, 'cached chart and table together');
        check(done.blocks.items[0].rows.every(([month, cell, days], index) => {
          const decimal = cell.display.replace('.', locale === 'it-IT' ? ',' : '.');
          return rows[index]?.replace(/\s+/g, ' ').trim() === `${month} ${decimal} ${days.display}`;
        }), 'monthly figures match the SSE values');
        check(titleLines.join('').replace(/\s/g, '') === title.replace(/\s/g, '')
          && titleLines.every(line => !/^[)）]+$/.test(line)), 'complete title with closing parenthesis attached');
      }
      if (id === 'B317') {
        check(averageLines[0].length === 1 && averageLines[1].length === 0, 'one primary average line');
        check(meanLabels.length === 1, 'one rendered mean label at 40');
        check(!overflow.length && frame.x >= 0 && frame.x + frame.width <= width + 1, 'chart labels inside viewport');
      }
      const seriesValues = series.map(item => item.data);
      check(JSON.stringify(seriesValues) === JSON.stringify(done.charts[0].option.series.map(item => item.data)), 'chart values match the SSE values');
      results.push({ key, question, titleLines, overflow, frame, averageLines, meanLabels, seriesValues, finding, warnings, headings, rows, switchCount, submits, errors, unexpected, checks });
      console.log(JSON.stringify({ key, checks, titleLines, overflow, finding }));
    } finally {
      await page.close();
    }
  }
} finally {
  await writeFile(join(output, `${phase}-readings.json`), JSON.stringify(results, null, 2));
  await browser.close();
}
assert.ok(results.length);
assert.deepEqual(results.flatMap(({ key, checks }) => checks.map(check => key + ': ' + check)), []);
