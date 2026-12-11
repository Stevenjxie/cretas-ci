import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';

const [root, shots, askConfigPath] = process.argv.slice(2);
const ask = JSON.parse(await readFile(askConfigPath, 'utf8'));
const origin = 'http://127.0.0.1:13010';
const factory = '/api/mobile/F006';
const password = process.env.STAGE_SMOKE_PASSWORD;
const require = createRequire(path.join(root, 'web-admin', 'package.json'));
const { chromium, expect } = require('@playwright/test');
const { performUiLogin } = require(path.join(root, 'scripts/e2e/production-readonly/core/ui-login.js'));
const cases = [];
class Unmeasured extends Error {}

function diagnostic(error) {
  const message = error instanceof Error ? error.message : String(error);
  return password ? message.replaceAll(password, '[redacted]') : message;
}

async function check(id, run) {
  const started = Date.now();
  try {
    const detail = await run();
    cases.push({ id, status: 0, detail, durationMs: Date.now() - started });
    return detail;
  } catch (error) {
    cases.push({ id, status: error instanceof Unmeasured ? 2 : 1, error: diagnostic(error), durationMs: Date.now() - started });
  }
}

async function api(page, route, data, expectedStatus = 200, method = data === undefined ? 'GET' : 'POST') {
  assert(route.startsWith(factory + '/'));
  const token = await page.evaluate(() => localStorage.getItem('cretas_access_token'));
  assert(token, 'Live F006 token missing');
  const response = await page.request.fetch(origin + route, {
    method, data,
    headers: { authorization: `Bearer ${token}` }, maxRedirects: 0, timeout: 30000,
  });
  const json = await response.json().catch(() => null);
  assert.equal(response.status(), expectedStatus, `${route} ${json?.errorCode || ''} ${json?.message || ''}`);
  if (expectedStatus === 403) return { status: 403 };
  assert.equal(json?.success, true, json?.message || route);
  return json.data;
}

async function login(context, username, expectedRole) {
  const page = await context.newPage();
  await page.goto(origin + '/login');
  const proof = await performUiLogin(page, {
    username, password, expectedUsername: username, expectedFactoryId: 'F006',
    expectedRole, requireFactoryResponseProof: true,
  });
  return { page, proof };
}

function screenshot(page, name) {
  return page.screenshot({ path: path.join(shots, name + '.png'), fullPage: true });
}

