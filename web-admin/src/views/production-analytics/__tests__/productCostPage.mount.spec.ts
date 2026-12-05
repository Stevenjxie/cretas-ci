import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import { i18n, loadLocaleModule, whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import ProductCostByProduct from '../ProductCostByProduct.vue';

const api = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('@/api/request', () => api);
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', currentRole: 'finance_manager' }) }));

describe('按产品成本页面', () => {
  it('loads the production catalog and updates visible labels when the locale changes', async () => {
    api.get.mockResolvedValue({ success: true, data: { basisLabel: '', totalOrders: 0, includedOrders: 0, truncated: false, priceMasked: false, groups: [] } });
    const page = mount(ProductCostByProduct, { global: { plugins: [i18n, ElementPlus] } });
    try {
      await loadLocaleModule('production');
      await flushPromises();
      expect(page.text()).toContain('按产品成本');
      setExplicitLocale('en-US');
      await whenLocaleReady();
      await flushPromises();
      expect(page.text()).toContain('Cost by product');
      setExplicitLocale('it-IT');
      await whenLocaleReady();
      await flushPromises();
      expect(page.text()).toContain('Costi per prodotto');
      expect(page.text()).not.toContain('production.productCost.');
    } finally {
      setExplicitLocale('zh-CN');
      await whenLocaleReady();
      page.unmount();
    }
  });
  it.each([false, true])('按接口 priceMasked=%s 展示金额或遮罩', async (masked) => {
    api.get.mockResolvedValue({ success: true, data: {
      basisLabel: '工单材料人工口径', totalOrders: 1, includedOrders: 1, truncated: false, priceMasked: masked,
      groups: [{ productName: '测试产品', unit: 'kg', sumMaterialCost: masked ? null : 123.45,
        sumLaborCost: masked ? null : 23.45, sumOutputQuantity: 10, weightedUnitCost: masked ? null : 14.69,
        eligibleCount: 1, priceMasked: masked, secretMasked: false, orders: [], signals: [] }],
    } });
    const page = mount(ProductCostByProduct, { global: { plugins: [i18n, ElementPlus] } });
    await flushPromises();
    expect(api.get).toHaveBeenCalledWith('/F006/production/cost-summary/by-product', expect.any(Object));
    expect(page.text()).toContain('测试产品');
    if (masked) {
      expect(page.text()).toContain('无权限查看');
      expect(page.text()).not.toContain('¥0.00');
      expect(page.text()).not.toContain('¥123.45');
    } else expect(page.text()).toContain('¥123.45');
    page.unmount();
  });
});
