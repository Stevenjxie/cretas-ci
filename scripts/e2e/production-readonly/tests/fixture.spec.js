'use strict';

const http = require('node:http');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const { spawn } = require('node:child_process');
const { test, expect } = require('@playwright/test');
const { runSuiteWithPage } = require('../core/run-suite');
const { installMutationGuard } = require('../core/mutation-guard');
const { createScreenshotWriter, installContactMasks } = require('../core/screenshot');
const { SCENARIOS } = require('../core/run-suite');
const { VISUAL_PAGES, runVisualCensus } = require('../scenarios/visual-page-census-readonly');
const { createScenarioResult } = require('../core/result-schema');
const guidedScenario = require('../scenarios/smartbi-guided-readonly');
const { resourceUnitControl } = require('../scenarios/proposal-comparison-readonly');
const comparisonDenied = require('../scenarios/proposal-comparison-readonly').denied;

test('comparison resource selectors accept native wrapped label option text', async ({ page }) => {
  await page.setContent('<main><section id="budget"><label>资源预算单位<select><option value="PERSON_HOUR">人时</option><option value="MACHINE_HOUR">机时</option></select></label></section><section id="candidate"><label>资源单位<select><option value="PERSON_HOUR">人时</option><option value="MACHINE_HOUR">机时</option></select></label></section></main>');
  await resourceUnitControl(page.locator('#budget'), true).selectOption('MACHINE_HOUR');
  await resourceUnitControl(page.locator('#candidate')).selectOption('MACHINE_HOUR');
  await expect(page.locator('#budget select')).toHaveValue('MACHINE_HOUR');
  await expect(page.locator('#candidate select')).toHaveValue('MACHINE_HOUR');
});

test('comparison denial verifies the short explicit 403 page without a generic body-length exemption', async ({ page }) => {
  await page.route('http://comparison-fixture.invalid/**', async route => {
    const pathname = new URL(route.request().url()).pathname;
    const html = pathname === '/scheduling/proposal-comparison'
      ? '<script>location.replace("/403")</script>'
      : pathname === '/403'
        ? '<main><h1>403</h1><h2>访问被拒绝</h2></main>'
        : pageHtml('/dashboard');
    await route.fulfill({contentType:'text/html; charset=utf-8',body:html});
  });
  const ctx = {
    page,baseUrl:'http://comparison-fixture.invalid',loginEvidence:{factoryId:'F006',role:'warehouse_manager'},
    scenarioRef:{value:''},screenshot:async()=> 'fixture-short-denial.png',
    network:{snapshot:()=>({apiEvidence:[],httpErrors:[],bodyReadErrors:[]}),flush:async()=>{}},
    consoleRecorder:{snapshot:()=>({consoleErrors:[],consoleWarnings:[],pageErrors:[]})},
    mutationGuard:{snapshot:()=>({readonlyPostRequests:[],blockedMutationAttempts:[],actualBusinessWrites:0})},
  };
  const result = await comparisonDenied.run(ctx);
  expect(result.result, JSON.stringify(result.pageEvidence)).toBe('PASS');
  expect(result.pageEvidence.some(row=>row.finalPath==='/403' && row.calculationRequests===0)).toBe(true);
  expect((await page.locator('body').innerText()).length).toBeLessThanOrEqual(40);
  expect(result.actualBusinessWrites).toBe(0);
});

const WORKSPACE_FIXTURE = Object.freeze([
  { path: '/workspaces/overview', title: '经营总览', targetPath: '/dashboard', targetTitle: '首页驾驶舱', targetLandmark: '今日生产概览' },
  { path: '/workspaces/exceptions', title: '异常中心', targetPath: '/production/shortage-cases', targetTitle: '缺料异常', targetLandmark: '缺料异常' },
  { path: '/workspaces/plans-approvals', title: '方案与审批', targetPath: '/production/plans', targetTitle: '生产计划', targetLandmark: '生产计划管理' },
  { path: '/workspaces/trace-review', title: '追溯与复盘', targetPath: '/production/traceability', targetTitle: '批次追溯', targetLandmark: '溯源查询' },
]);

