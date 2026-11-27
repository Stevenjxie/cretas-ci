// Run against local Vite with node tests/print-documents.e2e.mjs.
import { chromium, expect as playwrightExpect } from '@playwright/test';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';

const expect = playwrightExpect.configure({ timeout: 45_000 });
const base = 'http://127.0.0.1:5276';
const out = resolve(process.env.PRINT_VIEW_EVIDENCE ?? '.playwright-mcp/print-documents');
await mkdir(out, { recursive: true });
const browser = await chromium.launch();
let page;
const errors = [];
try {
  const context = await browser.newContext({ viewport: { width: 1440, height: 950 } });
  const writes = [];
  const reads = [];
  await context.addInitScript(() => {
    localStorage.setItem('cretas_user', JSON.stringify({
      id: 1, userType: 'factory', username: 'qa-print', factoryUser: {
        factoryId: 'F006', factoryName: 'QA-工厂抬头', role: 'factory_super_admin', factoryType: 'FACTORY',
      },
    }));
  });
  const delivery = {
    id: 'QA-delivery', deliveryNumber: 'QA-DEL-01', customerName: 'QA-Customer',
    status: 'SHIPPED', recordRole: 'SHIPMENT', deliveryDate: '2026-11-25',
    items: [{ id: 1, productName: 'QA-Product <script>', deliveredQuantity: 0, unit: '箱' }],
  };
  const receipt = {
    id: 'QA-receipt', receiveNumber: 'QA-RCV-01', receiveDate: '2026-11-25',
    supplierName: 'QA-Supplier', status: 'CONFIRMED',
    items: [{ materialName: 'QA-Material', receivedQuantity: 9, unit: 'kg' }],
  };
  await context.route('**/*', async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== base) return route.abort();
    if (!url.pathname.startsWith('/api/')) return route.continue();
    if (request.method() === 'POST' && url.pathname === '/api/mobile/F006/activity-events') {
      return route.fulfill({ json: { success: true, data: null } });
    }
    if (request.method() !== 'GET') {
      writes.push(url.pathname);
      return route.abort();
    }
    const path = url.pathname;
    reads.push(path);
    let data = [];
    if (path.endsWith('/permissions/current')) data = { procurement: 'rw', sales: 'rw', warehouse: 'rw' };
    if (path.endsWith('/sales/deliveries') || path.endsWith('/warehouse/deliveries/history')) {
      data = { content: [delivery, { ...delivery, id: 'QA-draft', status: 'DRAFT' },
        { ...delivery, id: 'QA-master', recordRole: 'MASTER' }], totalElements: 3 };
    }
    if (path.endsWith('/material-batches')) {
      data = { content: [
        { id: 'QA-material', batchNumber: 'QA-BATCH', sourceDocId: receipt.id, sourceDocNumber: receipt.receiveNumber,
          sourceDocType: 'PURCHASE_RECEIVE', currentQuantity: 2, unit: 'kg' },
        { id: 'QA-manual', batchNumber: 'QA-MANUAL', currentQuantity: 3, unit: 'kg' },
      ], totalElements: 2 };
    }
    if (path.endsWith('/receipts/QA-receipt')) data = receipt;
    if (path.endsWith('/pending') || path.endsWith('/shipments')) data = { content: [], totalElements: 0 };
    await route.fulfill({ json: { success: true, data } });
  });
  page = await context.newPage();
  page.setDefaultTimeout(45_000);
  page.on('pageerror', error => errors.push(error.message));

  async function verifyPreview(title, number, item, quantity, filename) {
    await expect(page.getByTestId('document-print-open')).toHaveCount(1);
    await page.getByTestId('document-print-open').click();
    const preview = page.frameLocator('iframe[title="' + title + '"]');
    await expect(preview.locator('body')).toHaveAttribute('data-paper', 'a4');
    await expect(preview.getByText('QA-工厂抬头')).toBeVisible();
    await expect(preview.getByRole('heading', { name: title })).toBeVisible();
    await expect(preview.getByRole('columnheader', { name: title === '入库单' ? '实收数量' : '实发数量' })).toBeVisible();
    await expect(preview.getByText(number, { exact: false })).toBeVisible();
    await expect(preview.getByRole('cell', { name: item, exact: true })).toBeVisible();
    await expect(preview.getByRole('cell', { name: quantity, exact: true })).toBeVisible();
    await expect(preview.locator('script')).toHaveCount(0);
    expect(await preview.locator('style').textContent()).toContain('size: A4');
    await page.getByText('热敏 80 mm', { exact: true }).click();
    await expect(preview.locator('body')).toHaveAttribute('data-paper', 'thermal');
    expect(await preview.locator('style').textContent()).toContain('size: 80mm 200mm');
    const frame = await page.locator('iframe[title="' + title + '"]').elementHandle();
    const content = await frame.contentFrame();
    await content.evaluate(() => { window.print = () => { document.body.dataset.printed = 'yes'; }; });
    await page.getByTestId('document-print-confirm').click();
    await expect(preview.locator('body')).toHaveAttribute('data-printed', 'yes');
    await page.screenshot({ path: resolve(out, filename) });
  }

  await page.goto(base + '/sales/shipments', { waitUntil: 'commit', timeout: 60_000 });
  await verifyPreview('发货单', delivery.deliveryNumber, 'QA-Product <script>', '0', 'delivery.png');
  await page.goto(base + '/warehouse/shipments', { waitUntil: 'commit', timeout: 60_000 });
  await page.getByText('已完成发货', { exact: true }).click();
  await verifyPreview('出库单', delivery.deliveryNumber, 'QA-Product <script>', '0', 'outbound.png');
  await page.goto(base + '/warehouse/materials?view=batches', { waitUntil: 'commit', timeout: 60_000 });
  await page.getByText('按收货单分组', { exact: true }).click();
  await verifyPreview('入库单', receipt.receiveNumber, 'QA-Material', '9', 'inbound.png');

  expect(reads).toEqual(expect.arrayContaining([
    '/api/mobile/F006/sales/deliveries',
    '/api/mobile/F006/warehouse/deliveries/history',
    '/api/mobile/F006/warehouse/receiving/receipts/QA-receipt',
  ]));
  expect(errors).toEqual([]);
  expect(writes).toEqual([]);
  console.log('PASS: delivery, outbound, inbound; A4 and thermal; print invocation and zero API mutations');
} catch (error) {
  if (page) {
    await page.screenshot({ path: resolve(out, 'failure.png'), timeout: 10_000 }).catch(() => {});
    console.error(page.url(), errors);
  }
  throw error;
} finally {
  await browser.close();
}
