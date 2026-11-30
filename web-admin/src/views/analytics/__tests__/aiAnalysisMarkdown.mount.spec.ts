import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, describe, expect, it, vi } from 'vitest';
import AlertDashboard from '../AlertDashboard.vue';
import ProductionAnalysis from '@/views/smart-bi/ProductionAnalysis.vue';
import FinancialDashboardPBI from '@/views/smart-bi/FinancialDashboardPBI.vue';

const h = vi.hoisted(() => ({ get: vi.fn(), batchGenerate: vi.fn(), analyzeChart: vi.fn() }));
vi.mock('@/api/request', async original => ({
  ...(await original<typeof import('@/api/request')>()),
  get: h.get,
}));
vi.mock('@/api/smartbi/financial-dashboard', async original => ({
  ...(await original<typeof import('@/api/smartbi/financial-dashboard')>()),
  batchGenerate: h.batchGenerate,
  analyzeChart: h.analyzeChart,
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'FACTORY' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: true, canWrite: () => false, canAccess: () => false }),
}));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { upload_id: '7' } }), useRouter: () => ({}) }));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn(), on: vi.fn() }), getInstanceByDom: () => undefined },
}));

const answer = '观测结果\n产量为 20 kg\n\n- 复核记录';
const global = { plugins: [ElementPlus] };
afterEach(() => vi.unstubAllGlobals());

function expectAnswer(body: Element | null): void {
  expect(body).not.toBeNull();
  expect(body?.querySelector('br')).not.toBeNull();
  expect(body?.querySelector('li')?.textContent).toBe('复核记录');
  expect(body?.textContent).toContain('20\u00a0kg');
}

describe('AI analysis outlets', () => {
  it('opens the alert detail and renders its AI root-cause answer', async () => {
    h.get.mockImplementation(async (url: string) => ({ success: true,
      data: url.endsWith('/summary') ? {} : {
        content: [{ id: 1, title: '告警', status: 'ACTIVE', level: 'WARNING', aiAnalysis: answer }], totalElements: 1,
      },
    }));
    const view = mount(AlertDashboard, { global, attachTo: document.body });
    await flushPromises();
    await view.findAll('button').find(button => button.text() === '详情')!.trigger('click');
    await flushPromises();
    expectAnswer(document.querySelector('.ai-analysis-section .ai-answer-markdown'));
  });

  it('renders the production dashboard AI analysis returned by its API', async () => {
    h.get.mockImplementation(async (url: string) => ({ success: true,
      data: url.endsWith('/dashboard') ? { aiAnalysis: answer } : [],
    }));
    const view = mount(ProductionAnalysis, { global });
    await flushPromises();
    expectAnswer(view.get('.ai-content').element);
  });

  it('renders the financial dashboard AI analysis from the selected chart', async () => {
    vi.stubGlobal('IntersectionObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    });
    h.batchGenerate.mockResolvedValue({ success: true, charts: [{
      chartType: 'budget_achievement', title: '预算达成', analysisContext: '预算样本',
      echartsOption: { xAxis: { data: ['甲', '乙'] }, series: [{ type: 'bar', data: [10, 20] }] },
    }] });
    h.analyzeChart.mockResolvedValue({ success: true, analysis: answer });
    const view = mount(FinancialDashboardPBI, { global });
    await flushPromises();
    // 旧书签 ?upload_id=7 不再自动加载单个上传文件; 页面也没有手输编号的框
    expect(h.batchGenerate).not.toHaveBeenCalled();
    expect(view.find('input[placeholder="上传记录编号"]').exists()).toBe(false);
    expect(view.find('[data-testid="data-source-tag"]').exists()).toBe(false);
    await (view.vm as unknown as { generate: (useDemo?: boolean) => Promise<void> }).generate(true);
    await flushPromises();
    expect(h.analyzeChart).toHaveBeenCalledWith({ chart_type: 'budget_achievement', analysis_context: '预算样本' });
    expectAnswer(view.get('.analysis-text').element);
  });
});