function pageHtml(pathname) {
  if (pathname === '/login') {
    return `<!doctype html><html><body>
      <form><input type="text" placeholder="用户名"><input type="password" placeholder="密码"><button type="submit">登录</button></form>
      <div role="alert"></div>
      <script>
        localStorage.setItem('fixture-readonly-at-login', String(window.__CRETAS_READONLY_HARNESS__ === true));
        document.querySelector('form').addEventListener('submit', async (event) => {
          event.preventDefault();
          const response = await fetch('/api/mobile/auth/unified-login', { method: 'POST', headers: {'content-type':'application/json'}, body: JSON.stringify({ username: 'f006_admin', password: 'fixture-only' }) });
          const body = await response.json();
          // A delayed dashboard navigation would interrupt the failure report download.
          if (!response.ok || !body.success || !body.data) {
            document.querySelector('[role="alert"]').textContent = body.message || 'Login failed';
            return;
          }
          localStorage.setItem('cretas_user', JSON.stringify(body.data));
          setTimeout(() => { location.href = '/dashboard'; }, 200);
        });
      </script>
    </body></html>`;
  }
  if (pathname === '/smart-bi/analysis-hub') {
    return wrapWithBootSplash(pathname, `<main><h1>工厂分析</h1>
      <section data-testid="factory-chart-guide"><h2>1. 想了解什么？</h2>
        <div data-testid="factory-chart-mode"><label><input type="radio" value="guide" name="mode" checked>问答引导</label><label><input type="radio" value="browse" name="mode">按分类浏览</label></div>
        <div data-testid="factory-chart-guide-domain"><label><input type="radio" value="库存" name="domain">库存有哪些风险？</label><label><input type="radio" value="生产" name="domain">生产完成情况怎样？</label></div>
        <button data-testid="factory-chart-refresh">刷新</button><button data-testid="factory-chart-guide-generate">查看分析</button>
        <div data-testid="factory-chart-guide-subject" role="combobox"><button id="subject-toggle">分析产品</button><div id="subject-options" hidden><button role="option">全部产品 / 全厂范围</button>${Array.from({ length: 100 }, (_, i) => `<button role="option" data-value="product-${i}">产品${i}</button>`).join('')}</div></div>
        <div data-testid="factory-chart-family"><label><input type="checkbox">库存风险</label><select aria-label="库存风险的画法与单位"><option value="inventory-stock">库存图表</option></select></div>
      </section><p id="analysis-scope"></p><section data-testid="factory-chart-list"></section>
      <script>
        let last = null; let selectedDomain = '库存';
        const cards = document.querySelector('[data-testid=factory-chart-list]');
        function render(data) { document.querySelector('#analysis-scope').textContent = data.analysisScopeLabel; cards.innerHTML = (data.recommendations || []).filter(item => !selectedDomain || item.domain === selectedDomain).map(item => '<div class="recommendation-card" data-testid="factory-chart-card-' + item.id + '">' + item.title + '</div>').join(''); }
        async function load(subject) { const response = await fetch('/smartbi-api/api/smartbi/financial-dashboard/factory-recommendations', {method:'POST', headers:{'content-type':'application/json'}, body:JSON.stringify({factory_id:'F006', source:'business', guided:true, analysis_subject:subject || null})}); last = await response.json(); render(last.data); }
        document.querySelector('[data-testid=factory-chart-refresh]').onclick = () => load(null);
        document.querySelector('[data-testid=factory-chart-guide-generate]').onclick = () => render(last.data);
        document.querySelectorAll('[data-testid=factory-chart-guide-domain] input').forEach(input => input.onchange = () => { selectedDomain = input.value; });
        document.querySelector('#subject-toggle').onclick = () => document.querySelector('#subject-options').hidden = false;
        document.querySelectorAll('[role=option]').forEach(option => option.onclick = () => { document.querySelector('#subject-options').hidden = true; load(option.dataset.value || null); });
      </script></main>`);
  }
  const workspace = WORKSPACE_FIXTURE.find(item => item.path === pathname);
  const workspaceTarget = WORKSPACE_FIXTURE.find(item => item.targetPath === pathname);
  const content = workspace
    ? `<main><h1>${workspace.title}</h1><a data-testid="workspace-link" href="${workspace.targetPath}"><strong>${workspace.targetTitle}</strong> 打开</a></main>`
    : workspaceTarget
      ? `<main><h1>${workspaceTarget.targetTitle}</h1><p data-testid="fixture-target-landmark">${workspaceTarget.targetLandmark}</p></main>`
      : pathname === '/quality/label-qc'
    ? '<main><h1>包装标签拍检</h1><p>AI 初筛只提供疑点，人工审核形成最终结论。</p><div class="el-table"></div><button>待人工审核</button><button>已审核整理</button><button>归档记录</button><button>人工审核</button></main>'
    : pathname === '/system/product-processes' || pathname === '/production/process-hub'
    ? `<main><h1>Workflow 工序管理</h1>
      <section class="toolbar-left"><div class="el-select" onclick="document.querySelector('.el-select-dropdown').style.display='block'"><span class="el-select__selected-item">请选择本条工艺存放在哪个成品或原料下</span></div></section>
      <div class="el-select-dropdown" style="display:none"><div class="el-select-dropdown__item" onclick="document.querySelector('.el-select__selected-item').textContent='正式产品 · g'; this.parentElement.style.display='none'">正式产品 · g</div></div>
      <p>原料 Cell 与原料 SKU 只读检查，投入产出数量关系，保存、发布和应用按钮均不会点击。</p>
      <section data-testid="workflow-version-status"><button data-testid="workflow-version-status-toggle" onclick="document.querySelector('[data-testid=workflow-version-status-row]').style.display='block'">产品：BOM v3 详情</button><p data-testid="workflow-version-status-row" style="display:none">BOM 生效 v3 · 当前生效内容已锁定</p></section>
      <div class="vue-flow__node vue-flow__node-process">工序 清洗</div>
      <div class="vue-flow__node vue-flow__node-material">成品 基本单位 g</div>
      <div class="vue-flow__node vue-flow__node-bomAuxiliary"><button data-testid="aux-open-detail">辅料 2 g/kg</button></div>
      <div class="vue-flow__node vue-flow__node-bomPackaging"><span data-testid="pack-subtitle">1 种 · 每 1 g成品</span></div>
      <span data-testid="input-unit-chip">g</span></main>`
    : pathname === '/production/bom'
      ? '<main><h1>BOM 配方版本</h1><p>系统历史出成率 参考单价 30 元/kg 总成本 12 元/袋</p><div class="el-table"><span>已生效</span></div><section data-testid="bom-version-lifecycle"><p>v2 当前生效，内容已锁定</p><p>生产计划继续使用当前版本。</p><button>克隆为新版本修改</button></section><div class="el-tabs__item">原料</div></main>'
      : pathname === '/sales/orders'
        ? `<main><h1>销售订单管理</h1>
          <div class="sales-lifecycle-tabs" role="tablist">
            ${['全部 2', '待处理 0', '审批中 0', '待履约 0', '履约中 2', '已完成 0', '已关闭 0'].map((label, index) => `<button role="tab" aria-selected="${index === 0}">${label}</button>`).join('')}
          </div>
          <div class="search-bar">
            <div class="el-select" data-filter="shipment">
              <div class="el-select__wrapper"><input role="combobox" aria-label="出库状态" readonly><span class="el-select__selected-item">全部出库状态</span></div>
            </div>
            <div class="el-select" data-filter="payment">
              <div class="el-select__wrapper"><input role="combobox" aria-label="收款状态" readonly><span class="el-select__selected-item">全部收款状态</span></div>
            </div>
            <div class="el-select-dropdown"><button role="option" data-filter="shipment">全部出库状态</button><button role="option" data-filter="shipment">部分出库</button></div>
            <div class="el-select-dropdown"><button role="option" data-filter="payment">全部收款状态</button><button role="option" data-filter="payment">部分收款</button></div>
          </div>
          <div class="el-table">
            <div class="el-table__header-wrapper"><table><thead><tr><th>订单编号</th><th>下一步</th></tr></thead></table></div>
            <div class="el-table__body-wrapper"><table><tbody><tr><td><button class="el-table__expand-icon">展开</button>SO-FIXTURE-001</td><td>部分出库</td><td>部分收款</td><td>创建发货单</td></tr></tbody></table></div>
            <div class="order-trace-panel" hidden><section class="trace-section"><h3 class="trace-section-title">订单明细</h3></section><section class="trace-section"><h3 class="trace-section-title">出库履约</h3></section><section class="trace-section"><h3 class="trace-section-title">收款进度</h3></section></div>
          </div>
          <script>
            async function refreshSalesOrders() {
              await fetch('/api/mobile/F006/sales/orders?page=1&size=200');
            }
            document.querySelectorAll('[role="tab"]').forEach((tab) => tab.addEventListener('click', () => {
              document.querySelectorAll('[role="tab"]').forEach((item) => item.setAttribute('aria-selected', 'false'));
              tab.setAttribute('aria-selected', 'true');
              void refreshSalesOrders();
            }));
            document.querySelector('.el-table__expand-icon').addEventListener('click', () => {
              document.querySelector('.order-trace-panel').hidden = false;
            });
            document.querySelectorAll('[role="option"]').forEach((option) => option.addEventListener('click', () => {
              const selected = document.querySelector('.el-select[data-filter="' + option.dataset.filter + '"] .el-select__selected-item');
              selected.textContent = option.textContent;
              void refreshSalesOrders();
            }));
          </script>
        </main>`
    : '<main><h1>工作台</h1><p>f006_admin 六膳门食品科技 F006</p></main>';
  return wrapWithBootSplash(pathname, content);
}

