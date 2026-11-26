/**
 * B484-RETEST-WEB 接线守卫: 页面是否真的接上了通用 resize 机制、销售空状态措辞是否和上方一致。
 * 行为本身有各自的单测 (useChartAutoResize / factoryTrendSeries / factoryChartPolish)。
 */
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const read = (rel: string) => readFileSync(resolve(__dirname, rel), 'utf-8');
const hub = read('../BusinessAnalysisHub.vue');
const sales = read('../SalesAnalysis.vue');
const zh = JSON.parse(read('../../../locales/zh-CN/common.json')) as Record<string, string>;

describe('经营分析 Hub: 隐藏 tab 里的图显示后自动 resize', () => {
  it('Hub 根容器接了 useChartAutoResize', () => {
    expect(hub).toContain("import { useChartAutoResize } from '@/composables/useChartAutoResize'");
    expect(hub).toContain('useChartAutoResize(hubRoot)');
    expect(hub).toContain('<div ref="hubRoot" class="business-analysis-hub">');
  });
});

describe('销售 tab 空状态', () => {
  it('两处空状态都带与上方「所选期间没有销售数据」一致的说明，不再默认「请先上传Excel文件」', () => {
    const blocks = sales.match(/<SmartBIEmptyState[\s\S]*?\/>/g) ?? [];
    const noData = blocks.filter(b => b.includes('type="no-data"'));
    expect(noData).toHaveLength(2);
    for (const b of noData) {
      expect(b).toContain('common.dashboard.analysis.sales.emptyTitle');
      expect(b).toContain('common.dashboard.analysis.sales.emptyNoDataDesc');
    }
    const text = zh['common.dashboard.analysis.sales.emptyNoDataDesc'];
    expect(text).toContain('业务系统');
    expect(text).toContain('已上传');
    expect(text).not.toContain('请先上传');
  });
});
