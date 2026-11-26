import { describe, expect, it, vi, afterEach, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus, { ElImage, ElImageViewer } from 'element-plus';
import AttachmentList from './AttachmentList.vue';
import { getAttachmentDownloadUrl, listAttachments, type Attachment } from '@/api/attachment';

vi.mock('@/api/attachment', () => ({
  listAttachments: vi.fn(),
  deleteAttachment: vi.fn(),
  getAttachmentDownloadUrl: vi.fn(),
}));
const signedUrl = 'https://example.invalid/receipt?sig=fresh';
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getAttachmentDownloadUrl).mockResolvedValue({ success: true, data: { url: signedUrl } });
});
afterEach(() => vi.restoreAllMocks());

function attachment(fileName: string, fileType: string): Attachment {
  return { id:'A1', factoryId:'F1', entityType:'PURCHASE_RECEIPT', entityId:'R1',
    fileName, fileType, fileUrl:'https://example.invalid/receipt', fileSize:1292,
    fileCategory:'PHOTO', fileStorage:'OSS', uploadedBy:2,
    uploadedAt:'2026-10-16T17:42:00', uploadSource:'WEB' };
}

describe('receipt attachment preview', () => {
  it.each(['application/pdf', 'application/octet-stream', ''])('opens PHOTO-category PDF as a document (%s)', async fileType => {
    const att=attachment('receipt.PDF',fileType);
    vi.mocked(listAttachments).mockResolvedValue({ success:true, data:[att] });
    const wrapper=mount(AttachmentList,{props:{entityType:'PURCHASE_RECEIPT',entityId:'R1',factoryId:'F1',readonly:true},global:{plugins:[ElementPlus]}});
    await flushPromises();
    expect(wrapper.findComponent(ElImage).exists()).toBe(false);
    expect(wrapper.get('.thumb-icon').text()).toBe('PDF');
    await wrapper.get('.att-thumb').trigger('click');
    await flushPromises();
    expect(wrapper.get('a[target="_blank"]').attributes('href')).toBe(signedUrl);
    expect(wrapper.findComponent(ElImage).exists()).toBe(false);
    expect(wrapper.emitted('countChange')).toEqual([[1]]);
    wrapper.unmount();
  });

  it('keeps image preview and its actual source for PHOTO PNG', async () => {
    const att=attachment('receipt.png','image/png');
    vi.mocked(listAttachments).mockResolvedValue({ success:true, data:[att] });
    const open=vi.spyOn(window,'open').mockReturnValue(null);
    const wrapper=mount(AttachmentList,{props:{entityType:'PURCHASE_RECEIPT',entityId:'R1',factoryId:'F1'},global:{plugins:[ElementPlus]}});
    await flushPromises();
    expect(wrapper.findComponent(ElImage).exists()).toBe(false);
    await wrapper.get('.att-thumb').trigger('click');
    await flushPromises();
    expect(wrapper.findComponent(ElImage).props('src')).toBe(signedUrl);
    expect(open).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('signs only the selected attachment, after opening it', async () => {
    const att = attachment('receipt.png', 'image/png');
    vi.mocked(listAttachments).mockResolvedValue({ success: true, data: [att] });
    vi.mocked(getAttachmentDownloadUrl).mockResolvedValue({
      success: true,
      data: { url: 'https://example.invalid/receipt?sig=fresh' },
    });
    const wrapper = mount(AttachmentList, {
      props: { entityType: 'PURCHASE_RECEIPT', entityId: 'R1', factoryId: 'F1' },
      global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    expect(getAttachmentDownloadUrl).not.toHaveBeenCalled();
    expect(wrapper.find('[src]').exists()).toBe(false);
    await wrapper.get('.att-thumb').trigger('click');
    await flushPromises();
    expect(getAttachmentDownloadUrl).toHaveBeenCalledWith('A1', 'F1');
    expect(wrapper.emitted('countChange')).toEqual([[1]]);
    wrapper.unmount();
  });

  it('loads a persisted customer receipt thumbnail again on reopen', async () => {
    const att: Attachment = { ...attachment('receipt.png', 'image/png'), entityType: 'CUSTOMER_SUPPLIED_RECEIPT' };
    vi.mocked(listAttachments).mockResolvedValue({ success: true, data: [att] });
    vi.mocked(getAttachmentDownloadUrl)
      .mockResolvedValueOnce({ success: true, data: { url: signedUrl } })
      .mockResolvedValueOnce({ success: true, data: { url: 'https://example.invalid/reopened.png?sig=new' } });
    const openList = () => mount(AttachmentList, {
      props: { entityType: att.entityType, entityId: att.entityId, factoryId: att.factoryId },
      global: { plugins: [ElementPlus] },
    });
    const first = openList();
    await flushPromises();
    expect(first.get('.att-thumb img').attributes('src')).toBe(signedUrl);
    first.unmount();
    const reopened = openList();
    await flushPromises();
    expect(reopened.get('.att-thumb img').attributes('src')).toContain('reopened.png?sig=new');
    expect(getAttachmentDownloadUrl).toHaveBeenNthCalledWith(2, att.id, att.factoryId);
    reopened.unmount();
  });

  it('re-signs an expired image when zooming and retries a failed display once', async () => {
    const clock = vi.spyOn(Date, 'now');
    const start = Date.now();
    clock.mockReturnValue(start);
    const att = attachment('receipt.png', 'image/png');
    vi.mocked(listAttachments).mockResolvedValue({ success: true, data: [att] });
    const url = (sig: string) => `https://example.invalid/receipt.png?sig=${sig}`;
    vi.mocked(getAttachmentDownloadUrl)
      .mockResolvedValueOnce({ success: true, data: { url: url('first') } })
      .mockResolvedValueOnce({ success: true, data: { url: url('zoom') } })
      .mockResolvedValueOnce({ success: true, data: { url: url('retry') } });
    const wrapper = mount(AttachmentList, {
      props: { entityType: 'PURCHASE_RECEIPT', entityId: 'R1', factoryId: 'F1' },
      global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    await wrapper.get('.att-thumb').trigger('click');
    await flushPromises();
    const preview = wrapper.findComponent(ElImage);
    clock.mockReturnValue(start + 301_000);
    await wrapper.get('.image-zoom').trigger('click');
    await flushPromises();
    expect(wrapper.findComponent(ElImageViewer).props('urlList')).toEqual([url('zoom')]);
    preview.vm.$emit('error', new Event('error'));
    await flushPromises();
    expect(preview.props('src')).toBe(url('retry'));
    preview.vm.$emit('error', new Event('error'));
    await flushPromises();
    expect(getAttachmentDownloadUrl).toHaveBeenCalledTimes(3);
    expect(wrapper.findComponent(ElImage).exists()).toBe(false);
    wrapper.unmount();
  });

  it('shows the historical attachment message and preserves the list', async () => {
    vi.mocked(listAttachments).mockResolvedValue({ success: true, data: [attachment('receipt.png', 'image/png')] });
    vi.mocked(getAttachmentDownloadUrl).mockRejectedValue(new Error('历史附件暂时打不开'));
    const wrapper = mount(AttachmentList, {
      props: { entityType: 'PURCHASE_RECEIPT', entityId: 'R1', factoryId: 'F1' },
      global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    await wrapper.get('.att-thumb').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('历史附件暂时打不开');
    expect(wrapper.findComponent(ElImage).exists()).toBe(false);
    expect(wrapper.get('.att-name').text()).toBe('receipt.png');
    wrapper.unmount();
  });
});