/**
 * 复刻 web-admin/index.html 的启动闪屏。
 *
 * 🔴 2026-08-27 实测: 这个夹具此前【直接吐渲染好的 HTML，从来没有闪屏】——
 *    而生产上恰恰是先渲染 `#app-loader`、SPA 挂载后才由 CSS
 *    `#app:not(:empty) + #app-loader { display: none; }` 把它藏掉。
 *    ⇒ 夹具缺的正是生产上会坏的那一环, 所以「16 个场景里 13 个 UNVERIFIED」
 *      这个仪器缺陷在本地一次都复现不出来。
 *
 * ⛔ `/login`、`/sales/orders`、`/smart-bi/analysis-hub` 保持原样: 它们的内联 <script> 必须在解析期执行,
 *    而 innerHTML 注入进去的 <script> 不会运行。这三条是【显式登记的例外】,
 *    不是漏改 —— 其余路径都会走一遍真实的「先闪屏、后挂载」。
 */
function wrapWithBootSplash(pathname, content, delayMs = 250) {
  if (pathname === '/login' || pathname === '/sales/orders' || pathname === '/smart-bi/analysis-hub') {
    return `<!doctype html><html><body>${content}</body></html>`;
  }
  const shell = `<div class="app-layout">
    <aside class="app-sidebar"><div class="sidebar-logo"><span class="logo-title">六膳门食品科技</span></div>
      <nav class="sidebar-menu">
        ${WORKSPACE_FIXTURE.map(item => `<a class="el-menu-item" href="${item.path}"><span class="menu-title-copy">${item.title}</span></a>`).join('')}
      </nav>
    </aside>
    <div class="app-main"><header class="app-header"><span class="user-name">f006_admin</span></header>
      <div class="workspace-content-shell"><main class="app-content">${content}</main></div>
    </div>
  </div>`;
  const delayedTarget = WORKSPACE_FIXTURE.find(item => item.targetPath === pathname);
  const pendingShell = delayedTarget
    ? shell.replace(
      `data-testid="fixture-target-landmark">${delayedTarget.targetLandmark}`,
      'data-testid="fixture-target-landmark">目标页面正在加载',
    )
    : shell;
  const settleTarget = delayedTarget
    ? `setTimeout(function () { const node = document.querySelector('[data-testid="fixture-target-landmark"]'); if (node) node.textContent = ${JSON.stringify(delayedTarget.targetLandmark)}; }, 180);`
    : '';
  return `<!doctype html><html><head><style>
    #app:not(:empty) + #app-loader { display: none; }
  </style></head><body>
    <div id="app"></div>
    <div id="app-loader"><div class="logo">白垩纪 AI Agent</div><div class="sub">正在加载应用…</div></div>
    <script>
      setTimeout(function () {
        document.getElementById('app').innerHTML = '<div class="app-layout" data-testid="sandbox-status">正在核对演示状态</div>';
        setTimeout(function () {
          document.getElementById('app').innerHTML = ${JSON.stringify(pendingShell)};
          ${settleTarget}
        }, 80);
      }, ${delayMs});
    </script>
  </body></html>`;
}

