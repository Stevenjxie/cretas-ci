/**
 * 财务 PBI 看板子页签整块空白: 内容被包在一个不带指令的裸 <template> 里,
 * Vue 3 把它当原生 <template> 元素, 浏览器不渲染其内容 (#1479 引入)。
 * 也不再有手敲「上传记录编号」的输入框, 旧书签 ?upload_id= 不会自动加载某个上传文件。
 */
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import { i18n } from '@/i18n';
import FinancialDashboardPBI from '@/views/smart-bi/FinancialDashboardPBI.vue';

const h = vi.hoisted(() => ({
  canViewPrice: true,
  analyzeChart: vi.fn().mockResolvedValue({ success: true, analysis: '' }),
  get: vi.fn(), batchGenerate: vi.fn(), exportPDF: vi.fn(), exportPPT: vi.fn(), exportExcel: vi.fn(), render: vi.fn(),
}));
vi.mock('@/api/request', async original => ({ ...(await original<typeof import('@/api/request')>()), get: h.get }));
vi.mock('@/api/smartbi/financial-dashboard', async original => ({
  ...(await original<typeof import('@/api/smartbi/financial-dashboard')>()),
  batchGenerate: h.batchGenerate,
  analyzeChart: h.analyzeChart,
  exportPDF: h.exportPDF,
  exportPPT: h.exportPPT,
  exportExcel: h.exportExcel,
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'FACTORY' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: h.canViewPrice, canWrite: () => false }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { upload_id: '7' } }), useRouter: () => ({}) }));
vi.mock('@/utils/echarts', () => ({
  default: {
    init: () => {
      const setOption = vi.fn();
      return {
        setOption, dispose: vi.fn(), resize: vi.fn(), on: vi.fn(),
        getDataURL: () => {
          h.render(setOption.mock.lastCall?.[0]);
          return 'image-706';
        },
      };
    },
    getInstanceByDom: () => undefined,
  },
}));

