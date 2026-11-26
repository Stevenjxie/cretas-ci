import { flushPromises, shallowMount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, expect, it, vi } from 'vitest';
import { getCalibrationAverageScore, getCalibrationSessions } from '@/api/calibration';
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

afterEach(() => vi.useRealTimers());

it('renders the composite score and only shows counts present in the session response', async () => {
  vi.setSystemTime(new Date(2026, 10, 26, 12));
  vi.mocked(getCalibrationAverageScore).mockResolvedValue({ success: true, data: { averageCompositeScore: 0 } });
  vi.mocked(getCalibrationSessions).mockRejectedValue(new Error('Not Found'));
  const page = shallowMount(CalibrationListView, {
    global: {
      plugins: [ElementPlus],
      stubs: { ElCard: { template: '<section><slot /></section>' } },
    },
  });
  try {
    await flushPromises();
    expect(getCalibrationAverageScore).toHaveBeenCalledWith('2026-10-28', '2026-11-26', 'TEST-A');
    expect(page.findAll('.stat-value').map(node => node.text())).toEqual(['-', '0.0', '-']);
  } finally {
    page.unmount();
  }
});
