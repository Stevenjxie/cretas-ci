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

const h = vi.hoisted(() => ({ get: vi.fn(), batchGenerate: vi.fn() }));
vi.mock('@/api/request', async original => ({ ...(await original<typeof import('@/api/request')>()), get: h.get }));
vi.mock('@/api/smartbi/financial-dashboard', async original => ({
  ...(await original<typeof import('@/api/smartbi/financial-dashboard')>()),
  batchGenerate: h.batchGenerate,
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'FACTORY' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true, canWrite: () => false }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { upload_id: '7' } }), useRouter: () => ({}) }));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn(), on: vi.fn() }), getInstanceByDom: () => undefined },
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
    });
    localStorage.setItem('cretas_user', JSON.stringify({ factoryId: 'F006' }));
    h.get.mockResolvedValue({ success: true, data: [{
      id: 705, fileName: '财务报表.xlsx', originalFileName: '财务报表.xlsx', sheetName: '利润表',
      tableType: 'FINANCE', rowCount: 12, columnCount: 4, status: 'COMPLETED', createdAt: '2026-12-18T00:00:00Z',
    }] });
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
    h.batchGenerate.mockResolvedValueOnce({ success: true, charts: [] });
    const generate = view.findAll('button').find(button => button.text() === '生成看板');
    expect(generate).toBeDefined();
    await generate!.trigger('click');
    await flushPromises();
    expect(h.batchGenerate).toHaveBeenCalledTimes(1);
    expect(h.batchGenerate.mock.calls[0][0].upload_id).toBe(705);
    expect(h.batchGenerate.mock.calls[0][0]).not.toHaveProperty('raw_data');
    expect(sourceSelect.text()).toContain('财务报表.xlsx · 利润表');
    view.unmount();
  });
});
