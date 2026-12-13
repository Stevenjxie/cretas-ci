import { flushPromises, mount } from '@vue/test-utils';
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import { i18n, loadLocaleModule } from '@/i18n';
import en from '@/locales/en-US/quality.json';
import it_ from '@/locales/it-IT/quality.json';
import zh from '@/locales/zh-CN/quality.json';
import Page from './index.vue';
import RegisterSampleModal from './RegisterSampleModal.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));
vi.mock('@/api/request', () => api);
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'IT-SAMPLE' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));

const base = '/IT-SAMPLE/quality/sample-consumptions';
const row = { id: 5, sampleType: 'WEIGHT_CHECK', sourceRecordId: '11', stockType: 'FINISHED_GOODS', stockId: 'FG-1',
  stockBatchNumber: 'FG-1', itemName: '酱鸭', quantity: 2, unit: 'kg', stockQuantity: 2, stockUnit: 'kg',
  status: 'DEDUCTED', disposition: 'DESTROYED', registeredAt: '2026-11-23T10:00:00', closeReason: null };
let consumingTypes: string[] = [];
let rows: unknown[] = [];

const ok = (data: unknown) => Promise.resolve({ success: true, data });

const stubs = { ...nuxtUiStubs,
  USwitch: { name: 'USwitch', props: ['modelValue', 'label'], template: '<label class="switch">{{ label }}</label>' },
  UTable: {
    props: ['data', 'columns'],
    template: `<table><tr v-for="item in data" :key="item.id"><td v-for="column in columns" :key="column.id">
      <slot :name="column.id + '-cell'" :row="{ original: item }">{{ column.accessorFn?.(item) }}</slot></td></tr></table>`,
  },
  URadioGroup: { name: 'URadioGroup', props: ['modelValue', 'items'], template: '<div class="radio" />' },
  UInputNumber: { name: 'UInputNumber', props: ['modelValue', 'max'], template: '<i class="number" />' } };

const page = () => mount(Page, { global: { plugins: [i18n], stubs } });

beforeAll(() => loadLocaleModule('quality'));
beforeEach(() => {
  Object.values(api).forEach(mock => mock.mockReset());
  consumingTypes = [];
  rows = [];
  api.get.mockImplementation((url: string) => {
    if (url === `${base}/policy`) return ok({ consumingTypes });
    if (url === '/IT-SAMPLE/settings/production') return ok({ defaultBatchSize: 100 });
    if (url === base) return ok({ content: rows, totalElements: rows.length });
    if (url === '/IT-SAMPLE/quality/process-checks') {
      return ok({ records: { content: [{ id: 11, checkedAt: '2026-11-23T09:00:00', batchNumber: 'LOT-1', productName: '酱鸭' }] } });
    }
    return ok({ consuming: true, candidates: [
      { stockType: 'FINISHED_GOODS', stockId: 'FG-1', batchNumber: 'FG-1', itemName: '酱鸭', form: 'FINISHED', available: 8,
        unit: 'kg', portions: [] },
      { stockType: 'SEMI_FINISHED', stockId: '7', batchNumber: 'SEMI-1', itemName: '酱鸭坯', form: 'SEMI', available: 10,
        unit: 'kg', portions: [{ stockPortion: 'RELEASED', holdLotId: null, available: 5 },
          { stockPortion: 'PENDING_LOT', holdLotId: 3, available: 5 }] }], existing: [] });
  });
  api.post.mockImplementation(() => ok(row));
  api.put.mockImplementation(() => ok({}));
});

