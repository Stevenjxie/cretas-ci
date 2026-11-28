'use strict';

// Supply the exact two completed events to the canonical production-readonly CLI.
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const harness = path.resolve(__dirname, '../../../e2e/production-readonly');
const { SCENARIOS } = require(path.join(harness, 'core/run-suite.js'));
const { runReadOnlyPageScenario } = require(path.join(harness, 'scenarios/_shared.js'));

const work = process.argv[2];
if (!work || !process.env.TEST_F006_ADMIN_PASS) {
  throw new Error('Pass the private P2R4 evidence folder and load the local .env.test');
}
const pages = ['LSM-20261015-01', 'LSM-20261110-01'].flatMap(key => {
  const result = JSON.parse(readFileSync(path.join(work, `${key}-recall-complete.json`), 'utf8'));
  const { id, batchId, eventCode, batchNumber } = result.event;
  if (!Number.isSafeInteger(id) || !Number.isSafeInteger(batchId) || !result.follow_up.completed
      || !/^RECALL-[0-9A-F-]+$/.test(eventCode) || !/^PB-[0-9A-Z-]+$/.test(batchNumber)) {
    throw new Error('The exact completed LSMDEMO recall and batch must be available');
  }
  return [
    { id: `recall-${id}`, path: `/quality/recalls?batchId=${batchId}&recallId=${id}`, landmark: eventCode,
      quantity: result.event.shipments[0].returnedQuantity },
    { id: `trace-${batchId}`, path: `/production/traceability?batchNumber=${batchNumber}`, landmark: batchNumber },
  ];
});

async function proveTenant(context) {
  // The generic visual flow validates the dedicated demo session via /me.
  const identity = await context.page.evaluate(async () => {
    const token = localStorage.getItem('cretas_access_token');
    if (!token) return { status: 0 };
    const response = await fetch('/api/mobile/auth/me', {
      headers: { Authorization: `Bearer ${token}` },
      redirect: 'error',
    });
    const { success, data } = await response.json();
    return { status: response.status, success, factoryId: data?.factoryId, role: data?.roleCode };
  });
  if (context.expectedFactoryId !== 'LSMDEMO' || identity.factoryId !== 'LSMDEMO'
      || identity.role !== 'factory_super_admin' || identity.status !== 200 || !identity.success) {
    throw new Error('The read-only browser session did not independently prove LSMDEMO');
  }
  return identity;
}

let tenant;
for (const definition of pages) {
  SCENARIOS.push({
    id: definition.id,
    async run(context) {
      tenant ||= await proveTenant(context);
      return runReadOnlyPageScenario(context, {
        ...definition,
        landmarks: [definition.landmark],
        screenshot: true,
        async inspect(page) {
          if (page.url() !== new URL(definition.path, context.baseUrl).href) throw new Error('Exact page route changed');
          if (definition.quantity == null) return { tenant, batch: definition.landmark };
          const detail = page.locator('.detail-card').first();
          const summary = detail.locator('.follow-up-summary');
          await summary.waitFor({ state: 'visible' });
          const content = await detail.innerText();
          const followUp = await summary.innerText();
          if (!content.includes('已结案') || !content.includes(`已完成退货 ${definition.quantity} 盒`)
              || !content.includes('已记录联系') || (followUp.match(/已核对/g) || []).length !== 2) {
            throw new Error('Recall page did not show the closed workflow and both follow-up checks');
          }
          await summary.scrollIntoViewIfNeeded();
          return { tenant, event: definition.landmark, returned: definition.quantity,
            closed: true, inventoryResolved: true, receivableResolved: true };
        },
      });
    },
  });
}
process.env.E2E_FACTORY_ID = 'LSMDEMO';
process.env.E2E_USERNAME = 'lsmdemo_admin';
process.env.E2E_EXPECTED_USERNAME = 'lsmdemo_admin';
process.env.E2E_EXPECTED_ROLE = 'factory_super_admin';
process.env.E2E_PASSWORD = process.env.TEST_F006_ADMIN_PASS;
const cli = path.join(harness, 'cli-runner.mjs');
process.argv = [process.execPath, cli, '--production-readonly', '--base-url', 'https://admin.cretaceousfuture.com',
  '--scenario', pages.map(page => page.id).join(','), '--evidence-dir',
  path.join('.playwright-mcp', 'lsmdemo-p2r4', new Date().toISOString().replace(/[:.]/g, '-'))];
import(pathToFileURL(cli).href).catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
