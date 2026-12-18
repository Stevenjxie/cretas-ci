import { afterEach, describe, expect, it, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus, { ElMessage } from 'element-plus';
import CreateReturnOrderDialog from '../CreateReturnOrderDialog.vue';
import { createReturnOrder, type ReturnOrder } from '@/api/returnOrder';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';

vi.mock('@/api/returnOrder', () => ({ createReturnOrder: vi.fn() }));
const cleanup: (() => void)[] = [];
afterEach(() => {
  cleanup.splice(0).forEach(fn => fn());
  document.body.innerHTML = '';
  localStorage.clear();
  setLocaleContext();
  vi.clearAllMocks();
  vi.restoreAllMocks();
});
const result: ReturnOrder = { id: 'return', factoryId: 'factory', returnNumber: 'RT-ONCE', returnType: 'PURCHASE_RETURN', status: 'DRAFT', counterpartyId: 'supplier', returnDate: '2026-10-16', withGoods: true, createdBy: 1 };
async function dialog(maxQuantity = 10, selectQuality = true, returnType: 'PURCHASE_RETURN' | 'SALES_RETURN' = 'PURCHASE_RETURN') {
  const wrapper = mount(CreateReturnOrderDialog, { attachTo: document.body, props: { modelValue: true, factoryId: 'factory', returnType, sourceOrderId: 'po', counterpartyId: 'supplier', items: [{ materialTypeId: 'flour', productTypeId: 'product', itemName: '面粉', unit: 'kg', unitPrice: 5, maxQuantity }] }, global: { plugins: [ElementPlus] } });
  cleanup.push(() => wrapper.unmount()); await flushPromises();
  const element = document.querySelector<HTMLElement>('.el-dialog')!;
  element.querySelector<HTMLElement>('.el-select__wrapper')!.click(); await flushPromises();
  if (selectQuality) {
    const reasonLabel = returnType === 'PURCHASE_RETURN' ? '供应商质量问题' : '质量问题';
    [...document.querySelectorAll<HTMLElement>('.el-select-dropdown__item')].find(x => x.textContent === reasonLabel)!.click();
    await flushPromises();
  }
  const submit = () => [...element.querySelectorAll<HTMLButtonElement>('button')].find(x => x.textContent?.trim() === '提交退货申请')!;
  return { element, submit };
}
describe('purchase return duplicate submission', () => {
  it('sends one request when two clicks overlap asynchronous form validation', async () => {
    let resolve!: (order: ReturnOrder) => void;
    vi.mocked(createReturnOrder).mockImplementation(() => new Promise<ReturnOrder>(r => { resolve = r; }));
    const { submit } = await dialog(); submit().click(); submit().click(); await flushPromises();
    expect(createReturnOrder).toHaveBeenCalledTimes(1);
    expect(vi.mocked(createReturnOrder).mock.calls[0][1].requestId).toMatch(/^[0-9a-f-]{36}$/i);
    resolve(result); await flushPromises();
  });
  it('keeps the same request identifier for a retry after an uncertain failure', async () => {
    vi.mocked(createReturnOrder).mockRejectedValueOnce(new Error('退货请求暂未确认')).mockResolvedValueOnce(result);
    const { submit } = await dialog(); submit().click(); await flushPromises(); submit().click(); await flushPromises();
    expect(createReturnOrder).toHaveBeenCalledTimes(2);
    const calls = vi.mocked(createReturnOrder).mock.calls;
    expect(calls[1][1].requestId).toBe(calls[0][1].requestId);
  });
  it('blocks a positive quantity when cumulative remaining capacity is zero', async () => {
    const { element, submit } = await dialog(0);
    element.querySelector<HTMLInputElement>('.el-table__row .el-checkbox input')!.click(); await flushPromises();
    const input = element.querySelector<HTMLInputElement>('.el-input-number input')!;
    input.value = '1'; input.dispatchEvent(new Event('input', { bubbles: true })); input.dispatchEvent(new Event('change', { bubbles: true })); input.dispatchEvent(new Event('blur')); await flushPromises();
    expect(submit().disabled).toBe(true); expect(createReturnOrder).not.toHaveBeenCalled();
  });
  it('does not describe an already completed idempotent result as a new draft', async () => {
    const feedback = vi.spyOn(ElMessage, 'success');
    vi.mocked(createReturnOrder).mockResolvedValue({ ...result, status: 'COMPLETED' });
    const { submit } = await dialog(); submit().click(); await flushPromises();
    expect(feedback).toHaveBeenCalledWith(expect.stringContaining('该退货请求已处理'));
    expect(feedback).not.toHaveBeenCalledWith(expect.stringContaining('DRAFT 草稿'));
  });
});

describe('return reasons after switching the mounted dialog to Italian', () => {
  it.each([
    ['Esito negativo del collaudo del cliente', '客户验收不合格'],
    ['Confezionamento danneggiato', '包装破损'],
    ['Reso di merce invenduta', '滞销退仓'],
    ['Problema di qualità', '质量问题'],
    ['Altro', '外箱标签不一致'],
  ])('submits the original value for %s', async (label, reason) => {
    vi.mocked(createReturnOrder).mockResolvedValue(result);
    const { element } = await dialog(10, false, 'SALES_RETURN');
    expect(element.textContent).toContain('申请销售退货');
    setExplicitLocale('it-IT');
    await flushPromises();
    expect(element.textContent).toContain('Richiesta di Reso di vendita');
    const option = [...document.querySelectorAll<HTMLElement>('.el-select-dropdown__item')]
      .find(item => item.textContent === label);
    expect(option).toBeDefined();
    option!.click();
    await flushPromises();
    if (label === 'Altro') {
      const field = element.querySelector<HTMLTextAreaElement>('textarea[placeholder="Specificare il motivo del reso"]')!;
      field.value = reason;
      field.dispatchEvent(new Event('input', { bubbles: true }));
      await flushPromises();
    }
    const submit = [...element.querySelectorAll<HTMLButtonElement>('button')]
      .find(button => button.textContent?.trim() === 'Invia richiesta di reso');
    expect(submit?.disabled).toBe(false);
    submit!.click();
    await flushPromises();
    expect(createReturnOrder).toHaveBeenCalledWith('factory', expect.objectContaining({
      returnType: 'SALES_RETURN',
      reason,
      items: [expect.objectContaining({ materialTypeId: 'flour', quantity: 10, unitPrice: 5 })],
    }));
  });
});