// The workflow, report, settlement and shipment requests follow the current
// loopback acceptance in scripts/e2e/daily-review/p0_business_flow.py.
async function reportReceiveAndShip(page, recordBatch) {
  const run = 'local-stage-' + randomUUID();
  const date = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date());
  const raw = { id: 'RMT-F006-001', name: 'Stage raw material', code: 'STAGE-RM' };
  // Establish reportable workshop stock through the current inventory entry point.
  const workshop = 'd5914dcb-c797-42dd-964c-da639e1375aa';
  const packaging = 'RMT-F006-TEST-003';
  await api(page, factory + '/material-batches/opening', {
    batchKey: 'local-stage-smoke-opening-v1',
    items: [
      { materialTypeId: raw.id, warehouseId: workshop, quantity: 100, quantityUnit: 'kg', unitPrice: 12 },
      { materialTypeId: packaging, warehouseId: workshop, quantity: 100, quantityUnit: '个', unitPrice: 2 },
    ],
  });
  const product = await api(page, factory + '/product-types', {
    code: 'STG-' + run.slice(-12), name: 'Stage finished product ' + run.slice(-12), unit: 'kg',
    netContentQuantity: 1000, netContentUnit: 'g', shelfLifeDays: 30, productCategory: 'FINISHED_PRODUCT', isActive: true,
  });
  assert(product.id, 'New product ID missing');
  const material = (id, kind, item, x) => ({
    id, kind, position: { x, y: 0 },
    data: { name: item.name, skuId: item.id, skuCode: item.code, baseUnit: 'kg', bound: true },
  });
  const workflow = factory + '/product-process-workflows/' + product.id;
  const draft = await api(page, workflow + '/draft', {
    schemaVersion: 1,
    nodes: [
      material('raw', 'RAW_MATERIAL', raw, 0),
      { id: 'cook', kind: 'PROCESS', position: { x: 260, y: 0 }, data: {
        workProcessId: 'WP-F006-STAGE-4', processName: '气调包装', reportingSelectionMode: 'ACTUAL_IO',
        inputUnit: 'kg', outputUnit: 'kg', conversionRule: { mode: 'ACTUAL_WEIGHT' },
        ports: [
          { id: 'in-raw', direction: 'INPUT', materialNodeId: 'raw', materialKind: 'RAW_MATERIAL', unit: 'kg', ordinal: 0 },
          { id: 'out-fg', direction: 'OUTPUT', materialNodeId: 'finished', materialKind: 'FINISHED_GOOD', unit: 'kg', ordinal: 0 },
        ],
      } },
      material('finished', 'FINISHED_GOOD', product, 520),
    ],
    edges: [
      { id: 'raw-cook', source: 'raw', sourceHandle: 'output', target: 'cook', targetHandle: 'in-raw' },
      { id: 'cook-fg', source: 'cook', sourceHandle: 'out-fg', target: 'finished', targetHandle: 'input' },
    ],
    viewport: { x: 0, y: 0, zoom: 1 },
  }, 200, 'PUT');
  const bom = await api(page, factory + '/bom/recipes/ensure-draft', {
    productTypeId: product.id, workflowRevisionId: draft.revisionId,
  });
  await api(page, `${factory}/bom/recipes/${bom.id}/items`, {
    materialTypeId: packaging, standardQuantity: 1, unit: '个',
    materialCategory: 'PACKAGING', packagingRole: 'PRIMARY_CONTAINER', naturalQuantity: 1,
  });
  await api(page, workflow + '/publish', { lockVersion: draft.lockVersion });
  await api(page, factory + '/config/cost-settings', { laborHourlyRate: 20 }, 200, 'PUT');
  const planned = await api(page, factory + '/production-plans', {
    clientRequestId: run + '-plan', productTypeId: product.id, plannedQuantity: 2, plannedDate: date,
    expectedCompletionDate: date, sourceType: 'MANUAL', planType: 'FROM_INVENTORY', skipProcessReporting: false,
  });
  const planId = planned.id;
  assert(planId && planned.planNumber, 'New production plan identity missing');
  const plan = `${factory}/production-plans/${encodeURIComponent(planId)}`;
  const productionBatch = await api(page, plan + '/create-batch', {});
  assert(productionBatch.id, 'New production batch identity missing');
  recordBatch(productionBatch.id);
  const row = await api(page, plan + '/process-sheet/row/submit', {
    clientRowId: run + '-row', idempotencyKey: run + '-row', processCode: 'xiuyou', processOrder: 1,
    processName: '气调包装', processDate: date, productTypeId: product.id, finished: true,
    inputQuantity: 3, inputUnit: 'kg', outputQuantity: 2, outputUnit: 'kg', unit: 'kg',
    materialNodeId: 'finished', workflowPortId: 'out-fg',
    materialInputTotals: [{ materialTypeId: raw.id, quantity: 3, unit: 'kg', workflowPortId: 'in-raw', materialNodeId: 'raw' }],
    laborSegments: [{ startTime: '00:01', endTime: '00:11', workerCount: 1 }],
  });
  assert(row.batchNumber, 'Report output batch number missing');
  const before = await api(page, plan + '/settlement-prefill');
  assert.equal(Number(before.prefill.actualFinishedQuantity), 2);
  const pending = await api(page, plan + '/settle', {
    idempotencyKey: run + '-settle', confirm: true, defectCountOutcome: 'NONE_CONFIRMED',
  });
  assert.equal(pending.postingStatus, 'PENDING_WAREHOUSE_RECEIPT');
  const receipt = await api(page, plan + '/warehouse-receipt', {
    idempotencyKey: run + '-receipt', outputLines: [{
      productTypeId: product.id, batchNumber: row.batchNumber, receivedQuantity: 2, quantityUnit: 'kg',
    }],
  });
  assert.equal(receipt.productionPlanId, planId);
  const batch = receipt.finishedGoodsBatchId;
  assert(batch, 'Warehouse receipt did not create a finished goods batch');
  const posted = await api(page, plan + '/settlement');
  assert(['POSTED', 'POSTED_WITH_TOLERANCE'].includes(posted.postingStatus));
  const quantity = Number(receipt.warehouseReceivedQuantity);
  assert(quantity > 0 && receipt.quantityUnit);
  const customerId = 'CUS-F006-STAGE';
  const deliveryAddress = '本机 Stage 合成收货地址（仅测试）';
  const order = await api(page, factory + '/sales/orders', {
    customerId, orderDate: date, requiredDeliveryDate: date,
    processingMode: 'STANDARD_SALE', materialSupplyMode: 'FACTORY_SUPPLIED',
    items: [{ productTypeId: product.id, quantity, unit: receipt.quantityUnit, unitPrice: 30, taxRate: 0, sourceWarehouseCode: 'WH-FG' }],
  });
  const confirmedOrder = await api(page, `${factory}/sales/orders/${order.id}/confirm`, {});
  assert.equal(confirmedOrder.status, 'FINANCE_APPROVED', 'Synthetic low-value order must pass the normal approval policy');
  const orderReadback = await api(page, `${factory}/sales/orders/${order.id}`);
  const orderItem = orderReadback.items.find(line => line.productTypeId === product.id);
  assert(orderItem?.id, 'Exact sales order line missing');
  const delivery = await api(page, factory + '/sales/deliveries', {
    customerId, salesOrderId: order.id, deliveryDate: date, deliveryAddress, idempotencyKey: run + '-delivery',
    items: [{ salesOrderItemId: orderItem.id, productTypeId: product.id, deliveredQuantity: quantity,
      unit: receipt.quantityUnit, unitPrice: 30, sourceWarehouseCode: 'WH-FG' }],
  });
  assert(delivery.id && delivery.items?.[0]?.id);
  const shipment = await api(page, `${factory}/sales/deliveries/${delivery.id}/shipments`, {
    plannedShipmentDate: date, deliveryMode: 'FULL', deliveryMethod: 'SELF_PICKUP', deliveryAddress, idempotencyKey: run + '-shipment',
    items: [{ parentDeliveryItemId: delivery.items[0].id, quantity }],
  });
  assert(shipment.id && shipment.items?.[0]?.id);
  const item = shipment.items[0].id;
  const allocated = await api(page, `${factory}/sales-deliveries/items/${item}/batch-allocations`, {
    allocations: [{ finishedGoodsBatchId: batch, allocatedQty: quantity }],
  });
  assert.equal(allocated.fullyAllocated, true);
  const confirmed = await api(page, `${factory}/warehouse/deliveries/${shipment.id}/confirm`, {
    actualQuantities: { [item]: quantity },
  });
  assert.equal(confirmed.status, 'SHIPPED');
  assert(confirmed.deliveryNumber, 'Confirmed shipment number missing');
  const history = await api(page, factory + '/warehouse/deliveries/history?page=1&size=20');
  assert(history.content.some(row => String(row.id) === String(shipment.id) && row.status === 'SHIPPED'),
    'Exact shipment missing from fresh warehouse history');
  return { planId, planNumber: planned.planNumber, batch, productionBatchId: productionBatch.id, salesOrderId: order.id,
    shipmentId: shipment.id, deliveryNumber: confirmed.deliveryNumber };
}

