import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus, { ElMessage } from 'element-plus';
import { readFileSync } from 'node:fs';
import InvoicePdfDownload from '../InvoicePdfDownload.vue';
import { get } from '@/api/request';
vi.mock('@/api/request', () => ({ get: vi.fn() }));
const target = { opener: {}, location: { href: '' }, close: vi.fn() };
const open = () => mount(InvoicePdfDownload, { props: { factoryId: 'TEST-A', invoiceId: 'INV-1', fileName: 'test.pdf' }, global: { plugins: [ElementPlus] } });
beforeEach(() => {
  vi.restoreAllMocks(); vi.mocked(get).mockReset(); target.location.href = ''; target.close.mockReset();
  vi.spyOn(window, 'open').mockReturnValue(target as unknown as Window);
  vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: vi.fn() }));
  vi.mocked(get).mockResolvedValue({ success: true, data: { url: 'https://example.invalid/fresh.pdf' } });
});
describe('private issued invoice PDF download', () => {
  it('gets an authorized fresh link on every click, without exposing a stored raw href', async () => {
    const w = open(); expect(w.text()).toContain('test.pdf'); expect(w.find('a[href]').exists()).toBe(false);
    await w.get('button').trigger('click'); await flushPromises();
    expect(get).toHaveBeenCalledWith('/TEST-A/finance/invoices/INV-1/download-url');
    expect(target.location.href).toBe('https://example.invalid/fresh.pdf'); expect(target.opener).toBeNull();
    await w.get('button').trigger('click'); await flushPromises(); expect(get).toHaveBeenCalledTimes(2); w.unmount();
  });
  it('closes a denied download and permits retry', async () => {
    vi.mocked(get).mockRejectedValueOnce(new Error('forbidden'));
    const w = open(); await w.get('button').trigger('click'); await flushPromises();
    expect(target.close).toHaveBeenCalledOnce(); expect(target.location.href).toBe(''); expect(ElMessage.error).toHaveBeenCalled();
    await w.get('button').trigger('click'); await flushPromises(); expect(target.location.href).toContain('fresh.pdf'); w.unmount();
  });
  it('reports a blocked popup without requesting a link', async () => {
    vi.mocked(window.open).mockReturnValue(null); const w = open(); await w.get('button').trigger('click');
    expect(get).not.toHaveBeenCalled(); expect(ElMessage.error).toHaveBeenCalled(); w.unmount();
  });
  it('rejects an empty link', async () => {
    vi.mocked(get).mockResolvedValue({ success: true, data: { url: '' } }); const w = open();
    await w.get('button').trigger('click'); await flushPromises(); expect(target.close).toHaveBeenCalledOnce(); expect(target.location.href).toBe(''); w.unmount();
  });
  it('previews the signed F006 invoice in the dialog without opening a popup', async () => {
    const wrapper = open();
    try {
      await wrapper.setProps({ factoryId: 'F006' });
      await wrapper.findAll('button')[1].trigger('click');
      await flushPromises();
      expect(get).toHaveBeenCalledExactlyOnceWith('/F006/finance/invoices/INV-1/download-url');
      expect(wrapper.get('iframe').attributes('src')).toBe('https://example.invalid/fresh.pdf');
      expect(window.open).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  });
  it('discards a link if factory context changes while the request is pending', async () => {
    let finish: (v: { success: boolean; data: { url: string } }) => void = () => {};
    vi.mocked(get).mockImplementation(() => new Promise(resolve => { finish = resolve; }));
    const w = open(); await w.get('button').trigger('click'); await w.setProps({ factoryId: 'TEST-B' });
    finish({ success: true, data: { url: 'https://example.invalid/old.pdf' } }); await flushPromises();
    expect(target.close).toHaveBeenCalledOnce(); expect(target.location.href).toBe(''); w.unmount();
  });
  it('mounts the protected downloader in both real invoice entry points', () => {
    // 销售订单详情、财务发票列表都已迁到 UTable, 行变量是 row.original (Nuxt UI 的行对象)
    for (const [path, row] of [['../../../views/sales/orders/detail.vue', 'row.original'], ['../../../views/finance/invoices/list.vue', 'row.original']]) {
      const source = readFileSync(new URL(path, import.meta.url), 'utf8');
      expect(source).toContain(`<InvoicePdfDownload v-if="${row}.invoicePdfUrl" :factory-id="factoryId" :invoice-id="${row}.id" :file-name="${row}.invoiceFileName" />`);
      expect(source).not.toContain(':href="row.invoicePdfUrl"');
      expect(source).not.toContain(':href="row.original.invoicePdfUrl"');
    }
  });
});
