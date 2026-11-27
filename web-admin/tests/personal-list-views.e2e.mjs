// Run against local Vite with node tests/personal-list-views.e2e.mjs.
import { chromium, expect as playwrightExpect } from '@playwright/test';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';

const base = 'http://127.0.0.1:5276';
const expect = playwrightExpect.configure({ timeout: 45_000 });
const out = resolve(process.env.PRINT_VIEW_EVIDENCE ?? '.playwright-mcp/personal-list-views');
await mkdir(out, { recursive: true });
const browser = await chromium.launch();
let page;
const errors = [];
try {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const writes = [];
  await context.addInitScript(() => {
    const user = Number(sessionStorage.getItem('qa-list-user') ?? 1);
    localStorage.setItem('cretas_user', JSON.stringify({
      id: user, userType: 'factory', username: 'qa-list', factoryUser: {
        factoryId: 'F006', role: 'factory_super_admin', factoryType: 'FACTORY',
      },
    }));
  });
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
    let data = [];
    if (path.endsWith('/permissions/current')) data = { procurement: 'rw', sales: 'rw', warehouse: 'rw' };
    if (path.endsWith('/suppliers')) data = { totalElements: 3, content: [
      { id: 'QA-S1', name: 'QA-A', contactPerson: 'Shared', status: 'ACTIVE', address: 'QA-Address-A' },
      { id: 'QA-S2', name: 'QA-B', contactPerson: 'Shared', status: 'ACTIVE', address: 'QA-Address-B' },
      { id: 'QA-S3', name: 'QA-C', contactPerson: 'Other', status: 'ACTIVE', address: 'QA-Address-C' },
    ] };
    if (path.endsWith('/vehicles')) data = [
      { id: 'QA-V1', plateNumber: 'QA-01', driver: 'QA-Driver A' },
      { id: 'QA-V2', plateNumber: 'QA-02', driver: 'QA-Driver B' },
      { id: 'QA-V3', plateNumber: 'OUT-01', driver: 'QA-Driver C' },
    ];
    await route.fulfill({ json: { success: true, data } });
  });
  page = await context.newPage();
  page.setDefaultTimeout(45_000);
  page.on('pageerror', error => errors.push(error.message));

  async function verify({ path, input, value, column, sort, name, expected, excluded, evidence }) {
    await page.goto(base + path, { waitUntil: 'commit', timeout: 60_000 });
    const keyword = page.getByPlaceholder(input);
    const rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(3);
    await keyword.fill(value);
    await page.getByTestId('list-view-configure').click();
    await page.getByRole('checkbox', { name: column, exact: true }).uncheck();
    await page.getByTestId('list-view-sort').selectOption(sort);
    await page.getByTestId('list-view-name').fill(name);
    await page.getByTestId('list-view-save').click();
    await expect(rows).toHaveCount(2);
    await expect(rows.first()).toContainText(expected);
    await page.reload({ waitUntil: 'commit' });
    await expect(rows).toHaveCount(3);
    await expect(page.getByRole('columnheader', { name: column, exact: true })).toBeVisible();
    await page.getByTestId('list-view-select').selectOption('saved:' + name);
    await expect(keyword).toHaveValue(value);
    await expect(rows).toHaveCount(2);
    await expect(rows.first()).toContainText(expected);
    await expect(rows.filter({ hasText: excluded })).toHaveCount(0);
    await expect(page.getByRole('columnheader', { name: column, exact: true })).toHaveCount(0);
    await page.screenshot({ path: resolve(out, evidence) });
    await page.getByTestId('list-view-select').selectOption('');
    await expect(rows).toHaveCount(3);
    await expect(keyword).toHaveValue('');
    await expect(page.getByRole('columnheader', { name: column, exact: true })).toBeVisible();
  }

  await verify({ path: '/procurement/suppliers', input: '搜索供应商名称/简称/编号/联系人',
    value: 'Shared', column: '地址', sort: 'name-desc', name: 'QA-供应商视图',
    expected: 'QA-B', excluded: 'QA-C', evidence: 'suppliers.png' });
  await verify({ path: '/sales/vehicles', input: '搜索车牌号',
    value: 'QA-', column: '司机', sort: 'plate-desc', name: 'QA-车辆视图',
    expected: 'QA-02', excluded: 'OUT-01', evidence: 'vehicles.png' });
  await page.evaluate(() => sessionStorage.setItem('qa-list-user', '2'));
  await page.reload({ waitUntil: 'commit' });
  await expect(page.getByTestId('list-view-select').locator('option[value="saved:QA-车辆视图"]')).toHaveCount(0);
  expect(writes).toEqual([]);
  expect(errors).toEqual([]);
  console.log('PASS: suppliers and vehicles restore filters, columns and sort after reload; second user is isolated');
} catch (error) {
  if (page) {
    await page.screenshot({ path: resolve(out, 'failure.png'), timeout: 10_000 }).catch(() => {});
    console.error(page.url(), errors);
  }
  throw error;
} finally {
  await browser.close();
}
