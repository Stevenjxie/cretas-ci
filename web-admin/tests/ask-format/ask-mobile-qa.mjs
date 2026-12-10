import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from '@playwright/test';
import zh from '../../src/locales/zh-CN/common.json' with { type: 'json' };
import en from '../../src/locales/en-US/common.json' with { type: 'json' };
import it from '../../src/locales/it-IT/common.json' with { type: 'json' };

const [output, port = '5187', filter = '.*', variant] = process.argv.slice(2);
assert.ok(output, 'Pass an output directory.');
const origin = 'http://127.0.0.1:' + port;
const wanted = new RegExp(filter);
const screens = [{ width: 375, height: 812 }, { width: 390, height: 844 }, { width: 768, height: 1024 }, { width: 1440, height: 1000 }];
const languages = [['zh-CN', zh], ['en-US', en], ['it-IT', it]];
const reportId = 73;
const uploadName = 'Production.xlsx';
const fields = ['Product ID', 'Output', 'Defect rate'];
const categories = variant === '--six-categories'
  ? ['Packaging A12', 'Packaging B57', 'Packaging C23', 'Packaging D87', 'Packaging E05', 'Packaging F42']
  : ['Product A12', 'Product B57', 'Product C23', 'Product D87'];
const values = [32.4, 45.7, 38.1, 24.3, 28.3, 36.1].slice(0, categories.length);
const numericCell = value => ({ value, display: value.toFixed(2) });
const event = (name, data) => 'event: ' + name + '\ndata: ' + JSON.stringify(data) + '\n\n';
const json = (route, data) => route.fulfill({ json: { success: true, data } });
const system = (word, catalog) => catalog['common.ask.' + word];
const han = /\p{Script=Han}/u;

