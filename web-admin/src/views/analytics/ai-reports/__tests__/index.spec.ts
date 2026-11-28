import { describe, expect, it, vi, beforeEach } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';

const route = { params: {} as Record<string, string> };
const router = { push: vi.fn(), replace: vi.fn() };
const auth = { factoryId: 'F006', factoryType: 'FACTORY', currentRole: 'factory_super_admin', user: { id: 1 } };
const permission = { canViewPrice: true };
const api = vi.hoisted(() => ({
  listAIReports: vi.fn(),
  getAIReport: vi.fn(),
  generateAIReport: vi.fn(),
  exportAIReport: vi.fn(),
}));

vi.mock('vue-router', () => ({ useRoute: () => route, useRouter: () => router }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => permission }));
vi.mock('@/api/aiReports', () => api);
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { error: vi.fn(), success: vi.fn() },
}));

import ElementPlus from 'element-plus';
import ReportsView from '../index.vue';
const globalOptions = { global: { plugins: [ElementPlus] } };

const row = { id: 7, reportType: 'daily', periodStart: '2026-11-17', periodEnd: '2026-11-17', createdAt: '2026-11-17T20:00:00', generationStatus: 'SUCCESS' };

describe('AI 经营报告页', () => {
  beforeEach(() => { vi.clearAllMocks(); route.params = {}; auth.factoryId = 'F006'; });

  it('六膳门读取已有报告正文，空列表不触发生成', async () => {
    auth.factoryId = 'LIUSHANMEN';
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [row], total: 1 } });
    api.getAIReport.mockResolvedValue({ success: true, data: { reportId: 7, success: true, analysis: '结论：产量 136 KG\n\n要点：数据偏少' } });
    const wrapper = mount(ReportsView, globalOptions);
    await flushPromises();
    expect(wrapper.get('[data-testid="latest-archive"]').text()).toContain('产量 136');
    expect(api.getAIReport).toHaveBeenCalledWith('LIUSHANMEN', 7);
    expect(api.generateAIReport).not.toHaveBeenCalled();
    wrapper.unmount();
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [], total: 0 } });
    const empty = mount(ReportsView, globalOptions);
    await flushPromises();
    expect(empty.get('[data-testid="latest-archive"]').text()).toContain('还没有生成');
    expect(api.generateAIReport).not.toHaveBeenCalled();
    empty.unmount();
  });

  it('筛选无结果时仍显示全类型的最新存档', async () => {
    auth.factoryId = 'LIUSHANMEN';
    api.listAIReports.mockImplementation(async (_factory, type) => ({ success: true, data: { reports: type ? [] : [row], total: type ? 0 : 1 } }));
    api.getAIReport.mockResolvedValue({ success: true, data: { reportId: 7, success: true, analysis: '存档结论' } });
    const wrapper = mount(ReportsView, globalOptions);
    await flushPromises();
    const select = wrapper.findComponent({ name: 'ElSelect' });
    select.vm.$emit('update:modelValue', 'monthly');
    await flushPromises();
    expect(wrapper.get('[data-testid="latest-archive"]').text()).toContain('存档结论');
    expect(wrapper.get('[data-testid="latest-archive"]').text()).not.toContain('还没有生成');
    expect(api.listAIReports).toHaveBeenCalledWith('LIUSHANMEN', 'monthly');
    expect(api.generateAIReport).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('存档摘要先于正文展示，无摘要时不编造结论', async () => {
    auth.factoryId = 'LIUSHANMEN';
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [{ ...row, summaryText: '存档摘要：产量偏少' }], total: 1 } });
    api.getAIReport.mockResolvedValue({ success: true, data: { reportId: 7, success: true, analysis: '第一段\n\n第二段' } });
    const wrapper = mount(ReportsView, globalOptions);
    await flushPromises();
    const archive = wrapper.get('[data-testid="latest-archive"]');
    expect(archive.get('[data-testid="archive-summary"]').text()).toContain('存档摘要：产量偏少');
    expect(archive.text().indexOf('存档摘要：产量偏少')).toBeLessThan(archive.text().indexOf('第一段'));
    expect(archive.get('[data-testid="archive-body"]').text()).toContain('第二段');
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [row], total: 1 } });
    await wrapper.get('header button').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="archive-summary"]').exists()).toBe(false);
    expect(api.generateAIReport).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('首次读取列表还没回来时不显示「暂无报告」，回来后显示行', async () => {
    let resolveList: (value: unknown) => void = () => {};
    api.listAIReports.mockReturnValue(new Promise((resolve) => { resolveList = resolve; }));
    const wrapper = mount(ReportsView, globalOptions);
    await flushPromises();
    expect(wrapper.text()).not.toContain('暂无报告');
    expect(wrapper.text()).toContain('报告加载中');
    resolveList({ success: true, data: { reports: [row], total: 1 } });
    await flushPromises();
    expect(wrapper.text()).toContain('日报');
    expect(wrapper.text()).not.toContain('暂无报告');
  });

  it('读完确实没有报告时才显示「暂无报告」（阴性对照）', async () => {
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [], total: 0 } });
    const wrapper = mount(ReportsView, globalOptions);
    await flushPromises();
    expect(wrapper.text()).toContain('暂无报告');
  });

  it('详情里提供 PDF 与 PPT 导出，并以服务端返回的文件触发下载', async () => {
    api.listAIReports.mockResolvedValue({ success: true, data: { reports: [row], total: 1 } });
    api.getAIReport.mockResolvedValue({ success: true, data: {
      reportId: 7, success: true, analysis: 'Report',
      reportAnalysis: 'Report sulle attività aziendali\nProduzione 20 kg',
      generationStatus: 'SUCCESS', exportFilename: 'Report aziendale-7',
    } });
    api.exportAIReport.mockResolvedValue(new Blob(['%PDF'], { type: 'application/pdf' }));
    URL.createObjectURL = vi.fn(() => 'blob:x');
    URL.revokeObjectURL = vi.fn();
    const downloadNames: string[] = [];
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloadNames.push(this.download);
    });
    const wrapper = mount(ReportsView, { ...globalOptions, attachTo: document.body });
    await flushPromises();
    await wrapper.find('tbody tr').trigger('click');
    await flushPromises();
    const body = document.querySelector('[data-testid="report-body"]');
    expect(body?.querySelector('br')).not.toBeNull();
    expect(body?.textContent).toContain('20\u00a0kg');
    const buttons = Array.from(document.body.querySelectorAll('button')).map((b) => b.textContent?.trim());
    expect(buttons).toContain('导出 PDF');
    expect(buttons).toContain('导出 PPT');
    Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.includes('导出 PDF'))?.click();
    await flushPromises();
    expect(api.exportAIReport).toHaveBeenCalledWith('F006', 7, 'pdf');
    Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.includes('下载'))?.click();
    expect(downloadNames).toEqual(['Report aziendale-7.pdf', 'Report aziendale-7.md']);
    wrapper.unmount();
    click.mockRestore();
  });
});
