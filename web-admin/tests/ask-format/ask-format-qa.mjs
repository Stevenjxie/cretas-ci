import { chromium } from '@playwright/test';
import assert from 'node:assert/strict';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

const [phase, output, ...only] = process.argv.slice(2);
const origin = 'http://127.0.0.1:5179';
await mkdir(output, { recursive: true });
const dates = '2026-08-15, 2026-08-24, 2026-09-02, 2026-09-11, 2026-09-20, 2026-09-29, 2026-10-08, 2026-10-17, 2026-10-26, 2026-11-04';
const grouped = 'Totali per Produzione raggruppati per 产品ID:\nA01: 11.880,00 kg\nB01: 10.216,80 kg\nC01: 13.543,20 kg';
const cases = [
  { id: 'Q3', surface: 'page', question: '日最高和最低产量分别是多少？',
    answer: `日最高产量：416.10 kg（${dates} · 共 10 天并列）\n日最低产量：376.32 kg（${dates} · 共 10 天并列）\n实际记录范围 2026-08-08 至 2026-11-05，共 90 天。` },
  { id: 'Q2', surface: 'page', question: 'Raggruppa la produzione per ID prodotto', answer: grouped,
    labels: ['A01', 'B01', 'C01'], values: [11880, 10216.8, 13543.2] },
  { id: 'Q7', surface: 'page', question: '按月看日均产量是多少？',
    answer: '## 结论\n源表还没有按月分组。\n\n## 关键发现\n全量产量合计 **35,640.00 kg**。\n\n## 行动建议\n- 先按日期汇总产量\n- 按月分组计算日均值',
    labels: ['kg', 'kg', 'kg'], values: [309, 316, 312] },
  { id: 'drawer', surface: 'drawer', question: '按产品检查产量', answer: grouped },
  { id: 'side', surface: 'side', question: '查看生产结果', answer: grouped },
];
if (phase === 'after') cases.push({
  id: 'dense-chart', surface: 'page', question: '看连续两周每日产量',
  answer: '每日产量见下图。\n样本含 14 天。',
  labels: Array.from({ length: 14 }, (_, i) => `2026-11-${i + 10}`),
  values: Array.from({ length: 14 }, (_, i) => 300 + i * 5),
});
const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN'] });
const metricsPath = join(output, `${phase}-metrics.json`);
const metrics = only.length ? JSON.parse(await readFile(metricsPath, 'utf8')).filter(row => !only.includes(row.fixture.id)) : [];
const event = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
// Compare oriented text boxes. Axis-aligned bounding boxes overcount overlap for rotated labels.
function boxesOverlap(a, b) {
  const axes = [a, b].flatMap(box => [1, 3].map(i => {
    const [x0, y0] = box.corners[0];
    const [x, y] = box.corners[i];
    return [x - x0, y - y0];
  }));
  return axes.every(([x, y]) => {
    const project = box => box.corners.map(([u, v]) => u * x + v * y);
    const left = project(a);
    const right = project(b);
    return Math.max(...left) > Math.min(...right) && Math.max(...right) > Math.min(...left);
  });
}
try {
  for (const fixture of cases.filter(item => !only.length || only.includes(item.id))) {
    await writeFile(join(output, `${fixture.id}-answer.txt`), fixture.answer);
    for (const width of fixture.surface === 'page' && fixture.id !== 'dense-chart' ? [1440, 375] : [375]) {
      const page = await browser.newPage({ viewport: { width, height: width === 375 ? 812 : 1000 } });
      await page.addInitScript(answer => { window.fixtureAnswer = answer; }, fixture.answer);
      const chart = fixture.labels && { type: 'bar', title: '产量',
        option: { title: { text: '产量', left: 'center' }, animation: false,
          xAxis: { type: 'category', data: fixture.labels, axisLabel: { interval: 0 } },
          yAxis: { type: 'value' }, series: [{ name: '产量 kg', type: 'bar', label: { show: true }, data: fixture.values }] } };
      let sseRequests = 0;
      const apiRequests = [];
      await page.route('**/*', async route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin) return route.abort();
        if (!/^\/(api|smartbi-api)\//.test(url.pathname)) return route.continue();
        apiRequests.push(url.pathname);
        if (url.pathname.endsWith('/general-analysis-stream')) {
          sseRequests++;
          assert.equal(route.request().postDataJSON().query, fixture.question);
          const charts = chart ? [chart] : [];
          return route.fulfill({ contentType: 'text/event-stream',
            body: event('chunk', fixture.answer) + event('charts', charts) + event('done', { success: true, answer: fixture.answer, charts }) });
        }
        if (url.pathname.endsWith('/ai-intents/execute')) {
          return route.fulfill({ json: { success: true, data: { status: 'NOT_RECOGNIZED', intentRecognized: false } } });
        }
        if (url.pathname.endsWith('/form-assistant/parse')) {
          return route.fulfill({ json: { success: true, data: { success: true, followUpQuestion: fixture.answer, fieldValues: {} } } });
        }
        if (url.pathname.endsWith('/uploads')) {
          return route.fulfill({ json: { success: true, data: [{ id: 1, fileName: '生产记录.xlsx', status: 'COMPLETED' }] } });
        }
        return route.fulfill({ json: { success: true, data: [] } });
      });
      page.on('pageerror', error => console.error(error));
      page.on('console', message => { if (message.type() === 'error') console.error(message.text()); });
      await page.goto(`${origin}/tests/ask-format/ask-format-qa.html?surface=${fixture.surface}`);
      const input = page.locator(fixture.surface === 'side' ? '[data-testid="ai-chat-input"]'
        : fixture.surface === 'drawer' ? '.el-drawer textarea' : '.input-area input');
      await input.fill(fixture.question);
      if (fixture.surface === 'side') await input.press('Control+Enter');
      else if (fixture.surface === 'drawer') await page.locator('.el-drawer .send-btn').click();
      else await page.getByTestId('aiq-input-area').getByText('发送').click();
      const body = page.locator(fixture.surface === 'drawer' ? '[data-testid="aie-assistant-body"]'
        : fixture.surface === 'side' ? '[data-testid="ai-chat-assistant-body"]' : '.message-text.markdown-body').last();
      try {
        await body.filter({ hasText: fixture.answer.split(/[:：\n]/)[0].replace(/^## /, '') }).waitFor({ timeout: 12000 });
      } catch (error) {
        console.error(fixture.id, apiRequests, await page.locator('body').innerText());
        throw error;
      }
      await page.evaluate(() => document.fonts.ready);
      await body.scrollIntoViewIfNeeded();
      const readout = await body.evaluate(el => {
        const style = getComputedStyle(el);
        return { breaks: el.querySelectorAll('br').length, headings: el.querySelectorAll('h2').length,
          items: el.querySelectorAll('li').length, fontSize: style.fontSize, lineHeight: style.lineHeight,
          bodyWidth: el.clientWidth, scrollWidth: el.scrollWidth, text: el.innerText,
          dates: [...el.querySelectorAll('.ai-answer-date')].map(date => ({ text: date.textContent, wrap: getComputedStyle(date).whiteSpace })),
          paragraphGap: el.querySelector('p') && getComputedStyle(el.querySelector('p')).marginBottom };
      });
      if (fixture.surface === 'page') assert.equal(sseRequests, 1);
      const chartCount = await page.locator('.message-chart canvas').count();
      const insightCount = await page.locator('.chart-insight-finding').count();
      if (phase === 'after') {
        assert.equal(readout.fontSize, '16px');
        assert.ok(parseFloat(readout.lineHeight) >= 24 && parseFloat(readout.lineHeight) <= 25.6);
        assert.ok(readout.scrollWidth <= readout.bodyWidth);
        if (fixture.id === 'Q7') {
          assert.equal(readout.headings, 3);
          assert.equal(readout.items, 2);
          assert.ok(parseFloat(readout.paragraphGap) >= 8);
          assert.equal(chartCount, 0);
          assert.equal(insightCount, 0);
        } else if (fixture.id !== 'dense-chart') {
          assert.ok(readout.breaks > 0 && /\d\u00a0kg/.test(readout.text));
        }
        if (fixture.id === 'Q3') assert.ok(readout.dates.length >= 20 && readout.dates.every(date => date.wrap === 'nowrap'));
      }
      if (['Q2', 'dense-chart'].includes(fixture.id) || (fixture.id === 'Q7' && phase === 'before')) assert.ok(chartCount > 0);
      const image = `${phase}-${fixture.id}-${width}.png`;
      await page.screenshot({ path: join(output, image), fullPage: true, animations: 'disabled' });
      metrics.push({ image, fixture, width, chartCount, insightCount, sseRequests, ...readout });
      if (phase === 'after' && chartCount && width === 375) {
        const chartImage = `${phase}-${fixture.id}-${width}-chart.png`;
        await page.locator('.message-chart canvas').first().screenshot({ path: join(output, chartImage) });
        const labels = await page.evaluate(names => window.chartLabelBoxes(names), fixture.labels);
        const values = await page.evaluate(names => window.chartLabelBoxes(names), fixture.values.map(String));
        assert.ok(labels.length >= 2, JSON.stringify(labels));
        const boxes = [...labels, ...values];
        for (const [i, a] of boxes.entries()) {
          for (const b of boxes.slice(i + 1)) {
            assert.ok(!boxesOverlap(a, b), `Overlapping labels: ${JSON.stringify({ a, b })}`);
          }
        }
        metrics.push({ image: chartImage, fixture, width, chartCount, insightCount, sseRequests, labels, values });
      }
      await page.close();
    }
  }
} finally {
  await writeFile(join(output, `${phase}-metrics.json`), JSON.stringify(metrics, null, 2));
  await browser.close();
}