function fixtures(lang) {
  const pick = (...values) => values[lang];
  const question = pick('请分析本期数据', 'Analyze this period', 'Analizza questo periodo');
  const conclusion = pick('本期生产记录已汇总。', 'The production records for this period are summarized below.', 'Di seguito il riepilogo della produzione del periodo.');
  const headline = pick('本期生产', 'Production this period', 'Produzione del periodo');
  const reportName = pick('本期经营简报', 'Business performance this period', 'Risultati aziendali del periodo');
  const refusal = pick('当前数据源没有蒸汽压力，无法回答。', 'The current data source has no steam pressure field.', 'La fonte dati attuale non contiene il campo della pressione del vapore.');
  const followUps = [{
    label: pick('看产量合计', 'See the total output', 'Vedi la produzione totale'),
    question: pick('「Output」合计是多少？', 'What is the total output?', 'Qual è la produzione totale?'),
  }, {
    label: pick('看日产量', 'See daily output', 'Vedi la produzione giornaliera'),
    question: pick('「Output」的日均是多少？', 'What is the daily average output?', 'Qual è la produzione media giornaliera?'),
  }];
  const columns = ['Product ID', 'Output', 'Defects', 'Scrap', 'Yield', 'Cost', 'Defect rate', 'Shift', 'Warehouse']
    .map((label, index) => ({ label, kind: index === 0 || index >= 7 ? 'text' : index === 6 ? 'percent' : 'number' }));
  const rows = Array.from({ length: 24 }, (_, i) => [
    'Product ' + (i + 101), numericCell(5000 - 53 * i), numericCell(i + 4), numericCell(i),
    numericCell(98.5 - i / 7), numericCell(23.44 + i), numericCell(1.5 + i / 7), 'Day', 'WH-051',
  ]);
  const wide = ['| ' + columns.map(c => c.label).join(' | ') + ' |',
    '| ' + columns.map(() => '---').join(' | ') + ' |',
    ...rows.slice(0, 4).map(row => '| ' + row.map(c => typeof c === 'string' ? c : c.display).join(' | ') + ' |'),
  ].join('\n');
  function blocks(text, items, emphasis = []) {
    return { schema: 1, conclusion: { text, emphasis }, items };
  }
  function chart(dual) {
    const title = '按「Product ID」汇总「' + (dual ? 'Production output and defect rate' : 'Output') + '」';
    const left = { type: 'value', min: 0, max: 50, interval: 10, name: 'kg' };
    return {
      type: 'bar', title,
      option: {
        title: { text: title, left: 'center', subtext: dual ? 'kg / %' : undefined },
        grid: { top: 56, bottom: '3%', left: '4%', right: '5%', containLabel: true },
        legend: { top: 42, data: dual ? ['Output', 'Defect rate'] : ['Output'], show: dual },
        tooltip: { trigger: 'axis' }, animation: false,
        xAxis: { type: 'category', data: categories },
        yAxis: dual ? [left, { type: 'value', min: 0, max: 10, interval: 2, name: '%', axisLabel: { formatter: '{value}%' } }] : left,
        series: [
          { name: 'Output', type: 'bar', data: values },
          ...(dual ? [{ name: 'Defect rate', type: 'line', yAxisIndex: 1, data: [1.2, 6.3, 2.4, 3.1, 4.8, 5.1].slice(0, categories.length) }] : []),
        ],
      },
    };
  }
  const chartTable = {
    type: 'table', columns: [{ label: fields[0], kind: 'text' }, { label: fields[1], kind: 'number', unit: 'kg' }],
    rows: categories.map((category, i) => [category, numericCell(values[i])]),
    chartRowIndices: categories.map((_, i) => i), rowCount: categories.length, previewRows: categories.length,
    initialView: 'chart', tableCollapsed: false,
  };
  const metrics = [
    { label: pick('最高', 'Highest', 'Massimo'), display: '416.10 kg', context: '2026-11-04' },
    { label: pick('最低', 'Lowest', 'Minimo'), display: '376.32 kg', context: '2026-11-08' },
  ];
  return {
    list: [
      { id: 'table', question, answer: '# ' + headline + '\n\n' + wide, blocks: blocks(conclusion, [{
        type: 'table', columns: columns.slice(0, 4), rows: rows.map(row => row.slice(0, 4)),
        rowCount: rows.length, previewRows: 10, initialView: 'table', tableCollapsed: false,
      }]) },
      { id: 'metrics', question, answer: conclusion, blocks: blocks(conclusion, [{ type: 'metrics', items: metrics }, {
        type: 'details', kind: 'calculation', title: pick('看怎么算的', 'How this was calculated', 'Come è stato calcolato'),
        fields, filter: pick('有效记录', 'Valid records', 'Record validi'), formula: 'MAX / MIN', scope: '2026-11', dateRange: ['2026-11-01', '2026-11-20'],
      }]) },
      { id: 'bar', question, answer: conclusion, blocks: blocks(conclusion, [chartTable]), charts: [chart(false)] },
      { id: 'dual', question, answer: '# ' + headline + '\n\n' + conclusion, charts: [chart(true)], logId: 21 },
      { id: 'refusal', question, answer: refusal, blocks: blocks(refusal, [{
        type: 'details', kind: 'fields', title: pick('可用字段', 'Available fields', 'Campi disponibili'), fields, followUps,
      }]), followUps },
      { id: 'report', answer: '# ' + reportName + '\n\n' + conclusion + '\n\n' + wide },
    ],
    followUpAnswer: pick('合计：25 kg。', 'Total: 25 kg.', 'Totale: 25 kg.'),
  };
}