describe('抽样消耗', () => {
  it('默认没有配置：说明不扣库存，不能登记', async () => {
    const wrapper = page();
    await flushPromises();
    expect(wrapper.get('[data-testid="sample-off"]').text()).toContain('没有把任何检验类型配置为消耗库存');
    expect(wrapper.get('[data-testid="sample-register"]').attributes('disabled')).toBeDefined();
    expect(wrapper.findAll('.switch').map(node => node.text())).toEqual(
      ['检验', '品控', '金属检测', '称重检测', '质检单抽检', '首件检验', '食品留样']);
    wrapper.unmount();
  });

  it('保存配置时合并其它生产设置，不清掉别的项', async () => {
    const wrapper = page();
    await flushPromises();
    wrapper.findAllComponents({ name: 'USwitch' })[3].vm.$emit('update:modelValue', true);
    await wrapper.vm.$nextTick();
    await wrapper.get('[data-testid="sample-policy-save"]').trigger('click');
    await flushPromises();
    expect(api.put).toHaveBeenCalledWith('/IT-SAMPLE/settings/production', {
      defaultBatchSize: 100,
      qcSampleConsumptionByType: { INSPECTION: false, QUALITY_CHECK: false, METAL_DETECTION: false, WEIGHT_CHECK: true,
        QUALITY_INSPECTION: false, FIRST_ARTICLE: false, FOOD_SAMPLE: false },
    });
    wrapper.unmount();
  });

  it('样品退回带品名、批次、数量，并提交标准原因', async () => {
    consumingTypes = ['WEIGHT_CHECK'];
    rows = [row];
    const wrapper = page();
    await flushPromises();
    await wrapper.get('[data-testid="sample-reverse"]').trigger('click');
    expect(wrapper.text()).toContain('酱鸭（批次 FG-1）2 kg');
    await wrapper.get('[data-testid="sample-close-submit"]').trigger('click');
    await flushPromises();
    expect(api.post).toHaveBeenCalledWith(`${base}/5/reverse`, { reason: '样品已退回' });
    expect(wrapper.find('[data-testid="sample-stock-hint"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('退样成功后保留服务端库存处置提示，直到手动关闭', async () => {
    consumingTypes = ['WEIGHT_CHECK'];
    rows = [row];
    const hint = 'FG-1 已隔离，请在成品报损提交处置审批。';
    api.post.mockImplementationOnce(() => {
      rows = [];
      return ok({ ...row, status: 'REVERSED', stockActionHint: hint });
    });
    const wrapper = page();
    await flushPromises();
    await wrapper.get('[data-testid="sample-reverse"]').trigger('click');
    await wrapper.get('[data-testid="sample-close-submit"]').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="sample-reverse"]').exists()).toBe(false);
    const alert = wrapper.getComponent('[data-testid="sample-stock-hint"]');
    expect(alert.text()).toContain(hint);
    alert.vm.$emit('update:open', false);
    await wrapper.vm.$nextTick();
    expect(wrapper.find('[data-testid="sample-stock-hint"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('登记：选检验记录和待检那一笔，超过可取量不能提交，失败重试用同一个请求标识', async () => {
    const wrapper = mount(RegisterSampleModal, {
      props: { open: true, factoryId: 'IT-SAMPLE', consumingTypes: ['WEIGHT_CHECK'] }, global: { plugins: [i18n], stubs } });
    await flushPromises();
    await wrapper.get('form').trigger('submit');
    await flushPromises();
    wrapper.findAllComponents({ name: 'USelect' })[1].vm.$emit('update:modelValue', '11');
    await flushPromises();
    const source = wrapper.findAllComponents({ name: 'URadioGroup' })[0];
    expect(source.props('items').map((item: { label: string }) => item.label)).toEqual([
      '成品 酱鸭 · FG-1  · 可取 8 kg', '半成品 酱鸭坯 · SEMI-1 （已放行） · 可取 5 kg', '半成品 酱鸭坯 · SEMI-1 （待检第 3 笔） · 可取 5 kg']);
    source.vm.$emit('update:modelValue', 'SEMI_FINISHED|7|PENDING_LOT|3');
    await flushPromises();
    const quantity = wrapper.getComponent({ name: 'UInputNumber' });
    expect(quantity.props('max')).toBe(5);
    quantity.vm.$emit('update:modelValue', 6);
    await wrapper.vm.$nextTick();
    expect(wrapper.get('[data-testid="sample-submit"]').attributes('disabled')).toBeDefined();
    quantity.vm.$emit('update:modelValue', 2);
    await wrapper.vm.$nextTick();

    api.post.mockRejectedValueOnce(new Error('network'));
    await wrapper.get('[data-testid="sample-submit"]').trigger('click');
    await flushPromises();
    expect(wrapper.emitted('registered')).toBeUndefined();
    await wrapper.get('[data-testid="sample-submit"]').trigger('click');
    await flushPromises();
    const [first, second] = api.post.mock.calls;
    expect(first[1]).toEqual({ requestId: expect.any(String), sampleType: 'WEIGHT_CHECK', sourceRecordId: '11',
      stockType: 'SEMI_FINISHED', stockId: '7', stockPortion: 'PENDING_LOT', holdLotId: 3, quantity: 2, unit: 'kg',
      disposition: 'DESTROYED' });
    expect(second[1]).toEqual(first[1]);
    expect(wrapper.emitted('registered')).toHaveLength(1);
    wrapper.unmount();
  });

  it('三种语言的键齐全', () => {
    // 键集合必须完全相同；目录里的书写顺序不是契约（en/it 由导入流程按另一顺序写入）
    const keys = (catalog: object) => Object.keys(catalog).filter(key => /^quality\.(sampleConsumption|disposals)\./.test(key)).sort();
    expect(keys(zh).length).toBeGreaterThan(60);
    expect(keys(en)).toEqual(keys(zh));
    expect(keys(it_)).toEqual(keys(zh));
  });
});