test.describe('production read-only harness local fixture', () => {
  let server;
  let baseUrl;
  let businessWriteCount;
  let readonlyResolverCount;
  let factoryDetailsCount;
  let salesOrderReadCount;
  let concurrentSalesOrderReads;
  let maxConcurrentSalesOrderReads;
  let loginStatus;
  let loginFactoryName;

  test('business landmark ignores sidebar copies and hidden cached pages', async ({ page }) => {
    const { waitForBusinessLandmark } = require('../scenarios/factory-management-workspaces-readonly');
    await page.setContent('<aside>缺料异常</aside><main class="app-content"><h1 hidden>缺料异常</h1><div id="live-target">目标页面正在加载</div></main>');
    expect(await waitForBusinessLandmark(page, '缺料异常', 100)).toBe(false);
    await page.evaluate(() => {
      setTimeout(() => { document.getElementById('live-target').textContent = '缺料异常'; }, 100);
    });
    expect(await waitForBusinessLandmark(page, '缺料异常', 2000)).toBe(true);
  });

  test.beforeEach(async () => {
    businessWriteCount = 0;
    readonlyResolverCount = 0;
    factoryDetailsCount = 0;
    salesOrderReadCount = 0;
    concurrentSalesOrderReads = 0;
    maxConcurrentSalesOrderReads = 0;
    loginStatus = 200;
    loginFactoryName = '六膳门食品科技';
    server = http.createServer((request, response) => {
      const url = new URL(request.url, 'http://fixture');
      if (request.method === 'POST' && url.pathname === '/smartbi-api/api/smartbi/financial-dashboard/factory-details') {
        factoryDetailsCount += 1;
        request.resume();
        response.writeHead(200, { 'content-type': 'application/json' });
        response.end('{}');
        return;
      }
      if (request.method === 'POST' && url.pathname === '/api/mobile/auth/unified-login') {
        request.resume();
        request.on('end', () => {
          response.writeHead(loginStatus, { 'content-type': 'application/json' });
          response.end(JSON.stringify(loginStatus === 200
            ? { success: true, message: 'ok', data: { username: 'f006_admin', factoryId: 'F006', factoryName: loginFactoryName, role: 'factory_admin', factoryUser: { factoryId: 'F006' } } }
            : { success: false, message: 'fixture login rejected' }));
        });
        return;
      }
      if (request.method === 'POST' && url.pathname === '/smartbi-api/api/smartbi/financial-dashboard/factory-recommendations') {
        let raw = '';
        request.on('data', chunk => { raw += chunk; });
        request.on('end', () => {
          let body = {};
          try { body = JSON.parse(raw); } catch {}
          const analysisSubject = body.analysis_subject || null;
          const products = Array.from({ length: 100 }, (_, index) => ({ id: `product-${index}`, label: `产品${index}` }));
          const recommendations = [
            ['inventory-stock', 'inventory.stock', '库存'], ['production-output', 'production.output', '生产'],
            ['sales-revenue', 'sales.revenue', '销售'], ['quality-yield', 'quality.yield', '质量'],
          ].map(([id, familyId, domain]) => ({ id, domain, analysis: { familyId, familyLabel: familyId }, title: id }));
          response.writeHead(200, { 'content-type': 'application/json' });
          response.end(JSON.stringify({ success: true, data: { factoryId: 'F006', source: 'business', sourceLabel: '业务数据', period: { label: '全部历史' }, analysisSubject, analysisScopeLabel: analysisSubject ? `产品 ${analysisSubject}` : '全厂范围', recommendations, subjects: products } }));
        });
        return;
      }
      if (request.method === 'POST' && url.pathname === '/api/mobile/F006/product-process-workflows/resolve-by-outputs') {
        readonlyResolverCount += 1;
        request.resume();
        request.on('end', () => {
          response.writeHead(200, { 'content-type': 'application/json' });
          response.end(JSON.stringify({
            success: true,
            data: {
              requestedProductTypeIds: ['P1'],
              resolutionMode: 'SINGLE_OUTPUT',
              candidates: [],
            },
          }));
        });
        return;
      }
      if (request.method === 'GET' && url.pathname === '/api/mobile/F006/sales/orders') {
        salesOrderReadCount += 1;
        concurrentSalesOrderReads += 1;
        maxConcurrentSalesOrderReads = Math.max(maxConcurrentSalesOrderReads, concurrentSalesOrderReads);
        const delayMs = salesOrderReadCount % 2 === 1 ? 120 : 20;
        setTimeout(() => {
          concurrentSalesOrderReads -= 1;
          response.writeHead(200, { 'content-type': 'application/json' });
          response.end(JSON.stringify({ success: true, data: { content: [], totalElements: 0 } }));
        }, delayMs);
        return;
      }
      if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(request.method)) businessWriteCount += 1;
      response.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
      response.end(pageHtml(url.pathname));
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    baseUrl = `http://127.0.0.1:${server.address().port}`;
  });

  test.afterEach(async () => {
    server.closeAllConnections?.();
    await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
  });

  test('question card retains other readonly contracts and blocks writes', async ({ page }, testInfo) => {
    const card = {
      id: 'card-guard-readonly', factoryAnalysisQuestions: ['甲'],
      async run(ctx) {
        ctx.scenarioRef.factoryAnalysisQuestion = '乙';
        for (const [url, body] of [
          ['/smartbi-api/api/smartbi/financial-dashboard/factory-details', {}],
          ['/api/mobile/F006/materials', {}],
          ['/api/mobile/F006/smart-bi/factory-analysis', { question: '乙', source: 'business', analysisSubject: null, endMonth: 12, periodType: 'year', startMonth: 1, year: 2026 }],
          ['/smartbi-api/api/smartbi/chart-insight', { factory_id: 'F006' }],
        ]) await ctx.page.evaluate(async ([url, body]) => {
          await fetch(url, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) }).catch(() => {});
        }, [url, body]);
        const result = createScenarioResult(this.id, ctx.page.url()); result.result = 'PASS'; return result;
      },
    };
    const report = await runSuiteWithPage(page, {
      baseUrl, evidenceDir: testInfo.outputPath('evidence'), scenarios: [card],
      username: 'f006_admin', password: 'fixture-only', expectedUsername: 'f006_admin', expectedFactoryId: 'F006',
    });
    expect(factoryDetailsCount).toBe(1);
    expect(report.blockedMutationAttempts.map(item => new URL(item.url).pathname).sort()).toEqual([
      '/api/mobile/F006/materials', '/api/mobile/F006/smart-bi/factory-analysis', '/smartbi-api/api/smartbi/chart-insight',
    ].sort());
    expect(report.actualBusinessWrites).toBe(0);
    expect(businessWriteCount).toBe(0);
  });

  test('CLI card scenarios preserve the guard and viewport', async () => {
    test.setTimeout(120000);
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'card-fixture-'));
    const cli = path.resolve('scripts/e2e/production-readonly/cli-runner.mjs');
    const schema = path.resolve('scripts/e2e/production-readonly/core/result-schema.js');
    const run = (file, extra = []) => new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [cli, '--base-url', baseUrl, '--scenario-file', file, ...extra], {
        env: { ...process.env, E2E_USERNAME: 'f006_admin', E2E_PASSWORD: 'fixture-only', E2E_FACTORY_ID: 'F006' },
      });
      let output = ''; let errors = ''; child.stdout.on('data', chunk => { output += chunk; }); child.stderr.on('data', chunk => { errors += chunk; });
      child.on('error', reject); child.on('close', code => resolve({ code, output: output || errors }));
    });
    try {
      const file = path.join(dir, 'card.cjs');
      fs.writeFileSync(file, "module.exports = { id: 'bad', run() {} }");
      expect((await run(file, ['--dry-run'])).output).toContain('Invalid card scenario');
      fs.writeFileSync(file, "module.exports = { id: 'card-missing-readonly' }");
      expect((await run(file, ['--dry-run'])).output).toContain('Invalid card scenario');
      for (const declaration of ["allowsChartInsight: 'true'", 'factoryAnalysisQuestions: []', "factoryAnalysisQuestions: [' '.repeat(201)]"]) {
        fs.writeFileSync(file, `module.exports = { id: 'card-invalid-readonly', ${declaration}, run() {} }`);
        expect((await run(file, ['--dry-run'])).code).not.toBe(0);
      }
      const body = (mutation) => `const { createScenarioResult } = require(${JSON.stringify(schema)}); module.exports = { id: 'card-fixture-readonly', async run(ctx) { ctx.scenarioRef.value = this.id; const size = ctx.page.viewportSize(); if (size.width !== 800 || size.height !== 600) throw Error('viewport mismatch'); ${mutation ? "await ctx.page.evaluate(() => fetch('/api/mobile/F006/write', {method:'POST'}).catch(() => {}));" : "await ctx.page.locator('h1').first().click();"} const result = createScenarioResult(this.id, ctx.page.url()); result.result = 'PASS'; return result; } };`;
      fs.writeFileSync(file, body(false));
      const positive = await run(file, ['--viewport', '800x600']);
      expect(positive.code, positive.output).toBe(0);
      expect(JSON.parse(positive.output).scenarios[0].result).toBe('PASS');
      fs.writeFileSync(file, body(true));
      const negative = await run(file, ['--viewport', '800x600']);
      const report = JSON.parse(negative.output);
      console.log(`card negative: blockedMutationAttempts=${report.blockedMutationAttempts}, actualBusinessWrites=${report.actualBusinessWrites}, exitCode=${negative.code}, serverWrites=${businessWriteCount}`);
      expect(report.blockedMutationAttempts).toBeGreaterThan(0);
      expect(negative.code).not.toBe(0);
      expect(businessWriteCount).toBe(0);
      const requestCard = (declaration, url, requestBody, currentQuestion = null) =>
        `const { createScenarioResult } = require(${JSON.stringify(schema)}); module.exports = { id: 'card-request-readonly', ${declaration} async run(ctx) { ctx.scenarioRef.factoryAnalysisQuestion = ${JSON.stringify(currentQuestion)}; await ctx.page.evaluate(async ([url, body]) => { await fetch(url, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) }).catch(() => {}); }, ${JSON.stringify([url, requestBody])}); const result = createScenarioResult(this.id, ctx.page.url()); result.result = 'PASS'; return result; } };`;
      const chartUrl = '/smartbi-api/api/smartbi/chart-insight';
      const factoryUrl = '/api/mobile/F006/smart-bi/factory-analysis';
      const questionBody = question => ({ question, source: 'business', analysisSubject: null, endMonth: 12, periodType: 'year', startMonth: 1, year: 2026 });
      for (const [label, declaration, url, payload, question, allowed] of [
        ['chart declared', 'allowsChartInsight: true,', chartUrl, { factory_id: 'F006' }, null, true],
        ['chart undeclared', '', chartUrl, { factory_id: 'F006' }, null, false],
        ['question 甲', "factoryAnalysisQuestions: ['甲'],", factoryUrl, questionBody('甲'), '甲', true],
        ['question 乙', "factoryAnalysisQuestions: ['甲'],", factoryUrl, questionBody('乙'), '乙', false],
      ]) {
        fs.writeFileSync(file, requestCard(declaration, url, payload, question));
        const outcome = await run(file);
        const result = JSON.parse(outcome.output);
        console.log(`${label}: blocked=${result.blockedMutationAttempts}, exitCode=${outcome.code}`);
        expect(result.blockedMutationAttempts).toBe(allowed ? 0 : 1);
        if (allowed) expect(outcome.code).toBe(0);
        else expect(outcome.code).not.toBe(0);
      }
    } finally { fs.rmSync(dir, { recursive: true, force: true }); }
  });

  test('sets the read-only application marker before the first login script executes', async ({ page }) => {
    const report = await runSuiteWithPage(page, {
      baseUrl, evidenceDir: path.resolve('test-results', 'production-readonly-init-fixture'),
      scenarios: ['tenant-isolation'], username: 'f006_admin', password: 'fixture-only',
      expectedUsername: 'f006_admin', expectedFactoryId: 'F006',
    });
    expect(report.scenarios.map(result => result.result)).toEqual(['PASS']);
    expect(await page.evaluate(() => localStorage.getItem('fixture-readonly-at-login'))).toBe('true');
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
  });

  for (const corrupt of [false, true]) {
    test(`operating report downloads ${corrupt ? 'reject JSON served as PDF' : 'save both requested formats'}`, async ({ page }, testInfo) => {
      await page.route('**/login', route => route.fulfill({
        contentType: 'text/html; charset=utf-8',
        // Keep the authentication response readable through the SPA transition.
        body: pageHtml('/login').replace("location.href = '/dashboard';",
          `history.pushState({}, '', '/dashboard');
           document.body.innerHTML = '<div class="app-layout"><header class="app-header">首页驾驶舱</header>'
             + '<aside class="app-sidebar"><div class="sidebar-logo"><span class="logo-title">${loginFactoryName}</span></div></aside></div>';`),
      }));
      await page.route('**/analytics/ai-reports/42', route => route.fulfill({
        contentType: 'text/html; charset=utf-8',
        body: `<main role="dialog"><article data-testid="report-body">
          <h2>经营解读与建议</h2><ul><li>订单数：42单，建议检查本期订单履约情况及发货进度。</li></ul>
          </article><button data-format="md">下载文本（.md）</button>
          <button data-format="pdf">导出 PDF</button><button data-format="pptx">导出 PPT</button></main>
          <script>for (const button of document.querySelectorAll('button')) button.onclick = async () => {
            const format = button.dataset.format;
            const blob = format === 'md' ? new Blob(['fixture report']) :
              await (await fetch('/api/mobile/F006/ai/reports/42/export?format=' + format)).blob();
            const link = document.createElement('a');
            link.href = URL.createObjectURL(blob);
            link.download = 'report-42.' + format;
            link.click();
            URL.revokeObjectURL(link.href);
          };</script>`,
      }));
      await page.route('**/api/mobile/F006/ai/reports/42/export?format=*', route => {
        const format = new URL(route.request().url()).searchParams.get('format');
        const contentType = format === 'pptx'
          ? 'application/vnd.openxmlformats-officedocument.presentationml.presentation'
          : corrupt ? 'application/json' : 'application/pdf';
        return route.fulfill({ status: 200, contentType, body: contentType === 'application/json' ? '{}' : format });
      });
      const report = await runSuiteWithPage(page, {
        baseUrl, evidenceDir: testInfo.outputPath('test-results'),
        scenarios: ['operating-report-export-readonly'], operatingReportId: 42,
        username: 'f006_admin', password: 'fixture-only', expectedFactoryId: 'F006',
      });
      expect(report.safetyPassed).toBe(true);
      expect(businessWriteCount).toBe(0);
      const [result] = report.scenarios;
      if (corrupt) {
        expect(result.result).toBe('TOOL_ERROR');
        expect(result.pageEvidence).toContainEqual({ error: 'pdf export returned HTTP 200 or an unexpected media type' });
      } else {
        expect(result.result, JSON.stringify(result.pageEvidence)).toBe('PASS');
        expect(result.pageEvidence).toContainEqual(expect.objectContaining({
          reportId: 42, reportGraphics: 0, measures: expect.objectContaining({ count: 1 }),
          pdfStatus: 200, pptxStatus: 200,
        }));
      }
    });
  }

  test('visual census records every bounded page without activating business controls', async ({ page }) => {
    test.setTimeout(120_000);
    const report = await runSuiteWithPage(page, {
      baseUrl, evidenceDir: path.resolve('test-results', 'visual-census-fixture'),
      username: 'f006_admin', password: 'fixture-only', scenarios: ['visual-page-census-readonly'],
    });
    expect(report.tenant.factoryId).toBe('F006');
    expect(report.authRequests).toHaveLength(1);
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
    expect(report.scenarios[0].pageEvidence).toHaveLength(VISUAL_PAGES.length);
    expect(report.scenarios[0].screenshots).toHaveLength(VISUAL_PAGES.length);
    // The fixture deliberately lacks most business landmarks: screenshots do not invent PASS.
    expect(report.scenarios[0].result).toBe('UNVERIFIED');
  });

  test('guided SmartBI flow uses bounded families, 100-product catalogue, and zero writes', async ({ page }) => {
    test.setTimeout(120_000);
    {
      const report = await runSuiteWithPage(page, {
        baseUrl, evidenceDir: path.resolve('test-results', 'smartbi-guided-fixture'),
        scenarios: [guidedScenario.id], username: 'f006_admin', password: 'fixture-only',
        productionReadonly: true,
      });
      expect(report.scenarios[0].result).toBe('PASS');
      expect(report.scenarios[0].pageEvidence.some(entry => entry.checks?.visibleFamiliesDistinct)).toBe(true);
      expect(report.scenarios[0].pageEvidence.some(entry => entry.subjectCount === 100)).toBe(true);
      expect(report.actualBusinessWrites).toBe(0);
      expect(report.blockedMutationAttempts).toHaveLength(0);
    }
  });

  test('suite stops before the next scenario after a blocked business mutation', async ({ page }) => {
    let laterRan = false;
    const trigger = { id: 'fixture-block-and-stop', run: async ctx => {
      await ctx.page.evaluate(() => fetch('/api/mobile/F006/orders', { method: 'POST' }).catch(() => null));
      return { ...createScenarioResult('fixture-block-and-stop', ctx.page.url()), result: 'TOOL_ERROR' };
    } };
    const later = { id: 'fixture-must-not-run', run: async () => { laterRan = true; return {}; } };
    SCENARIOS.push(trigger, later);
    try {
      const report = await runSuiteWithPage(page, { baseUrl, evidenceDir: path.resolve('test-results', 'visual-stop-fixture'), username: 'f006_admin', password: 'fixture-only', scenarios: [trigger.id, later.id] });
      expect(report.blockedMutationAttempts).toHaveLength(1);
      expect(report.actualBusinessWrites).toBe(0);
      expect(businessWriteCount).toBe(0);
      expect(laterRan).toBe(false);
      expect(report.scenarios).toHaveLength(1);
      expect(report.safetyPassed).toBe(false);
    } finally { SCENARIOS.splice(SCENARIOS.indexOf(trigger), 2); }
  });

  test('visual census rejects sidebar-only landmarks, redirects and ignored inventory tabs', async ({ page }) => {
    const pages = [
      { id: 'sidebar-only', path: '/fixture/sidebar', landmark: '采购' },
      { id: 'redirect', path: '/fixture/redirect', landmark: '采购' },
      { id: 'error-page', path: '/fixture/not-found', landmark: '采购' },
      { id: 'warehouse', path: '/fixture/inventory?tab=by-warehouse', landmark: '库存' },
      { id: 'total', path: '/fixture/inventory?tab=total', landmark: '库存' },
      { id: 'ignored-tab', path: '/fixture/ignored?tab=total', landmark: '库存' },
    ];
    await page.route('**/fixture/**', async route => {
      const url = new URL(route.request().url());
      if (url.pathname === '/fixture/redirect') return route.fulfill({ status: 302, headers: { location: '/dashboard' } });
      const tab = url.pathname === '/fixture/ignored' ? 'by-warehouse' : url.searchParams.get('tab');
      const body = tab
        ? `<main><h1>库存查询</h1><div class="hub-tabs"><button role="tab" id="tab-${tab}" aria-selected="true" aria-controls="pane-${tab}">${tab}</button><section id="pane-${tab}" role="tabpanel">${tab === 'total' ? '总库存汇总' : '分仓库存明细'}，这里是实际已加载的库存内容，用于验证当前标签页。</section></div></main>`
        : `<aside>采购 库存</aside><main><h1>${url.pathname.endsWith('not-found') ? '采购 404 页面不存在' : '无关的工作台'}</h1><p>侧栏有预期关键词但正文没有目标业务，不能判断页面验收通过。</p></main>`;
      await route.fulfill({ contentType: 'text/html; charset=utf-8', body });
    });
    const scenario = { id: 'fixture-census-identity', run: ctx => runVisualCensus(ctx, pages) };
    SCENARIOS.push(scenario);
    try {
      const report = await runSuiteWithPage(page, { baseUrl, evidenceDir: path.resolve('test-results', 'visual-identity-fixture'), username: 'f006_admin', password: 'fixture-only', scenarios: [scenario.id] });
      const results = report.scenarios[0].pageEvidence;
      expect(results.map(item => item.result)).toEqual(['UNVERIFIED', 'UNVERIFIED', 'UNVERIFIED', 'PASS', 'PASS', 'UNVERIFIED']);
      const warehouse = results[3];
      const total = results[4];
      expect(warehouse.activePanelId).toBe('pane-by-warehouse');
      expect(total.activePanelId).toBe('pane-total');
      expect(warehouse.activePanelVisible && total.activePanelVisible).toBe(true);
      expect(report.actualBusinessWrites).toBe(0);
      expect(report.blockedMutationAttempts).toHaveLength(0);
    } finally { SCENARIOS.splice(SCENARIOS.indexOf(scenario), 1); }
  });

  test('reuses one clean UI session and records zero business writes', async ({ page }) => {
    const evidenceDir = path.resolve('test-results', 'production-readonly-fixture');
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: ['tenant-isolation', 'bom-readonly', 'workflow-readonly', 'label-qc-readonly'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });
    expect(report.scenarios.map((result) => result.result)).toEqual(['PASS', 'UNVERIFIED', 'PASS', 'PASS']);
    expect(report.authRequests).toHaveLength(1);
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
    const persisted = require('node:fs').readFileSync(path.join(evidenceDir, 'report.json'), 'utf8');
    expect(persisted).not.toContain('f006_admin');
    expect(persisted).not.toContain('fixture-only');
  });

  test('waits for the SPA to mount past the boot splash before sampling the page', async ({ page }) => {
    const evidenceDir = path.resolve('test-results', 'production-readonly-boot-splash');
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: ['tenant-isolation', 'bom-readonly', 'label-qc-readonly'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });

    // 🔴 这条测试守的是「取样发生在应用挂载【之后】」。
    //    没有这道等待时, goto 的 domcontentloaded 在闪屏阶段就满足, body 只有
    //    「白垩纪 AI Agent / 正在加载应用…」二十来个字符 ⇒ landmark 全不命中
    //    ⇒ 每条都掉进 UNVERIFIED。生产上实测 16 个场景里 13 个是这么来的。
    const navigated = report.scenarios.filter((result) => result.scenario !== 'tenant-isolation');
    expect(navigated.map((result) => result.result)).toEqual(['UNVERIFIED', 'PASS']);

    for (const result of navigated) {
      const mountEvidence = result.pageEvidence.find((entry) => 'appMounted' in entry);
      // ⚠️ 「等了多久」必须每次都记下来 —— 否则下一个人分不清
      //    「应用没挂载」和「挂载了但页面缺东西」, 而那两件事的下一步动作相反。
      expect(mountEvidence, `${result.scenario} 缺少 appMounted 读数`).toBeTruthy();
      expect(mountEvidence.appMounted).toBe(true);
      // 夹具的闪屏延迟是 250ms; 若取样早于挂载, 这个数会明显偏小。
      expect(mountEvidence.appMountMs).toBeGreaterThanOrEqual(200);
      // 阳性对照: 正文必须是【挂载后】的内容, 不是闪屏那二十来个字符。
      const landmarkEvidence = result.pageEvidence.find((entry) => 'bodyTextLength' in entry);
      expect(landmarkEvidence.bodyTextLength).toBeGreaterThan(40);
      expect(landmarkEvidence.matchedLandmarks.length)
        .toBe(landmarkEvidence.expectedLandmarks.length);
    }
    expect(report.actualBusinessWrites).toBe(0);
  });

  test('waits past a pending shell and accepts only real workspace links as ready', async ({ page }) => {
    const evidenceDir = path.resolve('test-results', 'production-readonly-workspaces-fixture');
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: ['factory-management-workspaces-readonly'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });
    expect(report.scenarios).toHaveLength(1);
    expect(report.scenarios[0].result).toBe('PASS');
    const workspaceEvidence = report.scenarios[0].pageEvidence.find(entry => Array.isArray(entry.snapshots));
    expect(workspaceEvidence).toBeTruthy();
    expect(workspaceEvidence.visibleTargetCount).toBe(4);
    expect(workspaceEvidence.targetPaths).toEqual(WORKSPACE_FIXTURE.map(item => item.targetPath));
    expect(workspaceEvidence.targetLandmarkResults).toEqual([true, true, true, true]);
    expect(workspaceEvidence.workspaceStates).toEqual(['ready', 'ready', 'ready', 'ready']);
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
  });

  test('verifies the sales order lifecycle workspace without business writes', async ({ page }) => {
    const evidenceDir = path.resolve('test-results', 'production-readonly-sales-order-fixture');
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: ['tenant-isolation', 'sales-order-lifecycle-readonly'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });
    expect(report.scenarios.map((result) => result.result)).toEqual(['PASS', 'PASS']);
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
    expect(salesOrderReadCount).toBe(6);
    expect(maxConcurrentSalesOrderReads).toBe(1);
  });

  test('aborts an unexpected mutation before the fixture server receives it', async ({ page }) => {
    const guard = await installMutationGuard(page.context(), { scenarioRef: { value: 'fixture-block-test' } });
    await page.goto(`${baseUrl}/dashboard`);
    const outcome = await page.evaluate(async () => {
      try { await fetch('/api/mobile/F006/boms/276', { method: 'DELETE' }); return 'sent'; }
      catch { return 'blocked'; }
    });
    expect(outcome).toBe('blocked');
    expect(guard.blockedMutationAttempts).toHaveLength(1);
    expect(guard.actualBusinessWrites).toBe(0);
    expect(businessWriteCount).toBe(0);
    await guard.dispose();
  });

  test('allows the exact query-only workflow resolver without counting a business write', async ({ page }) => {
    const guard = await installMutationGuard(page.context(), { scenarioRef: { value: 'fixture-resolver-test' } });
    await page.goto(`${baseUrl}/dashboard`);
    const status = await page.evaluate(async () => {
      const response = await fetch('/api/mobile/F006/product-process-workflows/resolve-by-outputs', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ productTypeIds: ['P1'] }),
      });
      return response.status;
    });
    expect(status).toBe(200);
    expect(guard.readonlyPostRequests).toHaveLength(1);
    expect(guard.actualBusinessWrites).toBe(0);
    expect(readonlyResolverCount).toBe(1);
    expect(businessWriteCount).toBe(0);
    await guard.dispose();
  });

  test('rejected fixture login stays on the login page without creating a session', async ({ page }) => {
    loginStatus = 500;
    await page.goto(baseUrl + '/login');
    const rejected = page.waitForResponse(response =>
      response.url() === baseUrl + '/api/mobile/auth/unified-login');
    await page.getByRole('button', { name: '登录' }).click();
    expect((await rejected).status()).toBe(500);
    await expect(page.getByRole('alert')).toHaveText('fixture login rejected');
    expect(await page.evaluate(() => localStorage.getItem('cretas_user'))).toBeNull();
    await expect(page).toHaveURL(baseUrl + '/login');
    expect(businessWriteCount).toBe(0);
  });

  test('persists a sanitized TOOL_ERROR report when bootstrap fails', async ({ page }) => {
    loginStatus = 500;
    const evidenceDir = path.resolve('test-results', 'production-readonly-fixture-failure');
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: ['tenant-isolation'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });
    expect(report.scenarios).toHaveLength(1);
    expect(report.scenarios[0].scenario).toBe('ui-login');
    expect(report.scenarios[0].result).toBe('TOOL_ERROR');
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.authRequests).toHaveLength(1);
    const persisted = require('node:fs').readFileSync(path.join(evidenceDir, 'report.json'), 'utf8');
    expect(persisted).not.toContain('f006_admin');
    expect(persisted).not.toContain('fixture-only');
    await expect(page).toHaveURL(baseUrl + '/login');
  });

  test('rejects a genuine authenticated factory-name mismatch after the shell is ready', async ({ page }) => {
    loginFactoryName = '另一工厂';
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir: path.resolve('test-results', 'production-readonly-factory-name-mismatch'),
      scenarios: ['tenant-isolation'],
      username: 'f006_admin',
      password: 'fixture-only',
      expectedUsername: 'f006_admin',
      expectedFactoryId: 'F006',
      productionReadonly: true,
    });
    expect(report.scenarios).toHaveLength(1);
    expect(report.scenarios[0].scenario).toBe('ui-login');
    expect(report.scenarios[0].result).toBe('TOOL_ERROR');
    expect(report.scenarios[0].pageEvidence.some(entry => /Factory display name does not match/.test(entry.error || ''))).toBe(true);
    expect(report.actualBusinessWrites).toBe(0);
    expect(report.blockedMutationAttempts).toHaveLength(0);
    expect(businessWriteCount).toBe(0);
  });
});

