/**
 * 首页「本月合格率」：本月 0 批检验时后端把 passRate 回填成 0（averagePassRate 缺省 → ZERO），
 * 前端若照印「0%」就等于把没数据说成全不合格。totalInspections 是本月检验数，为 0 即无数据。
 */
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { i18n } from '@/i18n';

const apiGet = vi.fn();
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F006', user: { fullName: '张厂长', username: 'zhang' }, isLiushanmenFactory: false }),
}));
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => apiGet(...args) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn(), warning: vi.fn() } }));

import DashboardAdmin from '../DashboardAdmin.vue';

function route(quality: unknown) {
  apiGet.mockImplementation((url: string) => {
    const u = String(url);
    if (u.includes('/reports/dashboard/quality')) {
      return quality instanceof Error ? Promise.reject(quality) : Promise.resolve({ success: true, data: quality });
    }
    if (u.includes('/product-types')) return Promise.resolve({ success: true, data: { totalElements: 3 } });
    return Promise.resolve({ success: true, data: {} });
  });
}
const stubs = {
  'el-card': { template: '<div class="el-card"><slot name="header" /><slot /></div>' },
  'el-row': { template: '<div><slot /></div>' },
  'el-col': { template: '<div><slot /></div>' },
  'el-button': { template: '<button><slot /></button>' },
  'el-icon': { template: '<i><slot /></i>' },
  'el-tag': { template: '<span><slot /></span>' },
};
async function monthRate(quality: unknown): Promise<string> {
  route(quality);
  const wrapper = mount(DashboardAdmin, { global: { stubs } });
  await flushPromises();
  await flushPromises();
  const item = wrapper.findAll('.overview-item').find(node => node.find('.label').text() === i18n.global.t('common.homeDash.monthPassRate'));
  expect(item, '找不到「本月合格率」行').toBeTruthy();
  return item!.find('.value').text().trim();
}

beforeEach(() => apiGet.mockReset());

describe('首页本月合格率', () => {
  it('本月 0 批检验（后端回填 passRate=0）：显示「本月暂无检验」，不印 0%', async () => {
    const shown = await monthRate({ totalInspections: 0, passRate: 0, todayInspections: 0, failedBatches: 0 });
    expect(shown).toBe('本月暂无检验');
    expect(shown).not.toContain('%');
  });

  it('阴性对照：本月有检验时照常显示百分比', async () => {
    expect(await monthRate({ totalInspections: 8, passRate: 87.5, todayInspections: 0, failedBatches: 1 })).toBe('87.5%');
  });

  it('阴性对照：有检验且真的全不合格（passRate=0）仍显示 0%', async () => {
    expect(await monthRate({ totalInspections: 3, passRate: 0, todayInspections: 1, failedBatches: 3 })).toBe('0%');
  });

  it('阴性对照：质量接口读取失败不冒充「暂无检验」', async () => {
    const shown = await monthRate(new Error('500'));
    expect(shown).not.toBe('本月暂无检验');
    expect(shown).toBe('-%');
  });
});

describe('首页本月无检验词条', () => {
  it('三种语言都有词条', async () => {
    const { setExplicitLocale } = await import('@/i18n/preferences');
    for (const [code, text] of [['zh-CN', '本月暂无检验'], ['en-US', 'No inspections this month'], ['it-IT', 'Nessuna ispezione questo mese']] as const) {
      setExplicitLocale(code);
      expect(await monthRate({ totalInspections: 0, passRate: 0 })).toBe(text);
    }
    setExplicitLocale();
  });
});
