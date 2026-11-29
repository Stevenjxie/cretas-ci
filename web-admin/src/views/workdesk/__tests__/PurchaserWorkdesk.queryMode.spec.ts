import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import PurchaserWorkdesk from '../PurchaserWorkdesk.vue';

const { post, get } = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
vi.mock('@/api/request', () => ({ default: { post, get } }));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F006', user: { id: 1709 } }),
}));

const query = '请比较现有供应商的报价；没有物料报价时说明不能比价';
const endpoint = '/F006/ai-intents/execute';
const controlledLowStock = { userInput: '查询低库存预警', intentCode: 'MATERIAL_LOW_STOCK_ALERT', mode: 'READ', sessionId: expect.any(String) };
const freeQuestion = { userInput: query, mode: 'READ', sessionId: expect.any(String), contractVersion: 1, sourceScope: 'system' };

async function openWorkdesk() {
  // Real Element Plus input/button: their native events must reach the original
  // template bindings. A click stub emitting no MouseEvent hides this defect.
  const wrapper = mount(PurchaserWorkdesk, {
    global: { plugins: [ElementPlus] },
  });
  await flushPromises();
  return wrapper;
}

describe('PurchaserWorkdesk query mode through mounted user events', () => {
  beforeEach(() => {
    post.mockReset();
    get.mockReset();
    get.mockResolvedValue({ data: [{ id: 'RAW_TEST', minStock: 10 }] });
    post.mockResolvedValue({ data: { status: 'SUCCESS', resultData: {} } });
  });

  it('waits for tenant navigation before using the live wholesale low-stock query', async () => {
    const wrapper = mount(PurchaserWorkdesk, {
      props: { employeeNavigationPending: true }, global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    expect(post).not.toHaveBeenCalled();
    await wrapper.setProps({ digitalEmployee: true, wholesaleMode: true, employeeNavigationPending: false });
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, controlledLowStock]]);
    expect(get).not.toHaveBeenCalled();
    expect(wrapper.findComponent({ name: 'DigitalEmployeeFrame' }).props('enabled')).toBe(true);
    post.mockClear();
    await wrapper.setProps({ employeeNavigationPending: true });
    await wrapper.setProps({ employeeNavigationPending: false });
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, controlledLowStock]]);
    wrapper.unmount();
  });

  it('keeps mount and explicit reload in automatic weekly-plan mode', async () => {
    const wrapper = await openWorkdesk();
    expect(post.mock.calls).toEqual([
      [endpoint, { userInput: '下周采购什么?', intentCode: 'PURCHASER_WEEKLY_PLAN', mode: 'READ', sessionId: expect.any(String) }],
      [endpoint, { userInput: '7 天销售预测', intentCode: 'SALES_FORECAST_7DAY', mode: 'READ', sessionId: expect.any(String) }],
    ]);
    await wrapper.get('.chat-input textarea').setValue(query);
    post.mockClear();
    await wrapper.get('.header-actions button').trigger('click');
    await flushPromises();
    expect(post.mock.calls).toEqual([
      [endpoint, { userInput: '下周采购什么?', intentCode: 'PURCHASER_WEEKLY_PLAN', mode: 'READ', sessionId: expect.any(String) }],
      [endpoint, { userInput: '7 天销售预测', intentCode: 'SALES_FORECAST_7DAY', mode: 'READ', sessionId: expect.any(String) }],
    ]);
  });

  it('uses the emitted original question after the new conversation clears its input', async () => {
    const wrapper = mount(PurchaserWorkdesk, { props: { digitalEmployee: true, wholesaleMode: true }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    post.mockClear();
    const conversation = wrapper.findComponent({ name: 'DigitalEmployeeConversation' });
    conversation.vm.$emit('update:modelValue', '');
    conversation.vm.$emit('send', query);
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, freeQuestion]]);
    wrapper.unmount();
  });

  it('uses actual warning rows when generated prose incorrectly claims stock is sufficient', async () => {
    post.mockResolvedValue({ data: { status: 'SUCCESS', intentCode: 'MATERIAL_LOW_STOCK_ALERT', formattedText: '库存充足', resultData: { warnings: [
      { materialTypeId: 'RAW_TEST', materialName: '验收原料', currentStock: 2, safetyStock: 10, gap: 8, unit: 'kg' },
    ], thresholdNotice: '1 种物料未设安全库存，无法判断这些物料的库存是否充足：花椒' } } });
    const wrapper = mount(PurchaserWorkdesk, { props: { digitalEmployee: true, wholesaleMode: true }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    const text = wrapper.findComponent({ name: 'DigitalEmployeeConversation' }).props('response');
    expect(text).toContain('1 项原料库存低于安全库存');
    expect(text).toContain('1 种物料未设安全库存');
    expect(text).toContain('花椒');
    expect(text).not.toContain('库存充足');
    expect(wrapper.get('.low-stock-card').text()).toContain('2kg');
    expect(wrapper.get('.low-stock-card').text()).toContain('10kg');
    expect(wrapper.get('.low-stock-card').text()).toContain('未提供');
    wrapper.unmount();
  });

  it.each([
    '当前可见范围内没有原材料，无法判断库存是否充足。',
    '已设置安全库存的原材料暂无低库存预警项。\n1 种物料未设安全库存，无法判断这些物料的库存是否充足：花椒',
  ])('shows the server stock assessment unchanged when there are no warning rows', async (formattedText) => {
    post.mockResolvedValue({ data: { status: 'SUCCESS', intentCode: 'MATERIAL_LOW_STOCK_ALERT', formattedText, resultData: { warnings: [] } } });
    const wrapper = mount(PurchaserWorkdesk, { props: { digitalEmployee: true, wholesaleMode: true }, global: { plugins: [ElementPlus] } });
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, controlledLowStock]]);
    expect(get).not.toHaveBeenCalled();
    expect(wrapper.findComponent({ name: 'DigitalEmployeeConversation' }).props('response')).toBe(formattedText);
    wrapper.unmount();
  });

  it.each([
    { label: 'controlled stock check', controlled: true, expected: controlledLowStock },
    { label: 'free question', controlled: false, expected: freeQuestion },
  ])('retries a failed $label with its original query mode', async ({ controlled, expected }) => {
    const answer = { data: { status: 'SUCCESS', intentCode: 'MATERIAL_LOW_STOCK_ALERT', formattedText: '已核对库存', resultData: { warnings: [] } } };
    post.mockResolvedValue(answer);
    const wrapper = mount(PurchaserWorkdesk, {
      props: { digitalEmployee: true, wholesaleMode: true },
      global: {
        plugins: [ElementPlus],
        stubs: {
          UButton: { template: '<button type="button"><slot /></button>' },
          UAlert: { template: '<div><slot name="actions" /></div>' },
        },
      },
    });
    await flushPromises();
    post.mockClear();
    post.mockRejectedValueOnce(new Error('库存服务暂不可用'));
    const conversation = wrapper.findComponent({ name: 'DigitalEmployeeConversation' });
    if (controlled) {
      await wrapper.get('[data-testid="workdesk-low-stock-check"]').trigger('click');
    } else {
      conversation.vm.$emit('send', query);
    }
    await flushPromises();
    expect(conversation.props('error')).toContain('库存服务暂不可用');
    expect(post.mock.calls).toEqual([[endpoint, expected]]);

    await wrapper.get('[data-testid="ai-chat-retry"]').trigger('click');
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, expected], post.mock.calls[0]]);
    expect(conversation.props('error')).toBe('');
    expect(conversation.props('response')).toBe('已核对库存');
    expect(get).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('sends the exact manual query without a forced intent on a real button click', async () => {
    const wrapper = await openWorkdesk();
    await wrapper.get('.chat-input textarea').setValue(query);
    post.mockClear();
    await wrapper.get('.chat-input button').trigger('click');
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, freeQuestion]]);
  });

  it('sends the exact manual query without a forced intent on Ctrl+Enter', async () => {
    const wrapper = await openWorkdesk();
    const input = wrapper.get('.chat-input textarea');
    await input.setValue(query);
    post.mockClear();
    await input.trigger('keydown', { key: 'Enter', code: 'Enter', ctrlKey: true });
    await flushPromises();
    expect(post.mock.calls).toEqual([[endpoint, freeQuestion]]);
  });

  it('does not submit the query on Enter without Ctrl', async () => {
    const wrapper = await openWorkdesk();
    const input = wrapper.get('.chat-input textarea');
    await input.setValue(query);
    post.mockClear();
    await input.trigger('keydown', { key: 'Enter', code: 'Enter' });
    await flushPromises();
    expect(post).not.toHaveBeenCalled();
  });
});
