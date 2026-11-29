/**
 * Tests for CapabilityGate component
 * Per spec §5.2 — verifies satisfied / placeholder / hide branches
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount } from '@vue/test-utils';
import { ref } from 'vue';
import CapabilityGate from '../CapabilityGate.vue';
import { CARD_MANIFEST } from '@/capability/card-manifest';

// Mock the composable — components under test should not exercise real composable logic
const mockState = {
  available: ref<Set<string> | null>(new Set(['amount', 'quantity'])),
  loading: ref(false),
  suggestions: ref<Array<{ missing_field: string; cta: string; unlocks_examples: string[] }>>([]),
  hasAll: vi.fn((requires: string[]) => {
    if (mockState.available.value === null) return false;
    return requires.every((f) => mockState.available.value!.has(f));
  }),
  missingOf: vi.fn((requires: string[]) => {
    if (mockState.available.value === null) return [...requires];
    return requires.filter((f) => !mockState.available.value!.has(f));
  }),
};

vi.mock('@/composables/useCapability', () => ({
  useCapability: () => mockState,
}));

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn() }),
}));

// Stub out Element Plus components for unit-test isolation
const globalStubs = {
  'el-skeleton': true,
  'el-empty': {
    props: ['description', 'imageSize'],
    template: '<div class="el-empty"><span class="desc">{{ description }}</span><slot /></div>',
  },
  'el-button': {
    template: '<button><slot /></button>',
  },
};

describe('CapabilityGate', () => {
  beforeEach(() => {
    mockState.available.value = new Set(['amount', 'quantity']);
    mockState.loading.value = false;
    mockState.suggestions.value = [];
  });

  it('renders default slot when capability requirements satisfied', () => {
    const wrapper = mount(CapabilityGate, {
      props: { requires: ['amount'], cardId: 'test-card' },
      slots: { default: '<div class="card-content">REAL CONTENT</div>' },
      global: { stubs: globalStubs },
    });
    expect(wrapper.html()).toContain('REAL CONTENT');
    expect(wrapper.find('.capability-placeholder').exists()).toBe(false);
  });

  it('renders placeholder when not satisfied with default fallback', () => {
    const wrapper = mount(CapabilityGate, {
      props: { requires: ['profit'], cardId: 'test-card' },
      slots: { default: '<div class="card-content">REAL CONTENT</div>' },
      global: { stubs: globalStubs },
    });
    expect(wrapper.html()).not.toContain('REAL CONTENT');
    expect(wrapper.find('.capability-placeholder').exists()).toBe(true);
    // 客户话术：不露内部字段名
    expect(wrapper.html()).not.toContain('profit');
    expect(wrapper.html()).toContain('当前工厂暂未提供');
  });

  it('renders nothing when fallback="hide" and not satisfied', () => {
    const wrapper = mount(CapabilityGate, {
      props: { requires: ['profit'], cardId: 'test-card', fallback: 'hide' },
      slots: { default: '<div class="card-content">REAL CONTENT</div>' },
      global: { stubs: globalStubs },
    });
    expect(wrapper.html()).not.toContain('REAL CONTENT');
    expect(wrapper.find('.capability-placeholder').exists()).toBe(false);
    // Component still mounts but template branch yields no element
    expect(wrapper.text().trim()).toBe('');
  });
  it('amounts withheld by permission: money cards say so instead of asking for an upload', () => {
    const mountGate = (requires: string[], amountsHidden: boolean) => mount(CapabilityGate, {
      props: { requires, cardId: 'test-card', amountsHidden },
      global: { stubs: globalStubs },
    }).text();
    mockState.available.value = new Set();
    expect(mountGate(['date', 'net_amount'], true)).toBe('当前权限下不显示金额');
    expect(mountGate(['date', 'net_amount'], false)).toContain('上传相关数据');
    expect(mountGate(['customer_count'], true)).toContain('上传相关数据');
  });

  it('keeps amount cards withheld even when upload capabilities are present', () => {
    const wrapper = mount(CapabilityGate, {
      props: { requires: ['amount'], cardId: 'test-card', amountsHidden: true, force: true },
      slots: { default: 'AMOUNT CONTENT' },
      global: { stubs: globalStubs },
    });
    expect(wrapper.text()).toContain('当前权限下不显示金额');
    expect(wrapper.text()).not.toContain('AMOUNT CONTENT');
  });

  // LSM-REGION-GATE-1129: 区域销售分布卡用 manifest 里真实的 requires, 后端 capability 认得
  // 区域/销售额列后输出 store_name + net_amount, 卡片放行; 否则仍是同一句话术。
  describe('dashboard_region_sales gate (manifest requires)', () => {
    const requires = CARD_MANIFEST.find((c) => c.id === 'dashboard_region_sales')!.requires;
    const mountRegion = () => mount(CapabilityGate, {
      props: { requires, cardId: 'dashboard_region_sales' },
      slots: { default: '<div class="card-content">REGION RANKING</div>' },
      global: { stubs: globalStubs },
    });

    it('passes when capability reports the canonical region and amount fields', () => {
      mockState.available.value = new Set(['date', 'store_name', 'net_amount']);
      const wrapper = mountRegion();
      expect(wrapper.html()).toContain('REGION RANKING');
      expect(wrapper.find('.capability-placeholder').exists()).toBe(false);
    });

    it('stays gated with the same copy when only date/product_name/qty_sold exist', () => {
      mockState.available.value = new Set(['date', 'product_name', 'qty_sold']);
      const wrapper = mountRegion();
      expect(wrapper.html()).not.toContain('REGION RANKING');
      expect(wrapper.text()).toContain('该分析所需的数据维度当前工厂暂未提供，上传相关数据后即可查看');
    });
  });
});