async function installRoutes(page, fixture, followUpAnswer, requests) {
  await page.route('**/*', async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== origin) {
      requests.blocked.push(url.origin + url.pathname);
      return route.abort();
    }
    const path = url.pathname;
    if (!/^\/(api|smartbi-api)\//.test(path)) {
      if (['document', 'script', 'stylesheet', 'image', 'font'].includes(request.resourceType())) return route.continue();
      requests.unexpected.push(request.method() + ' ' + path);
      return route.abort();
    }
    requests.api.push(request.method() + ' ' + path);
    if (path.endsWith('/general-analysis-stream')) {
      const { query } = request.postDataJSON();
      requests.queries.push(query);
      const isInitial = query === fixture.question;
      const answer = isInitial ? fixture.answer : followUpAnswer;
      const charts = isInitial ? fixture.charts ?? [] : [];
      const blocks = isInitial && fixture.blocks;
      return route.fulfill({ contentType: 'text/event-stream',
        body: event('chunk', answer) + event('charts', charts) + event('done', {
          success: true, answer, charts, log_id: fixture.logId, ...(blocks ? { blocks } : {}),
        }) });
    }
    if (path.endsWith('/ai-intents/execute')) return json(route, { status: 'NOT_RECOGNIZED', intentRecognized: false });
    if (path.endsWith('/uploads')) return json(route, [{ id: 1, fileName: uploadName, status: 'COMPLETED' }]);
    if (path.endsWith('/list-factory-templates')) return route.fulfill({ json: { success: true, templates: [
      { code: 'monthly_trend', isRecommended: true, materializationCount: 1 },
      { code: 'category_distribution', isRecommended: true, materializationCount: 2 },
      { code: 'anomaly_detection', isRecommended: false, materializationCount: 2 },
      { code: 'pareto_analysis', isRecommended: false, materializationCount: 1 },
    ] } });
    if (path.endsWith('/insight-log')) return json(route, []);
    if (path.endsWith('/ai/reports')) return json(route, { total: 1, reports: [{
      id: reportId, reportType: 'weekly', periodStart: '2026-11-02', periodEnd: '2026-11-08',
      createdAt: '2026-11-09T00:00:00Z', generationStatus: 'SUCCESS', summaryText: fixture.answer.split('\n')[0],
    }] });
    if (path.endsWith('/ai/reports/' + reportId)) return json(route, {
      reportId, success: true, generationStatus: 'SUCCESS', reportAnalysis: fixture.answer, generatedAt: '2026-11-09T00:00:00Z',
    });
    if (path.endsWith('/ai/reports/' + reportId + '/export')) {
      requests.exports.push(url.searchParams.get('format'));
      return route.fulfill({ contentType: 'application/octet-stream', body: 'Local export fixture' });
    }
    requests.unexpected.push(request.method() + ' ' + path);
    return route.abort();
  });
}

async function visibleCopy(page, locale) {
  return page.locator('body').evaluate(body => {
    const visible = el => el.getClientRects().length > 0 && getComputedStyle(el).visibility === 'visible';
    const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT);
    const parts = [];
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const el = node.parentElement;
      if (el && !el.closest('script,style,option') && visible(el)) parts.push(node.textContent);
    }
    for (const el of body.querySelectorAll('[aria-label], [placeholder], [title]')) {
      if (visible(el)) parts.push(...['aria-label', 'placeholder', 'title'].map(attr => el.getAttribute(attr) ?? ''));
    }
    return parts.join('\n');
  }).then(copy => {
    if (locale !== 'zh-CN') {
      const residues = copy.split('\n').map(line => line.trim()).filter(line => han.test(line));
      assert.deepEqual(residues, [], 'Chinese in visible UI');
    }
    return copy;
  });
}

async function measure(page, viewport, fixture) {
  const geometry = await page.evaluate(() => {
    const thread = document.querySelector('.chat-history');
    const rect = thread?.getBoundingClientRect();
    const pane = document.querySelector('.app-content')?.getBoundingClientRect();
    const table = document.querySelector('.report-body table, .responsive-results .result-table');
    const scrollbar = document.querySelector('.report-page .el-scrollbar__wrap');
    const headings = [...document.querySelectorAll('.message-text.markdown-body :is(h1,h2),.report-body :is(h1,h2)')];
    const outer = document.querySelector('.ai-query-page, .report-page');
    const chips = [...document.querySelectorAll('.recommend-chips button,.follow-ups button')];
    return {
      viewport: innerWidth, pageWidth: document.documentElement.scrollWidth,
      threadHeight: rect?.height, threadVisible: rect && Math.max(0, Math.min(rect.bottom, pane?.bottom ?? innerHeight, innerHeight) - Math.max(0, rect.top, pane?.top ?? 0)),
      threadWidth: thread?.clientWidth, threadScrollWidth: thread?.scrollWidth,
      headings: headings.map(el => getComputedStyle(el).borderLeftWidth),
      outerWidth: outer?.clientWidth, outerScrollWidth: outer?.scrollWidth,
      chipRows: new Set(chips.filter(el => el.closest('.recommend-chips')).map(el => el.offsetTop)).size,
      followUpRows: new Set(chips.filter(el => el.closest('.follow-ups')).map(el => el.offsetTop)).size,
      tableWidth: table?.clientWidth, tableScrollWidth: table?.scrollWidth,
      reportTableWidth: scrollbar?.clientWidth, reportTableScrollWidth: scrollbar?.scrollWidth,
    };
  });
  assert.ok(geometry.pageWidth <= viewport.width && geometry.outerScrollWidth <= geometry.outerWidth, JSON.stringify(geometry));
  assert.ok(geometry.headings.every(value => value === '0px'), 'AI answer heading has a left rule: ' + JSON.stringify(geometry));
  if (viewport.width <= 390 && fixture.id !== 'report') {
    assert.ok(geometry.threadVisible >= viewport.height * 0.55, 'Not enough visible answer height: ' + JSON.stringify(geometry));
    assert.ok(geometry.threadScrollWidth <= geometry.threadWidth, 'The answer viewport overflows: ' + JSON.stringify(geometry));
    assert.equal(geometry.chipRows, 1, 'Recommended questions wrap');
    if (fixture.id === 'refusal') assert.equal(geometry.followUpRows, 1, 'Follow-up questions wrap');
  }
  return geometry;
}