let browser;
try {
  assert(password, 'Stage fixture password missing');
  browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN', '--window-size=1920,1080'] });
  const contextOptions = { locale: 'zh-CN', viewport: { width: 1920, height: 1080 }, recordVideo: { dir: shots } };
  const context = await browser.newContext(contextOptions);
  // Browser UI can reach only the stage gateway. Business calls below also use
  // an exact F006 path and disable redirects.
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
  const session = await check('login', async () => {
    const session = await login(context, 'f006_admin', 'factory_super_admin');
    await screenshot(session.page, 'login');
    return session.proof;
  });
  const page = context.pages()[0];
  function authenticated() {
    if (!session) throw new Unmeasured('A fresh F006 admin login is required');
    return page;
  }
  await check('dashboard', async () => {
    const dashboard = authenticated();
    try {
      // On a shared host, cold dashboard navigation can take longer than the API itself.
      const [response] = await Promise.all([
        dashboard.waitForResponse(reply =>
          reply.url().startsWith(origin + '/smartbi-api/api/smartbi/factory/external-production/overview?factory_id=F006'),
          { timeout: 75000 }),
        dashboard.goto(origin + '/smart-bi/dashboard', { timeout: 75000 }),
      ]);
      const body = await response.json();
      assert(response.ok() && body.success, 'Dashboard source lookup failed');
      await dashboard.locator('.smart-bi-dashboard, [data-testid="blacklake-fixed-board"]').first()
        .waitFor({ state: 'visible', timeout: 25000 });
      // web-admin/src/router/smartBiNavigation.ts redirects the legacy /smart-bi/dashboard to /smart-bi/overview;
      // the board locator above proves the target page mounted.
      assert.equal(new URL(dashboard.url()).pathname, '/smart-bi/overview');
      return { status: response.status(), source: body.data?.sourceSystem ?? null };
    } finally { await screenshot(dashboard, 'dashboard'); }
  });
  const questions = ['本月销售额是多少？', '最近七天每天的产量是多少？', '当前库存金额最高的三种原料是什么？'];
  for (const [index, question] of questions.entries()) {
    const id = `smartbi-${index + 1}`;
    if (!ask.ready) {
      cases.push({ id, status: 2, error: ask.issue, durationMs: null,
        detail: { question, models: [], answerMs: null, missingEnvironment: ask.missingEnvironment } });
      continue;
    }
    await check(id, async () => {
      const query = authenticated();
      try {
        await query.goto(origin + '/smart-bi/query');
        const area = query.getByTestId('aiq-input-area');
        const input = area.getByLabel('AI 智能问答输入', { exact: true });
        const send = area.getByRole('button', { name: '发送', exact: true });
        await input.fill(question);
        await expect(send).toBeEnabled();
        const identity = `stage-ask-${randomUUID()}`;
        const questionHash = createHash('sha256').update(question).digest('hex');
        const offset = (await readFile(ask.observations)).length;
        await query.setExtraHTTPHeaders({ 'X-Correlation-ID': identity });
        const started = performance.now();
        await send.click();
        const answer = query.getByTestId('aiq-assistant-body').last();
        await answer.locator('.ai-answer-markdown').waitFor({ state: 'visible', timeout: 90000 });
        await expect(input).toBeEnabled({ timeout: 90000 });
        const text = (await answer.innerText()).trim();
        const answerMs = Math.round(performance.now() - started);
        const rows = (await readFile(ask.observations)).subarray(offset).toString('utf8').trim();
        const models = [...new Set(rows.split('\n').filter(Boolean).map(row => JSON.parse(row))
          .filter(row => row.identity === identity || row.identity === questionHash)
          .map(row => row.model))];
        assert(/\d/.test(text) && !/超时|连接失败|暂不可用|请重试|无法回答|没有数据/.test(text), 'No measured numeric answer');
        if (!models.length) throw new Unmeasured('No Python router model recorded for this question');
        return { question, answer: text, models, answerMs };
      } finally {
        await query.setExtraHTTPHeaders({});
        await screenshot(query, id);
      }
    });
  }
  let productionBatchId;
  await check('report-receive-ship', async () => {
    const active = authenticated();
    const result = await reportReceiveAndShip(active, id => { productionBatchId = id; });
    await active.goto(origin + '/warehouse/shipments');
    await active.getByRole('tab', { name: '已完成发货', exact: true }).click();
    const shipped = active.getByTestId('formal-deliveries-table').getByRole('row')
      .filter({ hasText: result.deliveryNumber });
    await shipped.getByText('已发货', { exact: true }).waitFor({ state: 'visible', timeout: 25000 });
    await screenshot(active, 'report-receive-ship');
    return result;
  });
  await check('recall-preview-readonly', async () => {
    const recall = authenticated();
    if (!productionBatchId) throw new Unmeasured('No exact production batch ID from the production plan');
    const url = origin + '/quality/recalls?batchId=' + encodeURIComponent(productionBatchId);
    let writes = 0;
    const guard = async route => {
      const request = route.request();
      if (new URL(request.url()).pathname.startsWith(factory + '/quality-recalls') && request.method() !== 'GET') {
        writes++;
        return route.abort();
      }
      return route.fallback();
    };
    await recall.route('**/quality-recalls**', guard);
    try {
      const [response] = await Promise.all([
        recall.waitForResponse(reply =>
          reply.url().startsWith(origin + factory + '/quality-recalls/preview?'), { timeout: 25000 }),
        recall.goto(url),
      ]);
      const data = await response.json();
      assert(response.ok() && data.success && data.data, 'Recall initiation preview failed');
      await screenshot(recall, 'recall-preview');
      assert.equal(writes, 0);
      return { batchId: productionBatchId, writes };
    } finally { await recall.unroute('**/quality-recalls**', guard); }
  });
  await check('factory-admin-permission-negative', async () => {
    const allowed = authenticated();
    const endpoint = factory + '/ai/agent/rules';
    await api(allowed, endpoint);
    const viewerContext = await browser.newContext(contextOptions);
    await viewerContext.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    const { page: viewer } = await login(viewerContext, 'f006_viewer', 'viewer');
    const denial = await api(viewer, endpoint, undefined, 403);
    await screenshot(viewer, 'permission-negative');
    return { positiveStatus: 200, negativeStatus: denial.status };
  });
} catch (error) {
  console.error(diagnostic(error));
} finally {
  if (browser) {
    for (const context of browser.contexts()) await context.close();
    await browser.close();
  }
  const status = cases.some(item => item.status === 1) ? 1
    : cases.length !== 8 || cases.some(item => item.status === 2) ? 2 : 0;
  await writeFile(path.join(shots, 'result.json'), JSON.stringify({ status, cases, headed: true, locale: 'zh-CN' }, null, 2));
  process.exitCode = status;
}
