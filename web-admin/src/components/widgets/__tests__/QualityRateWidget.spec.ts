/**
 * B469: 质量合格率卡 — 后端 passRate 为 null（本月全待检/无可算合格率）时不得显示成 0.0%。
 * 真 0 仍显示 0.0%。
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { defineComponent, onMounted } from 'vue';

const getMock = vi.fn();
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => getMock(...args) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (k: string) => k }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

import QualityRateWidget from '../endpoint/QualityRateWidget.vue';

// Widget 基座: 挂载即触发一次 refresh, 并渲染默认插槽（跳过 loading/empty 外壳）。
const WidgetStub = defineComponent({
  emits: ['refresh'],
  setup(_p, { emit }) {
    onMounted(() => emit('refresh'));
    return {};
  },
  template: '<div class="w"><slot/></div>',
});

async function render(data: Record<string, unknown>) {
  getMock.mockResolvedValue({ success: true, data });
  const wrapper = mount(QualityRateWidget, { global: { stubs: { Widget: WidgetStub } } });
  await flushPromises();
  return wrapper;
}

describe('QualityRateWidget passRate 三态', () => {
  beforeEach(() => getMock.mockReset());

  it('passRate=null（全待检）显示 -，不出现 0.0%', async () => {
    const w = await render({ passRate: null, failRate: 0, totalInspections: 3, pendingBatches: 3 });
    expect(w.find('.qr-value').text()).toBe('-');
    expect(w.text()).not.toContain('0.0%');
    expect(w.text()).toContain('quality.rateWidget.noPassRate');
  });

  it('passRate=0（真 0）仍显示 0.0%', async () => {
    const w = await render({ passRate: 0, failRate: 100, totalInspections: 2 });
    expect(w.find('.qr-value').text()).toContain('0.0');
    expect(w.find('.qr-value').text()).toContain('%');
  });

  it('正常 passRate=96.5 显示 96.5%', async () => {
    const w = await render({ passRate: 96.5, failRate: 3.5, totalInspections: 4 });
    expect(w.find('.qr-value').text()).toContain('96.5');
  });
});