async function checkControls(locators, requireVisible = false) {
  for (const locator of locators) {
    const { width, height, left, right, top, bottom, focusable } = await locator.evaluate(el => {
      const rect = el.getBoundingClientRect();
      return { width: rect.width, height: rect.height, left: rect.left, right: innerWidth - rect.right,
        top: rect.top, bottom: innerHeight - rect.bottom, focusable: el.tabIndex >= 0 && !el.disabled };
    });
    assert.ok(width >= 40 && height >= 40 && left >= 0 && right >= 0 && focusable && (!requireVisible || (top >= 0 && bottom >= 0)),
      'Control geometry or focus: ' + JSON.stringify({ width, height, left, right, top, bottom, focusable, text: await locator.innerText() }));
  }
}

async function checkChart(page, fixture, locale) {
  const chart = page.locator('.message-chart .chart-container').last();
  await chart.locator('canvas').waitFor();
  await page.waitForFunction(() => window.chartLabelBoxes([]).length > 6);
  const labels = await page.evaluate(() => window.chartLabelBoxes([]));
  const canvas = await chart.boundingBox();
  assert.ok(canvas.width > 220 && canvas.height >= 250);
  let titleFound = false;
  for (const { label, corners } of labels) {
    if (locale !== 'zh-CN') assert.doesNotMatch(label, han, 'Chinese system chart label');
    if (label.includes('Product ID')) titleFound = true;
    assert.ok(corners.every(([x, y]) => x >= -1 && x <= canvas.width + 1 && y >= -1 && y <= canvas.height + 1),
      'Clipped chart text ' + JSON.stringify({ label, corners, canvas }));
  }
  assert.equal(titleFound, true, 'The grouped title should retain the upload field name');
  const separated = (one, other) => [one, other].some(box => [0, 1].some(i => {
    const [x0, y0] = box.corners[i];
    const [x1, y1] = box.corners[i + 1];
    const length = Math.hypot(x1 - x0, y1 - y0);
    if (!length) return true;
    const project = item => item.corners.map(([x, y]) => ((y0 - y1) * x + (x1 - x0) * y) / length);
    const a = project(one), b = project(other);
    return Math.min(Math.max(...a), Math.max(...b)) - Math.max(Math.min(...a), Math.min(...b)) <= 1;
  }));
  for (let i = 0; i < labels.length; i++) {
    for (let j = 0; j < i; j++) {
      assert.ok(separated(labels[i], labels[j]), 'Overlapping chart labels ' +
        JSON.stringify({ a: labels[i], b: labels[j] }));
    }
  }
  const categoryLines = await page.evaluate(() => window.chartCategoryLabelLines());
  assert.equal(categoryLines.length, categories.length, 'Category axis label count: ' + JSON.stringify(categoryLines));
  assert.deepEqual(categoryLines.map(lines => lines.join(' ').replace(/\s+/gu, ' ').trim()), categories,
    'Category labels must preserve each word and full name: ' + JSON.stringify(categoryLines));
  if (fixture.id === 'dual') {
    assert.ok(labels.some(box => box.label === 'Defect rate'), 'Missing legend entry for second series');
    assert.ok(labels.filter(box => /^[0-9]+%$/.test(box.label)).length >= 3, 'Missing right-axis tick labels');
  }
  return { labels: labels.map(v => v.label), categoryLines };
}