describe('FinancialDashboardPBI', () => {
  it('toolbar is real DOM (not inside a native template), no upload-id box, old ?upload_id is ignored', async () => {
    h.get.mockResolvedValue({ success: true, data: [] });
    const view = mount(FinancialDashboardPBI, { global: { plugins: [ElementPlus] } });
    await flushPromises();
    const trigger = view.get('[data-testid="period-trigger"]');
    expect(trigger.element.closest('template')).toBeNull();
    expect(view.find('input[placeholder="上传记录编号"]').exists()).toBe(false);
    expect(view.find('[data-testid="data-source-tag"]').exists()).toBe(false);
    expect(h.batchGenerate).not.toHaveBeenCalled();
    expect(view.text()).not.toContain('请选择数据源');
  });

  it('loads sources without auto-selection and keeps the selected upload when Generate is clicked', async ({ onTestFinished }) => {
    vi.stubGlobal('IntersectionObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    });
    onTestFinished(() => {
      vi.unstubAllGlobals();
      localStorage.removeItem('cretas_user');
      for (const id of [705, 706]) localStorage.removeItem(`financial-dashboard-annotations:F006:${id}`);
    });
    localStorage.setItem('cretas_user', JSON.stringify({ factoryId: 'F006' }));
    h.get.mockResolvedValue({ success: true, data: [{
      id: 705, fileName: '财务报表.xlsx', originalFileName: '财务报表.xlsx', sheetName: '利润表',
      tableType: 'FINANCE', rowCount: 12, columnCount: 4, status: 'COMPLETED', createdAt: '2026-12-18T00:00:00Z',
    }, { id: 706, fileName: '另一份.xlsx', originalFileName: '另一份.xlsx', sheetName: '余额表' }] });
    const view = mount(FinancialDashboardPBI, { global: { plugins: [ElementPlus] } });
    await flushPromises();
    const sourceSelect = view.get('[data-testid="financial-upload-select"]');
    const label = i18n.global.t('common.ask.sourceSelect');
    expect(sourceSelect.text()).toContain(label);
    expect(sourceSelect.get('[role="combobox"]').attributes('aria-label')).toBe(label);
    await sourceSelect.trigger('click');
    await flushPromises();
    expect(document.body.textContent).toContain('财务报表.xlsx · 利润表');
    expect(h.batchGenerate).not.toHaveBeenCalled();
    const option = Array.from(document.querySelectorAll<HTMLElement>('[role="option"]'))
      .find(item => item.textContent?.includes('财务报表.xlsx · 利润表'));
    expect(option).toBeDefined();
    option!.click();
    await flushPromises();
    expect(sourceSelect.text()).toContain('财务报表.xlsx · 利润表');
    const result = {
      success: true, charts: [], availableDimensions: [{ name: '区域', values: ['华东', '华北'] }],
      period: { year: 2026, period_type: 'all', start_month: 1, end_month: 12, label: '全部历史' },
    };
    h.batchGenerate.mockResolvedValue(result);
    const generate = view.findAll('button').find(button => button.text() === '生成看板');
    expect(generate).toBeDefined();
    await generate!.trigger('click');
    await flushPromises();
    expect(h.batchGenerate).toHaveBeenCalledTimes(1);
    expect(h.batchGenerate.mock.calls[0][0].upload_id).toBe(705);
    expect(h.batchGenerate.mock.calls[0][0]).not.toHaveProperty('raw_data');
    expect(sourceSelect.text()).toContain('财务报表.xlsx · 利润表');
    onTestFinished(() => view.unmount());
    await view.get('.slicer-group .el-check-tag').trigger('click');
    await flushPromises();
    expect(h.batchGenerate.mock.lastCall![0].filters).toEqual({ 区域: ['华东'] });

    const command = async (label: string, value: string) => {
      const menu = view.findAllComponents({ name: 'ElDropdown' }).find(item => item.text().includes(label));
      expect(menu).toBeDefined();
      menu!.vm.$emit('command', value);
      await flushPromises();
    };
    h.batchGenerate.mockResolvedValueOnce({ success: false });
    await command('更多', 'demo');
    expect(h.batchGenerate.mock.lastCall![0]).toHaveProperty('raw_data');
    expect.soft(h.batchGenerate.mock.lastCall![0]).not.toHaveProperty('filters');
    expect.soft(view.find('.data-source-tag').exists()).toBe(false);
    await generate!.trigger('click');
    await flushPromises();
    expect.soft(h.batchGenerate.mock.lastCall![0].upload_id).toBe(705);
    expect.soft(h.batchGenerate.mock.lastCall![0].filters).toEqual({ 区域: ['华东'] });

    const dashboard = (view.vm.$ as unknown as { setupState: {
      openAnnotationDialog: (chart: string, x: number, y: number) => void;
      annotationForm: { text: string };
      confirmAnnotation: () => void;
    } }).setupState;
    const annotate = (text: string) => {
      dashboard.openAnnotationDialog('revenue', 20, 30);
      dashboard.annotationForm.text = text;
      dashboard.confirmAnnotation();
    };
    annotate('only-705');
    await sourceSelect.trigger('click');
    await flushPromises();
    const second = Array.from(document.querySelectorAll<HTMLElement>('[role="option"]'))
      .find(item => item.textContent?.includes('另一份.xlsx'));
    expect(second).toBeDefined();
    second!.click();
    await flushPromises();
    h.batchGenerate.mockRejectedValueOnce(new Error('offline'));
    const uploadHeadline = { text: '上传摘要', tone: 'neutral' };
    h.batchGenerate.mockResolvedValueOnce({
      ...result, headline: uploadHeadline,
      charts: [{ chartType: 'revenue', title: '收入', success: true, echartsOption: { series: [] } }],
    });
    for (let attempt = 0; attempt < 2; attempt++) {
      await generate!.trigger('click');
      await flushPromises();
      expect(h.batchGenerate.mock.lastCall![0].upload_id).toBe(706);
      expect.soft(h.batchGenerate.mock.lastCall![0]).not.toHaveProperty('filters');
    }
    annotate('only-706');
    h.exportPDF.mockResolvedValueOnce(null);
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      await command('导出报告', 'pdf');
      await vi.advanceTimersByTimeAsync(1500);
      expect(h.exportPDF).toHaveBeenCalledWith(expect.objectContaining({ upload_id: 706 }));
      const graphics = h.render.mock.lastCall![0].graphic;
      expect(graphics.map((item: { style: { text?: string } }) => item.style.text).filter(Boolean))
        .toEqual(['only-706']);

      // Resolve the source switch between chart capture and PDF submission.
      let finishDemo!: () => void;
      h.batchGenerate.mockReturnValueOnce(new Promise(resolve => {
        finishDemo = () => resolve({ ...result, headline: { text: '演示摘要', tone: 'neutral' } });
      }));
      await command('更多', 'demo');
      h.exportPDF.mockResolvedValueOnce(null);
      await command('导出报告', 'pdf');
      await vi.advanceTimersByTimeAsync(300);
      expect(h.exportPDF).toHaveBeenCalledTimes(1);
      finishDemo();
      await flushPromises();
      expect(view.text()).toContain('演示摘要');
      await vi.advanceTimersByTimeAsync(1200);
      expect(h.exportPDF).toHaveBeenNthCalledWith(2, expect.objectContaining({
        upload_id: 706, headline: uploadHeadline, chart_images: { revenue: 'image-706' },
      }));
    } finally {
      vi.useRealTimers();
    }
  });

  it('exports the last successful period after cancel, while pending, after failure and after replacement', async ({ onTestFinished }) => {
    h.get.mockResolvedValue({ success: true, data: [] });
    const view = mount(FinancialDashboardPBI, { global: {
      plugins: [ElementPlus],
      stubs: { ElPopover: { template: '<div><slot name="reference"/><slot/></div>' }, PeriodSelector: true },
    } });
    const downloads: string[] = [];
    vi.stubGlobal('IntersectionObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    });
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloads.push(this.download);
    });
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() { return 'blob:test'; }
      static revokeObjectURL() {}
    });
    onTestFinished(() => {
      view.unmount();
      click.mockRestore();
      vi.unstubAllGlobals();
      vi.useRealTimers();
    });
    await flushPromises();
    const old = { year: 2024, period_type: 'year', start_month: 1, end_month: 12 };
    const next = { year: 2025, period_type: 'month_range', start_month: 7, end_month: 9 };
    const response = (period: typeof old) => ({
      success: true, period: { ...period, label: String(period.year) },
      charts: [{ chartType: 'revenue', title: '收入', success: true, echartsOption: { series: [] } }],
    });
    const selector = view.getComponent({ name: 'PeriodSelector' });
    selector.vm.$emit('update:modelValue', { type: 'year', year: 2024, value: '2024', allHistory: false });
    await view.get('[data-testid="period-apply"]').trigger('click');
    h.batchGenerate.mockResolvedValueOnce(response(old));
    view.findAllComponents({ name: 'ElDropdown' }).find(menu => menu.text().includes('更多'))!.vm.$emit('command', 'demo');
    await flushPromises();
    expect(h.batchGenerate.mock.lastCall![0]).toMatchObject(old);
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const checkExports = async (period: typeof old) => {
      for (const [format, api, filename] of [
        ['pdf', h.exportPDF, `财务分析报告_${period.year}.pdf`],
        ['ppt', h.exportPPT, `财务分析看板_${period.year}.pptx`],
        ['excel', h.exportExcel, `财务分析数据_${period.year}.xlsx`],
      ] as const) {
        api.mockResolvedValueOnce(new Blob());
        view.findAllComponents({ name: 'ElDropdown' }).find(menu => menu.text().includes('导出报告'))!.vm.$emit('command', format);
        await vi.advanceTimersByTimeAsync(1500);
        expect.soft(api.mock.lastCall![0]).toMatchObject(period);
        expect.soft(downloads.shift()).toBe(filename);
      }
    };
    await view.get('[data-testid="period-trigger"]').trigger('click');
    const chooseQuarter = () => selector.vm.$emit('update:modelValue', {
      type: 'quarter', year: 2025, value: '2025-Q3', allHistory: false,
    });
    chooseQuarter();
    await view.get('.period-popover__footer button').trigger('click');
    await checkExports(old);
    let fail!: () => void;
    h.batchGenerate.mockReturnValueOnce(new Promise(resolve => {
      fail = () => resolve({ success: false });
    }));
    await view.get('[data-testid="period-trigger"]').trigger('click');
    await view.get('[data-testid="period-apply"]').trigger('click');
    expect(h.batchGenerate.mock.lastCall![0]).toMatchObject(next);
    await checkExports(old);
    fail();
    await flushPromises();
    await checkExports(old);
    h.batchGenerate.mockResolvedValueOnce(response(next));
    await view.get('[data-testid="period-trigger"]').trigger('click');
    chooseQuarter();
    await view.get('[data-testid="period-apply"]').trigger('click');
    await flushPromises();
    expect(h.batchGenerate.mock.lastCall![0]).toMatchObject(next);
    await checkExports(next);

    // Restricted quantity dashboards omit period. A later draft must not change exports.
    h.batchGenerate.mockResolvedValueOnce({
      success: true, amountsHidden: true, headline: null, findings: null,
      charts: [{ chartType: 'upload_quantities', success: true, amountsHidden: true,
        title: '数量', kpis: [], echartsOption: { series: [] } }],
    });
    selector.vm.$emit('update:modelValue', { type: 'year', year: 2024, value: '2024', allHistory: false });
    await view.get('[data-testid="period-apply"]').trigger('click');
    await flushPromises();
    expect(h.batchGenerate.mock.lastCall![0]).toMatchObject(old);
    chooseQuarter();
    await checkExports(old);
  });

  it('shows only upload quantities in the switcher and grid without price access', async ({ onTestFinished }) => {
    h.canViewPrice = false;
    h.analyzeChart.mockClear();
    localStorage.setItem('cretas_user', JSON.stringify({ factoryId: 'F006' }));
    vi.stubGlobal('IntersectionObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    });
    onTestFinished(() => {
      h.canViewPrice = true;
      localStorage.removeItem('cretas_user');
      vi.unstubAllGlobals();
    });
    h.get.mockResolvedValue({ success: true, data: [{ id: 705, fileName: '数量表.xlsx', originalFileName: '数量表.xlsx',
      sheetName: '数量明细', tableType: 'FINANCE', status: 'COMPLETED' }] });
    h.batchGenerate.mockResolvedValueOnce({
      success: true, amountsHidden: true, headline: null, findings: null,
      charts: [{ chartType: 'upload_quantities', success: true, amountsHidden: true,
        title: '上传表明细（金额按权限不显示）', kpis: [], analysisContext: '',
        echartsOption: { series: [{ type: 'bar', name: '数量', data: [12] }] } }],
    });
    const view = mount(FinancialDashboardPBI, { global: { plugins: [ElementPlus] } });
    onTestFinished(() => view.unmount());
    await flushPromises();
    await view.get('[data-testid="financial-upload-select"]').trigger('click');
    await flushPromises();
    Array.from(document.querySelectorAll<HTMLElement>('[role="option"]'))
      .find(item => item.textContent?.includes('数量表.xlsx'))!.click();
    await flushPromises();
    await view.findAll('button').find(button => button.text() === '生成看板')!.trigger('click');
    await flushPromises();
    expect(h.batchGenerate.mock.lastCall![0].upload_id).toBe(705);
    expect(view.findAll('.chart-switcher__group button').map(tab => tab.text())).toEqual(['上传数量']);
    expect(view.get('.chart-switcher__group button').attributes('aria-pressed')).toBe('true');
    expect(view.get('.generic-chart-canvas').attributes('aria-label')).toBe('上传数量图表');
    const originalLocale = i18n.global.locale.value;
    try {
      for (const [locale, label, chartLabel] of [
        ['en-US', 'Uploaded quantities', 'Uploaded quantities chart'],
        ['it-IT', 'Quantità caricate', 'Grafico delle quantità caricate'],
      ] as const) {
        i18n.global.locale.value = locale;
        await flushPromises();
        expect(view.findAll('.chart-switcher__group button').map(tab => tab.text())).toEqual([label]);
        expect(view.get('.generic-chart-canvas').attributes('aria-label')).toBe(chartLabel);
        expect(view.find('.analysis-card-tab').exists()).toBe(false);
      }
    } finally {
      i18n.global.locale.value = originalLocale;
      await flushPromises();
    }
    expect(view.find('[data-testid="chart-switcher-missing"]').exists()).toBe(false);
    expect(h.analyzeChart).not.toHaveBeenCalled();
    expect(view.find('.analysis-card-tab').exists()).toBe(false);
    expect(view.get('.tab-chart-card').text()).not.toContain('AI分析');
    view.findAllComponents({ name: 'ElDropdown' }).find(menu => menu.text().includes('更多'))!.vm.$emit('command', 'view:grid');
    await flushPromises();
    expect(view.findAll('[data-chart-type]').map(card => card.attributes('data-chart-type'))).toEqual(['upload_quantities']);
    expect(view.get('[data-chart-type="upload_quantities"]').text()).not.toContain('AI分析');
  });
});