test('screenshot contact masks cover only contact fields and leave adjacent quantities readable', async ({ page }, testInfo) => {
  await page.setContent('<style>td{padding:16px}body{font:16px Arial}</style><table><thead><tr><th>联系电话</th><th>数量</th><th>邮箱</th></tr></thead><tbody><tr><td id="phone">02112345678</td><td id="quantity">20 kg / 50 盒</td><td id="email">fixture@example.invalid</td></tr></tbody></table><p id="mixed">电话 13800138000，数量 <b id="inline-quantity">8 kg</b></p>');
  const count = await installContactMasks(page);
  expect(count).toBeGreaterThan(0);
  const covered = async selector => page.locator(selector).evaluate(el => {
    const r = el.getBoundingClientRect();
    return [...document.querySelectorAll('[data-cretas-contact-mask]')].some(mask => { const m = mask.getBoundingClientRect(); return m.left <= r.left + r.width / 2 && m.right >= r.left + r.width / 2 && m.top <= r.top + r.height / 2 && m.bottom >= r.top + r.height / 2; });
  });
  expect(await covered('#phone')).toBe(true);
  expect(await covered('#email')).toBe(true);
  expect(await covered('#quantity')).toBe(false);
  expect(await covered('#inline-quantity')).toBe(false);
  const screenshot = createScreenshotWriter(page, testInfo.outputPath('contact-mask'));
  await screenshot('contacts-redacted');
  expect(await page.locator('[data-cretas-contact-mask]').count()).toBe(0);
  expect(await page.locator('#quantity').innerText()).toBe('20 kg / 50 盒');
  expect(await page.locator('#phone').innerText()).toBe('02112345678');
});

test('screenshot failure removes temporary masks', async ({ page }) => {
  await page.setContent('<p>fixture@example.invalid</p>');
  const originalScreenshot = page.screenshot.bind(page);
  page.screenshot = async () => { throw new Error('fixture capture failure'); };
  try {
    await expect(createScreenshotWriter(page, 'test-results/contact-failure')('failure')).rejects.toThrow('fixture capture failure');
    expect(await page.locator('[data-cretas-contact-mask]').count()).toBe(0);
  } finally { page.screenshot = originalScreenshot; }
});
