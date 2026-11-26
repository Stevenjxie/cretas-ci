import { flushPromises, shallowMount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, expect, it, vi } from 'vitest';
import { getCalibrationAverageScore, getCalibrationSessions } from '@/api/calibration';
import { setExplicitLocale } from '@/i18n/preferences';
import type { CalibrationAverageScore } from '@/types/calibration';
import CalibrationListView from './CalibrationListView.vue';

vi.mock('@/api/calibration', () => ({
  getCalibrationAverageScore: vi.fn(),
  getCalibrationSessions: vi.fn(),
  createCalibrationSession: vi.fn(),
  updateCalibrationSessionStatus: vi.fn(),
  deleteCalibrationSession: vi.fn(),
}));
vi.mock('@/api/platformFactoryMenus', () => ({ listPlatformFactories: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'TEST-A', user: { role: 'super_admin' } }),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

afterEach(() => {
  setExplicitLocale();
  vi.useRealTimers();
});

const scoreRange = {
  factoryId: 'TEST-A',
  startDate: '2026-10-28',
  endDate: '2026-11-26',
};

it.each<{ name: string; data: CalibrationAverageScore; value: string; reason?: string }>([
  { name: 'controller field', data: { ...scoreRange, averageCompositeScore: 87.64 }, value: '87.6' },
  { name: 'zero score', data: { ...scoreRange, averageCompositeScore: 0 }, value: '0.0' },
  { name: 'missing field', data: scoreRange, value: '—', reason: '接口未返回平均综合得分' },
  { name: 'null score', data: { ...scoreRange, averageCompositeScore: null }, value: '—', reason: '近30天暂无评分记录' },
])('renders the calibration statistics for $name', async ({ data, value, reason }) => {
  setExplicitLocale('zh-CN');
  vi.setSystemTime(new Date(2026, 10, 26, 12));
  vi.mocked(getCalibrationAverageScore).mockResolvedValue({ success: true, data, message: '操作成功' });
  vi.mocked(getCalibrationSessions).mockRejectedValue(Object.assign(new Error('Not Found'), { status: 404 }));
  const page = shallowMount(CalibrationListView, {
    global: {
      plugins: [ElementPlus],
      stubs: { ElCard: { template: '<section><slot name="header" /><slot /></section>' } },
    },
  });
  try {
    await flushPromises();
    expect(getCalibrationAverageScore).toHaveBeenCalledWith('2026-10-28', '2026-11-26', 'TEST-A');
    expect(page.findAll('.stat-value').map(node => node.text())).toEqual(['—', value, '—']);
    expect(page.text()).toContain('后端尚未提供校准会话列表接口');
    expect(page.text()).toContain('后端未提供平均改进数据');
    expect(page.text()).not.toContain('共 0 条记录');
    if (reason) expect(page.text()).toContain(reason);
  } finally {
    page.unmount();
  }
});
