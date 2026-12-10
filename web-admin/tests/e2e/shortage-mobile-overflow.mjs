import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from 'playwright';

// Start web-admin with Vite on loopback, then run this file with Node.
// On a Linux CI runner, use xvfb-run -a node tests/e2e/shortage-mobile-overflow.mjs.
const base = new URL(process.env.ADMIN_URL ?? 'http://127.0.0.1:31863');
assert.equal(base.hostname, '127.0.0.1', 'This fixture requires loopback');
const output = process.env.SCREENSHOT_DIR;
if (output) await mkdir(output, { recursive: true });

const order = {
  id: 'local-shortage', sourceType: 'SALES_ORDER', sourceId: 'local-order',
  salesOrderNumber: 'SO-LOCAL-001', stage: 'CANCELLED', ownerRole: 'procurement',
  salesOrderStatus: 'FINANCE_APPROVED', gapLineCount: 1, gapResolvedAt: null,
  lastRefreshedAt: '2026-12-11T08:00:00', lastRefreshReason: 'CREATED', closedAt: '2026-12-11T08:30:00',
};
const detail = {
  case: order,
  lines: [{
    materialTypeId: 'local-pack', materialName: '食品级包装袋 QA-LOCAL-PACK', unitLabel: '个',
    requiredQty: 1234, releasedQty: 1000, inspectingQty: 12, onOrderQty: 20,
    onOrderUnitMismatchLines: 0, gapQty: 234,
  }],
  events: [],
};
const answer = '本地夹具回答：销售订单共 12 单。';

function mockApi({ pathname: path, searchParams }) {
  if (path.endsWith('/shortage-cases')) return searchParams.get('openOnly') === 'false' ? [order] : [];
  if (path.endsWith('/shortage-cases/local-shortage')) return detail;
  if (path.endsWith('/external-production/overview')) return null;
  if (path.endsWith('/notifications/unread-count')) return { count: 120 };
  if (path.endsWith('/reminders/badge')) return { pending: 120 };
  if (path.endsWith('/ai-intents/execute')) return { status: 'SUCCESS', message: answer };
  if (path.endsWith('/permissions/current')) return { production: 'rw', procurement: 'rw', analytics: 'rw' };
  if (path.endsWith('/demo-sandbox/capability')) return { canStart: true, canRecover: true, hasActiveSession: false };
  return [];
}

