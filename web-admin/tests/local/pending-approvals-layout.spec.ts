// From web-admin: npx playwright test -c tests/local pending-approvals-layout --headed
import { test, expect } from '@playwright/test';
import { resolve } from 'node:path';
import { build, normalizePath } from 'vite';
import vue from '@vitejs/plugin-vue';

const long = '财务总监审批（含跨部门会签、部门负责人逐级审核和采购预算超限复核）';
const short = '管理员审批';
const content = [long, short].map((currentNodeLabel, i) => ({
  instanceId: String(i), currentNodeLabel, businessSummary: '采购单 ' + i,
  initiatedByUsername: '张三', initiatedAt: null,
}));

// Compile the actual SFC and Element Plus styles without starting an API or dev server.
async function widgetBundle() {
  const modules: Record<string, string> = {
    'local-entry': `
      import { createApp } from 'vue'
      import ElementPlus from 'element-plus'
      import 'element-plus/dist/index.css'
      import Widget from './src/components/dashboard/PendingApprovalsWidget.vue'
      createApp(Widget).use(ElementPlus).mount('#app')
    `,
    '@/store/modules/auth': "export const useAuthStore = () => ({ factoryId: 'LIUSHANMEN', isPlatform: false })",
    '@/api/request': `export const get = async () => ({ success: true, data: { content: ${JSON.stringify(content)} } })`,
    'vue-router': 'export const useRouter = () => ({})',
    '@/i18n-pilot/useT': 'export const useT = () => ({ t: key => key })',
  };
  const ids = new Map(Object.keys(modules).map(key => [normalizePath(resolve(key)), modules[key]]));
  const result = await build({
    configFile: false, envFile: false, logLevel: 'error',
    define: { 'process.env.NODE_ENV': JSON.stringify('production') },
    plugins: [vue(), {
      name: 'pending-fixture',
      enforce: 'pre',
      resolveId(id) {
        const path = normalizePath(resolve(id));
        return ids.has(path) ? path : null;
      },
      load(id) { return ids.get(id); },
    }],
    resolve: { alias: [{ find: '@/utils', replacement: resolve('src/utils') }] },
    build: {
      write: false, minify: false,
      lib: { entry: 'local-entry', formats: ['iife'], name: 'PendingFixture' },
    },
  });
  const bundle = Array.isArray(result) ? result[0] : result;
  if (!bundle || !('output' in bundle)) throw new Error('Missing widget bundle');
  return bundle.output;
}

test('B390 长审批节点省略且不遮挡发起人', async ({ page }, testInfo) => {
  test.setTimeout(120_000);
  page.on('pageerror', error => { throw error; });
  const files = await widgetBundle();
  for (const width of [1440, 375]) {
    await page.setViewportSize({ width, height: 800 });
    await page.goto('about:blank');
    await page.setContent('<div id="app"></div>');
    for (const file of files) {
      if (file.type === 'asset' && file.fileName.endsWith('.css'))
        await page.addStyleTag({ content: String(file.source) });
    }
    for (const file of files) {
      if (file.type === 'chunk') await page.addScriptTag({ content: file.code });
    }
    const tags = page.getByTestId('approval-node-label');
    await expect(tags).toHaveText([long, short]);
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    if (width === 375) {
      const scroller = page.locator('.el-table__body-wrapper .el-scrollbar__wrap');
      await scroller.evaluate(el => {
        const node = el.querySelector('[data-testid="approval-node-label"]')!;
        // Leave room for the initiator and the sticky action column.
        el.scrollLeft += node.closest('td')!.getBoundingClientRect().right - el.getBoundingClientRect().right + 170;
      });
    }
    // Finish Element Plus entrance transitions before reading transformed rectangles.
    await page.screenshot({ animations: 'disabled', path: testInfo.outputPath('widget-' + width + '.png') });
    for (const [index, label] of [long, short].entries()) {
      const tag = tags.nth(index);
      await expect(tag).toBeVisible();
      await expect(tag).toHaveAttribute('title', label);
      const bounds = await tag.evaluate(el => {
        const cell = el.closest('td')!;
        const next = cell.nextElementSibling!;
        const text = el.querySelector('.el-tag__content')!;
        const range = document.createRange();
        range.selectNodeContents(next.querySelector('.cell')!);
        const name = range.getBoundingClientRect();
        const box = el.getBoundingClientRect();
        return {
          right: box.right, boundary: next.getBoundingClientRect().left,
          renderedWidth: box.width, layoutWidth: el.clientWidth,
          textWidth: text.clientWidth, fullWidth: text.scrollWidth,
          name: range.toString().trim(), nameWidth: name.width,
          visible: next.contains(document.elementFromPoint(name.left + name.width / 2, name.top + name.height / 2)),
          overflow: getComputedStyle(text).textOverflow,
          clipping: getComputedStyle(text).overflowX,
        };
      });
      console.log(width, label, bounds);
      expect(bounds.right).toBeLessThanOrEqual(bounds.boundary);
      expect(bounds.renderedWidth).toBeGreaterThanOrEqual(bounds.layoutWidth - 1);
      expect(bounds.name).toBe('张三');
      expect(bounds.nameWidth).toBeGreaterThan(0);
      expect(bounds.visible).toBe(true);
      expect(bounds.textWidth).toBeGreaterThan(0);
      if (label === long) {
        expect(bounds.fullWidth).toBeGreaterThan(bounds.textWidth);
        expect(bounds.overflow).toBe('ellipsis');
        expect(bounds.clipping).toBe('hidden');
      } else {
        expect(bounds.fullWidth).toBe(bounds.textWidth);
      }
    }
  }
});
