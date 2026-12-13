/**
 * BI-POLISH-1211: B289 趋势句指标名 / B319 意大利语撇号与工作区文案 / B109 375 宽推荐问句换行。
 * 样式与 SFC 在 jsdom 里不被计算, 所以样式判据读源文本, 每条都配阴性对照 (硬约束 9)。
 */
import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { chartFactRequest, type ChartWithMeta, type UserPermissions } from '@/views/smart-bi/components/chartInsight';

const SRC = resolve(__dirname, '../../..');
const read = (rel: string) => readFileSync(resolve(SRC, rel), 'utf8');
const locale = (code: string, file: string) => JSON.parse(read(`locales/${code}/${file}.json`)) as Record<string, string>;
const finance: UserPermissions = { canViewFinance: true };

describe('B289 经营驾驶舱销售趋势图的图下分析带指标名和单位', () => {
  it('Dashboard 的趋势图 meta 带 metricName, 发给服务的 series_metric 是「销售额（元）」不是占位', () => {
    const dashboard = read('views/smart-bi/Dashboard.vue');
    const trend = dashboard.slice(dashboard.indexOf('const trendSource'), dashboard.indexOf('const categorySource'));
    expect(trend).toContain("metricName: t('smartbi.dashboard.chart.salesAmount')");

    const zh = locale('zh-CN', 'smartbi')['smartbi.dashboard.chart.salesAmount'];
    expect(zh).toBe('销售额');
    const chart: ChartWithMeta = {
      chartType: 'LINE',
      meta: { xDim: 'time', yMetric: 'revenue', aggregation: 'sum', domain: 'restaurant', unit: '元', metricName: zh },
      config: { xAxis: { data: ['2026-08-09', '2026-08-11'] }, series: [{ type: 'line', data: [1702.6, 1422.46] }] },
    };
    expect(chartFactRequest(chart, finance, 'F006')?.series_metric).toBe('销售额（元）');
    // 阴性对照: 没有 metricName 就不带 series_metric (服务端才会落回「指标」), 证明上面的值来自 metricName
    const bare = { ...chart, meta: { ...chart.meta!, metricName: undefined } };
    expect(chartFactRequest(bare, finance, 'F006')?.series_metric).toBeUndefined();
  });

  it('三种语言都有销售额名称', () => {
    for (const code of ['zh-CN', 'en-US', 'it-IT']) {
      expect(locale(code, 'smartbi')['smartbi.dashboard.chart.salesAmount']).toBeTruthy();
    }
  });
});

describe('B319 意大利语撇号 / 工作区文案', () => {
  it('非中文界面的字体栈把拉丁字体放在微软雅黑之前, 中文界面不变', () => {
    const css = read('style.css');
    const rule = css.match(/:root:not\(:lang\(zh\)\)\s*\{[^}]*--cs-font-family:\s*([^;]+);/);
    expect(rule, '缺少非中文字体栈覆盖').not.toBeNull();
    const stack = rule![1];
    expect(stack.indexOf('"Segoe UI"')).toBeGreaterThanOrEqual(0);
    expect(stack.indexOf('"Segoe UI"')).toBeLessThan(stack.indexOf('"Microsoft YaHei"'));
    // 阴性对照: 中文默认栈 (tokens.css) 仍以雅黑开头, 覆盖只作用在非中文
    expect(read('styles/tokens.css')).toContain('--cs-font-family:"Microsoft YaHei"');
  });

  it('意大利语词条本身没有撇号后多余的空格', () => {
    const doubled = Object.entries({ ...locale('it-IT', 'common'), ...locale('it-IT', 'smartbi') })
      .filter(([, text]) => typeof text === 'string' && /[’'] {2,}\S/.test(text));
    expect(doubled).toEqual([]);
  });

  it('「工作区」文案不再写死中文: 侧栏用词条, en/it 有对应词条', () => {
    const sidebar = read('components/layout/AppSidebar.vue');
    expect(sidebar).not.toMatch(/当前工作区|平台工作区|'工厂'|'餐饮'|'物流'|'企业'/);
    expect(sidebar).toContain("t('common.nav.workspaceSub'");
    const keys = ['workspaceSub', 'workspaceType.FACTORY', 'workspaceType.RESTAURANT', 'workspaceType.LOGISTICS',
      'workspaceType.ENTERPRISE', 'platformWorkspace', 'currentWorkspace'].map(key => `common.nav.${key}`);
    const zh = locale('zh-CN', 'common');
    for (const code of ['en-US', 'it-IT']) {
      const messages = locale(code, 'common');
      for (const key of keys) {
        expect(messages[key], `${code} ${key}`).toBeTruthy();
        expect(/[一-鿿]/.test(messages[key]), `${code} ${key} 不应含中文`).toBe(false);
      }
    }
    expect(zh['common.nav.workspaceSub']).toBe('{type} · 当前工作区');
  });
});

describe('B109 375 宽推荐问句换行, 不横向滚动', () => {
  it('手机六个推荐问排成三列两行，长标题可折行，平板不套用三列', () => {
    const vue = read('views/smart-bi/AIQuery.vue');
    const phone = vue.slice(vue.indexOf('@media (max-width: 540px)'), vue.indexOf('@media (prefers-reduced-motion'));
    const columns = 'grid-template-columns: repeat(3, minmax(0, 1fr))';
    expect(phone).toMatch(/\.questions-list, \.recommend-chips\s*\{\s*display: grid;/);
    expect(phone).toContain(columns);
    expect(phone).toContain('overflow-wrap: anywhere');
    expect(vue.slice(0, vue.indexOf('@media (max-width: 540px)'))).not.toContain(columns);
  });

  it('768 以下的 .questions-list / .recommend-chips 换行且不再 overflow-x: auto', () => {
    const vue = read('views/smart-bi/AIQuery.vue');
    const at768 = vue.indexOf('@media (max-width: 768px)');
    const at540 = vue.indexOf('@media (max-width: 540px)');
    expect(at768).toBeGreaterThan(0);
    expect(at540).toBeGreaterThan(at768);
    const block = vue.slice(vue.indexOf('.quick-questions, .recommend-area {', at768), at540);
    const list = block.slice(block.indexOf('.questions-list, .recommend-chips'), block.indexOf(':deep(.el-button)'));
    expect(list).toContain('flex-wrap: wrap;');
    expect(list).not.toContain('nowrap');
    expect(list).not.toContain('overflow-x: auto');
    const button = block.slice(block.indexOf(':deep(.el-button)'));
    expect(button).toContain('max-width: 100%;');
    expect(button).toContain('white-space: normal;');
    // 阴性对照: 同文件里没动的「相关追问」条仍是横滑 nowrap, 说明上面截到的是被改的那一段
    const followups = vue.slice(vue.indexOf('.message-related-followups {', at540));
    expect(followups.slice(0, 120)).toContain('flex-wrap: nowrap;');
  });
});