const browser = await chromium.launch({
  headless: false, channel: process.env.PLAYWRIGHT_CHANNEL, args: ['--lang=zh-CN'],
});
const failures = [];
try {
  for (const width of [375, 1440]) {
    const context = await browser.newContext({
      viewport: { width, height: width === 375 ? 812 : 900 }, locale: 'zh-CN', serviceWorkers: 'block',
    });
    await context.addInitScript(() => {
      const factoryId = location.pathname.startsWith('/production/') ? 'F006' : 'LSMDEMO';
      localStorage.setItem('cretas_user', JSON.stringify({
        id: 101, username: 'qa-local', userType: 'factory',
        factoryUser: { factoryId, factoryType: 'FACTORY', role: 'factory_super_admin' },
      }));
    });
    await context.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== base.origin) return route.abort();
      if (url.pathname.startsWith('/api/') || url.pathname.startsWith('/smartbi-api/')) {
        return route.fulfill({ json: { success: true, data: mockApi(url) } });
      }
      return route.continue();
    });
    const page = await context.newPage();
    page.on('pageerror', error => console.log('Page error:', error.message));
    try {
      for (const surface of ['shortage', 'chat']) {
        try {
          if (surface === 'shortage') {
            await page.goto(new URL('/production/shortage-cases', base).href, { waitUntil: 'domcontentloaded' });
            await page.getByRole('switch').click({ timeout: 45000 });
            await page.getByText(order.salesOrderNumber, { exact: true }).click({ timeout: 45000 });
            const dialog = page.getByRole('dialog', { name: '缺料实例' });
            await dialog.getByText(detail.lines[0].materialName).waitFor();
            await dialog.locator('.el-loading-mask').waitFor({ state: 'hidden' });
            await dialog.evaluate(element => Promise.allSettled(element.getAnimations().map(animation => animation.finished)));
          } else {
            await page.goto(new URL('/smart-bi/analysis?tab=query', base).href, { waitUntil: 'domcontentloaded' });
            const composer = page.getByTestId('aiq-input-area');
            await composer.locator('input').fill('本月订单多少？', { timeout: 45000 });
            await composer.getByRole('button', { name: '发送' }).click();
            await page.getByText(answer, { exact: true }).waitFor();
          }

          await page.evaluate(() => document.fonts.ready);
          await page.locator('.notif-bell .el-badge__content').filter({ hasText: '99+' }).waitFor();
          await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }));

          const layout = await page.evaluate(() => {
            const root = document.documentElement;
            const header = document.querySelector('.app-header');
            const actions = header.querySelector('.header-right');
            const tabs = document.querySelector('.workspace-tabs');
            const badges = [...actions.querySelectorAll('.el-badge__content')].filter(element => element.getClientRects().length);
            const regions = ['.app-layout', '.app-main', '.app-header', '.header-left', '.header-right',
              '.el-breadcrumb', '.workspace-tabs', '.app-content', '[role="dialog"][data-state="open"]',
              '[data-testid="aiq-input-area"]'];
            const overflow = [...document.querySelectorAll('*')].flatMap(element => {
              const { left, right } = element.getBoundingClientRect();
              return right > window.innerWidth ? [{
                element: element.tagName, class: element.getAttribute('class'),
                parent: element.parentElement?.getAttribute('class'), left, right,
              }] : [];
            });
            return {
              viewport: window.innerWidth, client: root.clientWidth, scroll: root.scrollWidth,
              headerRight: Math.round(actions.getBoundingClientRect().right),
              badgeRight: Math.round(Math.max(...badges.map(element => element.getBoundingClientRect().right))),
              headerHeight: header.offsetHeight, tabsTop: Number.parseFloat(getComputedStyle(tabs).top),
              regions: Object.fromEntries(regions.map(selector => {
                const element = document.querySelector(selector);
                const rect = element?.getBoundingClientRect();
                return [selector, rect ? { left: rect.left, right: rect.right, width: rect.width } : null];
              })),
              overflow,
            };
          });
          console.log(surface, width, layout);
          if (output) {
            await writeFile(join(output, `${surface}-${width}.json`), JSON.stringify(layout, null, 2));
            await page.screenshot({ path: join(output, `${surface}-${width}.png`), animations: 'disabled' });
          }

          const checks = [];
          if (layout.viewport !== width || layout.scroll > layout.client || layout.headerRight > layout.client || layout.badgeRight > layout.client) {
            const { overflow, ...widths } = layout;
            checks.push(`document/header overflow: ${JSON.stringify(widths)}`);
          }
          if (layout.tabsTop < layout.headerHeight) checks.push('Sticky tabs overlap the header');
          if (surface === 'shortage') {
            const table = page.getByRole('dialog', { name: '缺料实例' }).getByRole('table').filter({ hasText: detail.lines[0].materialName });
            const columns = await table.evaluate(element => {
              const headers = Array.from(element.querySelectorAll('th'));
              const scrollport = element.parentElement;
              const last = headers.at(-1);
              const firstHeader = Math.round(headers[0].getBoundingClientRect().height);
              const firstAlignment = Math.round(last.getBoundingClientRect().right - scrollport.getBoundingClientRect().right);
              scrollport.scrollLeft = scrollport.scrollWidth;
              return {
                firstHeader, widestHeader: Math.max(...headers.map(th => Math.round(th.getBoundingClientRect().height))),
                firstAlignment, finalAlignment: Math.round(last.getBoundingClientRect().right - scrollport.getBoundingClientRect().right),
                scrollLeft: scrollport.scrollLeft, headings: headers.map(th => th.textContent.trim()),
              };
            });
            console.log('gap table', width, columns);
            if (output && width === 375 && columns.scrollLeft > 0) {
              await page.screenshot({ path: join(output, 'shortage-375-end.png'), fullPage: true, animations: 'disabled' });
            }
            if (columns.widestHeader > 48 || columns.finalAlignment > 1 || (width === 375 && columns.scrollLeft <= 0)) {
              checks.push(`gap table layout: ${JSON.stringify(columns)}`);
            }
          }
          assert.equal(checks.length, 0, checks.join('\n'));
        } catch (error) {
          const failure = `${surface}@${width} (${page.url()}): ${error.message}`;
          console.error(failure);
          failures.push(failure);
        }
      }
    } finally {
      await context.close();
    }
  }
} finally {
  await browser.close();
}
assert.equal(failures.length, 0, failures.join('\n'));
