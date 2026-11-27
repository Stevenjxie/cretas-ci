// Run against the local Vite server: node tests/sales-allocation-dialog-qa.mjs before|after
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { chromium } from 'playwright';

const phase = process.argv[2];
assert.ok(['before', 'after'].includes(phase));
const origin = 'http://127.0.0.1:5179';
const legacy = { id: 71, productTypeId: 'SKU1', deliveredQuantity: 6, unit: 'box' };
const recommended = { id: 72, productTypeId: 'SKU2', salesOrderItemId: 703, deliveredQuantity: 2, unit: 'kg' };
const shipment = {
  id: 'SHIP1', deliveryNumber: 'SHIP-QA-01', status: 'PICKED', recordRole: 'CHILD',
  deliveryDate: '2026-11-26', items: [legacy, recommended],
};
const order = {
  id: 'SO1', orderNumber: 'SO-QA-01', status: 'FINANCE_APPROVED', orderDate: '2026-11-26',
  items: [
    { id: 701, productTypeId: 'SKU1', productName: '青花椒鸡肉', quantity: 6, unit: 'box' },
    { id: 703, productTypeId: 'SKU2', productName: '香辣牛肉', quantity: 2, unit: 'kg' },
  ],
};
const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN'] });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, locale: 'zh-CN' });
  await page.addInitScript(() => {
    localStorage.setItem('cretas_access_token', 'local-fixture');
    localStorage.setItem('cretas_user', JSON.stringify({
      id: 1, username: 'fixture', userType: 'factory',
      factoryUser: { factoryId: 'FIXTURE', factoryName: '本地夹具', role: 'factory_super_admin',
        factoryType: 'FACTORY', businessDomain: 'FACTORY', permissions: ['sales:read', 'sales:read_write'] },
    }));
  });
  await page.route('**/*', async route => {
    const { origin: requestOrigin, pathname: path } = new URL(route.request().url());
    if (requestOrigin !== origin) return route.abort();
    if (!path.startsWith('/api/')) return route.continue();
    let data = [];
    if (path.endsWith('/permissions/current')) data = { sales: 'rw', sales_order: 'rw', dashboard: 'r' };
    if (path.endsWith('/sales/orders/SO1')) data = order;
    if (path.endsWith('/sales/deliveries/by-order/SO1')) data = [shipment];
    if (path.endsWith('/sales/deliveries/SHIP1')) data = shipment;
    if (path.endsWith('/items/71/batch-allocations')) data = [{
      finishedGoodsBatchId: 'B1', batchNumber: 'FG-001', allocatedQty: 6, unit: 'box',
      productionDate: '2026-11-24', eligible: true,
    }];
    if (path.endsWith('/items/72/batch-allocations/recommend-fifo')) data = [{
      batchId: 'B2', batchNumber: 'FG-002', productionDate: '2026-11-25',
      recommendedQuantity: 2, availableQuantity: 4, unit: 'kg', batchNativeUnit: 'kg',
    }];
    await route.fulfill({ json: { success: true, data } });
  });
  await page.goto(`${origin}/sales/orders/SO1`, { waitUntil: 'domcontentloaded' });
  await page.getByRole('tab', { name: /发货记录/ }).click({ timeout: 90000 }).catch(async error => {
    console.error(page.url(), (await page.locator('body').innerText()).slice(0, 1800));
    throw error;
  });
  await page.getByRole('button', { name: /分配批次|继续分配\/修改批次/ }).click();
  const dialog = page.getByRole('dialog', { name: '成品批次分配' });
  await dialog.getByText('FG-001', { exact: true }).waitFor();
  const headers = ['批次号', '生产日期', '可用数量', '分配数量'];
  if (phase === 'after') {
    for (const name of ['青花椒鸡肉', '香辣牛肉']) {
      assert.equal(await dialog.getByText(name, { exact: true }).count(), 1);
    }
    for (const [batch, date, available] of [['FG-001', '2026-11-24', '—'], ['FG-002', '2026-11-25', '4',]]) {
      const row = dialog.getByRole('row').filter({ hasText: batch });
      const cells = row.getByRole('cell');
      assert.equal(await cells.count(), headers.length);
      assert.equal(await cells.nth(0).innerText(), batch);
      assert.equal(await cells.nth(1).innerText(), date);
      assert.ok((await cells.nth(2).innerText()).startsWith(available));
      const table = dialog.getByRole('table').filter({ hasText: batch });
      assert.deepEqual(await table.getByRole('columnheader').allTextContents(), headers);
      const positions = await table.evaluate(el => {
        const left = cells => Array.from(cells, cell => cell.getBoundingClientRect().left);
        return [left(el.tHead.rows[0].cells), left(el.tBodies[0].rows[0].cells)];
      });
      assert.deepEqual(positions[0], positions[1]);
    }
  } else {
    assert.equal(await dialog.getByText('青花椒鸡肉', { exact: true }).count(), 0);
    assert.equal(await dialog.getByText('2026-11-24', { exact: true }).count(), 0);
  }
  await dialog.screenshot({ path: join(process.env.ALLOCATION_QA_OUT || '.', `allocation-${phase}.png`), animations: 'disabled' });
  console.log(`PASS ${phase} depth=smoke; shipment=SHIP-QA-01; existing=FG-001; recommended=FG-002`);
} finally {
  await browser.close();
}
