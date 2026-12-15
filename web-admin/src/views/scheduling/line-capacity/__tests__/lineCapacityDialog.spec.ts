/**
 * 产线产能页回归网 (2026-11-13 验收发现两个问题):
 * 1. 「本厂单位」提示直接露出英文配置 key (production.capacity.package_unit_mode)。取值 FACTORY_UNIT 是用户要填的值, 保留; key 不许露。
 * 2. 「设定产能」弹窗里的下拉点一下就关, 选不了。
 * 不 mock element-plus: 弹窗/下拉的挂载与点击行为正是缺陷发生的地方。
 */
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus, { ElDatePicker } from 'element-plus';

const harness = vi.hoisted(() => ({ get: vi.fn(), list: vi.fn(), save: vi.fn() }));

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true }),
}));
vi.mock('@/api/request', () => ({ get: harness.get }));
vi.mock('@/api/scheduling', () => ({
  getProductionLines: vi.fn().mockResolvedValue({
    success: true,
    data: [{ id: 'L1', name: 'QA-卤制一线' }, { id: 'L2', name: 'QA-卤制二线' }],
  }),
  createProductionLine: vi.fn(),
  getLineCapacityConfigs: harness.list.mockResolvedValue({ success: true, data: [] }),
  setLineCapacity: harness.save,
  deleteLineCapacity: vi.fn(),
  getProductEquipmentRequirements: vi.fn().mockResolvedValue({ success: true, data: [] }),
  setProductEquipment: vi.fn(),
}));

import LineCapacity from '../index.vue';

async function mountPage() {
  harness.get.mockImplementation((url: string) =>
    Promise.resolve({
      success: true,
      data: url.includes('equipment') ? { content: [] } : [{ id: 'P1', name: 'QA-猪蹄' }],
    }));
  const wrapper = mount(LineCapacity, { attachTo: document.body, global: { plugins: [ElementPlus] } });
  await flushPromises();
  return wrapper;
}

async function openDialog(wrapper: ReturnType<typeof mount>) {
  const btn = wrapper.findAll('button').find(b => b.text().includes('设定产能'))!;
  await btn.trigger('click');
  await flushPromises();
}

const dialogVisible = () => {
  const overlay = document.querySelector('.el-overlay:has([aria-label^="设定产能"])') as HTMLElement | null;
  return !!overlay && overlay.style.display !== 'none';
};

describe('产线产能 — 设定产能弹窗', () => {
  beforeEach(() => { document.body.innerHTML = ''; });

  it('shows both versions and sends a scheduled local time only when selected', async () => {
    const row = { id: 1, productionLineId: 'L1', productTypeId: 'P1', capacityUnit: 'KG',
      capacityPerHour: 80, source: 'FACTORY_CONFIG', effectiveFrom: '2026-01-01T10:00:00', upcoming: false };
    harness.list.mockResolvedValueOnce({ success: true, data: [row,
      { ...row, id: 2, effectiveFrom: '2030-04-02T08:15:00', upcoming: true, capacityPerHour: 30 }] });
    harness.save.mockResolvedValue({ success: true });
    const wrapper = await mountPage();
    expect(wrapper.text()).toContain('当前生效');
    expect(wrapper.text()).toContain('待生效');
    expect(wrapper.text()).toContain('2030-04-02 08:15:00');
    await wrapper.findAll('button').find(b => b.text() === '修改')!.trigger('click');
    await flushPromises();
    const picker = wrapper.findComponent(ElDatePicker);
    expect(picker.props('valueFormat')).toBe('YYYY-MM-DDTHH:mm:ss');
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    const disabled = picker.props('disabledDate')!;
    expect(disabled(new Date(today.getTime() - 1))).toBe(true);
    expect(disabled(today)).toBe(false);
    const saveButton = Array.from(document.querySelectorAll<HTMLButtonElement>('.el-dialog button'))
      .find(b => b.textContent?.trim() === '保存')!;
    picker.vm.$emit('update:modelValue', today.toLocaleDateString('sv-SE') + 'T00:00:00');
    await flushPromises();
    expect(saveButton.disabled).toBe(true);
    await vi.waitFor(() => expect(document.querySelector('.el-form-item__error')?.textContent).toContain('请选择未来时间'));
    picker.vm.$emit('update:modelValue', null);
    await flushPromises();
    expect(saveButton.disabled).toBe(false);
    picker.vm.$emit('update:modelValue', '2031-01-02T08:15:00');
    await flushPromises();
    saveButton.click();
    await flushPromises();
    expect(harness.save).toHaveBeenCalledWith('F006', expect.objectContaining({
      productionLineId: 'L1', productTypeId: 'P1', effectiveFrom: '2031-01-02T08:15:00',
    }));
    await openDialog(wrapper);
    expect(wrapper.findComponent(ElDatePicker).props('modelValue')).toBeNull();
    wrapper.unmount();
  });

  it('选「本厂单位」后的提示是中文, 不露出英文配置 key', async () => {
    const wrapper = await mountPage();
    await openDialog(wrapper);
    await flushPromises();
    const radios = Array.from(document.querySelectorAll('.el-radio-button')) as HTMLElement[];
    radios.find(r => r.textContent?.includes('本厂单位'))!.querySelector('input')!.click();
    await flushPromises();
    const hint = document.querySelector('.unit-hint')?.textContent ?? '';
    expect(hint).not.toMatch(/package_unit_mode|production\.capacity/);
    expect(hint).toContain('业务阈值');
    wrapper.unmount();
  });

  it('在弹窗里点开下拉并选中一项: 弹窗不关, 值写进去了', async () => {
    const wrapper = await mountPage();
    await openDialog(wrapper);
    await flushPromises();
    expect(dialogVisible()).toBe(true);

    const select = document.querySelector('[aria-label^="设定产能"] .el-select .el-select__wrapper') as HTMLElement;
    select.click();
    await flushPromises();
    const option = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      .find(o => o.textContent?.includes('QA-卤制二线')) as HTMLElement;
    expect(option).toBeTruthy();
    // 真实鼠标点击 = mousedown + mouseup + click, 落在下拉项上
    for (const t of ['mousedown', 'mouseup', 'click']) {
      option.dispatchEvent(new MouseEvent(t, { bubbles: true }));
    }
    await flushPromises();
    expect(dialogVisible()).toBe(true);
    expect(document.querySelector('.el-dialog__title')?.textContent).toContain('QA-卤制二线');
    wrapper.unmount();
  });
});