await mkdir(output, { recursive: true });
const browser = await chromium.launch({ headless: false });
const measurements = [];
try {
  for (const [langIndex, [locale, catalog]] of languages.entries()) {
    const { list, followUpAnswer } = fixtures(langIndex);
    for (const viewport of screens) {
      const context = await browser.newContext({ viewport, locale, serviceWorkers: 'block', reducedMotion: 'reduce' });
      try {
        for (const fixture of list) {
          const id = [locale, viewport.width, fixture.id].join('-');
          if (!wanted.test(id)) continue;
          process.stdout.write(id + '\n');
          const page = await context.newPage();
          await page.addInitScript(() => {
            localStorage.clear();
            Object.defineProperty(navigator, 'clipboard', { value: {
              writeText: async text => { window.copiedPlain = text; },
              write: async ([item]) => { window.copiedTable = await (await item.getType('text/html')).text(); },
            } });
          });
          page.setDefaultTimeout(15000);
          const errors = [];
          const requests = { queries: [], api: [], exports: [], blocked: [], unexpected: [] };
          const screenshots = [];
          async function shot(suffix = '') {
            const path = join(output, id + suffix + '.png');
            await page.screenshot({ path, animations: 'disabled' });
            screenshots.push(path);
          }
          page.on('pageerror', e => errors.push(e.message));
          await installRoutes(page, fixture, followUpAnswer, requests);
          const surface = fixture.id === 'report' ? 'report' : 'page';
          await page.goto(origin + '/tests/ask-format/ask-format-qa.html?surface=' + surface + '&locale=' + locale,
            { waitUntil: 'domcontentloaded', timeout: 60_000 });
          await page.evaluate(() => document.fonts.ready);
          await page.waitForFunction(language => document.documentElement.lang === language, locale);
          let geometry;
          let chartLabels;
          try {
            if (surface === 'report') {
              const view = page.getByRole('button', { name: catalog['common.operatingReport.view'], exact: true });
              await view.waitFor();
              await visibleCopy(page, locale);
              const reportTable = page.locator('.report-page .el-scrollbar__wrap');
              if (viewport.width <= 390) {
                const widths = await reportTable.evaluate(e => [e.clientWidth, e.scrollWidth]);
                assert.ok(widths[1] > widths[0]);
                await reportTable.focus();
                await reportTable.press('ArrowRight');
                await page.waitForFunction(() => document.querySelector('.report-page .el-scrollbar__wrap').scrollLeft > 0);
                await reportTable.evaluate(e => { e.scrollLeft = 0; });
              }
              await shot('-list');
              await view.focus();
              await view.press('Enter');
              const dialog = page.getByRole('dialog');
              await dialog.getByTestId('report-body').locator('table').waitFor();
              const pdf = dialog.getByRole('button', { name: catalog['common.operatingReport.exportPdf'], exact: true });
              const ppt = dialog.getByRole('button', { name: catalog['common.operatingReport.exportPpt'], exact: true });
              const download = dialog.getByRole('button', { name: catalog['common.operatingReport.download'], exact: true });
              await checkControls([pdf, ppt, download], true);
              geometry = await measure(page, viewport, fixture);
              if (viewport.width <= 390) assert.ok(geometry.tableScrollWidth > geometry.tableWidth, 'Report body table must scroll locally');
              await visibleCopy(page, locale);
              await shot();
              for (const [control, extension] of [[pdf, 'pdf'], [ppt, 'pptx'], [download, 'md']]) {
                const pendingDownload = page.waitForEvent('download');
                await control.focus();
                await control.press('Enter');
                assert.match((await pendingDownload).suggestedFilename(), new RegExp('-' + reportId + '\\.' + extension + '$'));
              }
              assert.deepEqual(requests.exports, ['pdf', 'pptx']);
            } else {
              const input = page.locator('.input-area input');
              await input.waitFor();
              await page.locator('.recommend-chips button').first().waitFor();
              await visibleCopy(page, locale);
              if (fixture.id === 'refusal') await shot('-recommendations');
              await input.fill(fixture.question);
              await page.getByRole('button', { name: system('send', catalog), exact: true }).click();
              const answer = page.getByTestId('aiq-assistant-body').last();
              await (fixture.blocks ? answer.getByTestId('ai-answer-blocks') : answer.locator('.markdown-body')).waitFor();
              assert.deepEqual(requests.queries, [fixture.question]);
              if (fixture.charts) chartLabels = await checkChart(page, fixture, locale);
              if (fixture.id === 'metrics') {
                const cards = await page.getByTestId('answer-metrics').locator('.metric').evaluateAll(elements => elements.map(el => {
                  const { top, left, right } = el.getBoundingClientRect();
                  return { top, left, right };
                }));
                assert.equal(cards.length, 2);
                assert.ok(cards[0].top === cards[1].top && cards[0].right < cards[1].left, 'Metrics are not side by side');
                await answer.locator('summary').press('Enter');
              }
              if (fixture.id === 'table') {
                const wide = answer.getByTestId('answer-table-block');
                const copy = wide.getByRole('button', { name: system('answer.copy', catalog), exact: true });
                const exportTable = wide.getByRole('button', { name: system('answer.export', catalog), exact: true });
                assert.equal(await wide.locator('tbody tr').count(), 10);
                await checkControls([copy, exportTable]);
                await copy.press('Enter');
                await page.waitForFunction(() => window.copiedTable?.includes('Product 124'));
                const downloaded = page.waitForEvent('download');
                await exportTable.press('Enter');
                assert.match((await downloaded).suggestedFilename(), /\.xlsx$/u);
                const expand = wide.getByRole('button', { name: system('answer.show', catalog).replace('{count}', '24'), exact: true });
                await expand.press('Enter');
                assert.equal(await wide.locator('tbody tr').count(), 24);
              }
              if (fixture.id === 'refusal') {
                await checkControls([answer.getByRole('button', { name: fixture.followUps[0].label, exact: true })]);
                assert.equal(await answer.locator('.message-feedback').count(), 0);
              }
              await (fixture.charts ? answer.locator('.message-chart') : answer)
                .evaluate(element => element.scrollIntoView({ block: 'start' }));
              geometry = await measure(page, viewport, fixture);
              await visibleCopy(page, locale);
              await shot();
              if (fixture.id === 'dual') {
                const inaccurate = answer.getByRole('button', { name: system('inaccurate', catalog), exact: true });
                const copy = page.getByTestId('aiq-copy').last();
                await checkControls([inaccurate, copy, answer.getByRole('button', { name: system('exportData', catalog), exact: true })]);
                await copy.press('Enter');
                await page.waitForFunction(heading => window.copiedPlain?.includes(heading), fixture.answer.split('\n')[0].slice(2));
                await inaccurate.press('Enter');
                const feedback = page.getByRole('dialog', { name: system('feedbackTitle', catalog) });
                await feedback.waitFor();
                await visibleCopy(page, locale);
                await feedback.getByRole('button', { name: system('feedbackCancel', catalog), exact: true }).press('Enter');
              }
              if (fixture.id === 'refusal') {
                await answer.getByRole('button', { name: fixture.followUps[0].label, exact: true }).press('Enter');
                await page.getByTestId('aiq-assistant-body').last().getByText(followUpAnswer).waitFor();
                assert.deepEqual(requests.queries, [fixture.question, fixture.followUps[0].question]);
                assert.equal(await page.locator('.recommend-chips button').count(), 0);
                await page.getByRole('button', { name: system('clear', catalog), exact: true }).click();
                const recommended = page.locator('.recommend-chips button').first();
                await checkControls([recommended]);
                const stream = page.waitForResponse(response => response.url().endsWith('/general-analysis-stream'));
                await recommended.press('Enter');
                await stream;
                await page.getByTestId('aiq-user-bubble').last().getByText(system('recommendation.monthly_trend', catalog), { exact: true }).waitFor();
                assert.deepEqual(requests.queries, [fixture.question, fixture.followUps[0].question, '时间趋势']);
              }
            }
            assert.deepEqual(errors, []);
            assert.deepEqual(requests.unexpected, [], 'Unexpected application HTTP requests (blocked)');
            measurements.push({ id, screenshots, geometry, chartLabels, requests });
          } catch (error) {
            await shot('-failure');
            console.error(id, requests, errors);
            throw error;
          } finally {
            await page.close();
          }
        }
      } finally {
        await context.close();
      }
    }
  }
  assert.ok(measurements.length);
} finally {
  await writeFile(join(output, 'mobile-measurements.json'), JSON.stringify(measurements, null, 2));
  await browser.close();
}
