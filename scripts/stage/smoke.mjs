import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';

const [root, shots, llm] = process.argv.slice(2);
const origin = 'http://127.0.0.1:13010';
const factory = '/api/mobile/F006';
const password = process.env.STAGE_SMOKE_PASSWORD;
const require = createRequire(path.join(root, 'web-admin', 'package.json'));
const { chromium } = require('@playwright/test');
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
  assert.equal(response.status(), expectedStatus, route);
  if (expectedStatus === 403) return { status: 403 };
  const json = await response.json();
  assert.equal(json.success, true, json.message || route);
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
async function reportReceiveAndShip(page) {
  const run = 'local-stage-' + randomUUID();
  const date = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date());
  const raw = { id: 'RMT-F006-001', name: 'Stage raw material', code: 'STAGE-RM' };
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
  await api(page, factory + '/bom/recipes/ensure-draft', { productTypeId: product.id, workflowRevisionId: draft.revisionId });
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
    idempotencyKey: run + '-settle', confirm: true, defectCountOutcome: 'COUNTED', defectQuantity: 0,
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
  const delivery = await api(page, factory + '/sales/deliveries', {
    customerId: 'CUS-F006-STAGE', deliveryDate: date, idempotencyKey: run + '-delivery',
    items: [{ productTypeId: product.id, deliveredQuantity: quantity, unit: receipt.quantityUnit, unitPrice: 30, sourceWarehouseCode: 'WH-FG' }],
  });
  assert(delivery.id && delivery.items?.[0]?.id);
  const shipment = await api(page, `${factory}/sales/deliveries/${delivery.id}/shipments`, {
    plannedShipmentDate: date, deliveryMode: 'FULL', deliveryMethod: 'SELF_PICKUP', idempotencyKey: run + '-shipment',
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
  const history = await api(page, factory + '/warehouse/deliveries/history?page=1&size=20');
  assert(history.content.some(row => String(row.id) === String(shipment.id) && row.status === 'SHIPPED'),
    'Exact shipment missing from fresh warehouse history');
  return { planId, planNumber: planned.planNumber, batch, productionBatchId: productionBatch.id, shipmentId: shipment.id };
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
    const [response] = await Promise.all([
      dashboard.waitForResponse(reply =>
        reply.url().startsWith(origin + factory + '/smart-bi/dashboard'), { timeout: 25000 }),
      dashboard.goto(origin + '/smart-bi/dashboard'),
    ]);
    assert(response.ok() && (await response.json()).success, 'Dashboard data did not load');
    await screenshot(dashboard, 'dashboard');
    return { status: response.status() };
  });
  const questions = ['本月销售额是多少？', '最近七天每天的产量是多少？', '当前库存金额最高的三种原料是什么？'];
  for (const [index, question] of questions.entries()) {
    await check(`smartbi-${index + 1}`, async () => {
      if (llm !== 'True') throw new Unmeasured('An approved ready LLM provider is required');
      const query = authenticated();
      await query.goto(origin + '/smart-bi/query');
      const input = query.getByTestId('aiq-input-area').locator('textarea');
      await input.fill(question);
      await input.press('Enter');
      const answer = query.getByTestId('aiq-assistant-body').last();
      await answer.locator('.ai-answer-markdown').waitFor({ state: 'visible', timeout: 90000 });
      const text = (await answer.innerText()).trim();
      await screenshot(query, `smartbi-${index + 1}`);
      assert(/\d/.test(text) && !/超时|连接失败|暂不可用|请重试|无法回答|没有数据/.test(text), 'No measured numeric answer');
      return { question, answer: text };
    });
  }
  const chain = await check('report-receive-ship', async () => {
    const active = authenticated();
    const result = await reportReceiveAndShip(active);
    await active.goto(origin + '/production/plans');
    await screenshot(active, 'report-receive-ship');
    return result;
  });
  await check('recall-preview-readonly', async () => {
    const recall = authenticated();
    if (!chain?.productionBatchId) throw new Unmeasured('No exact production batch ID from the receipt chain');
    const url = origin + '/quality/recalls?batchId=' + encodeURIComponent(chain.productionBatchId);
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
      return { batchId: chain.productionBatchId, writes };
    } finally { await recall.unroute('**/quality-recalls**', guard); }
  });
  await check('warehouse-permission-negative', async () => {
    const allowed = authenticated();
    const endpoint = factory + '/warehouse/deliveries/history?page=1&size=20';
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
