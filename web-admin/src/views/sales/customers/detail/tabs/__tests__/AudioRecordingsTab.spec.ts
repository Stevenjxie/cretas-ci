import { flushPromises, mount } from '@vue/test-utils';
import { ElButton, ElCard, ElTag, ElTimeline, ElTimelineItem } from 'element-plus';
import { createPinia, setActivePinia } from 'pinia';
import { expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import AudioRecordingsTab from '../AudioRecordingsTab.vue';

vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/i18n-pilot/useT', () => ({
  useT: () => ({ t: (key: string) => key }),
}));

it('labels historical placeholders and new untranscribed audio while showing a real transcript', async () => {
  const pinia = createPinia();
  setActivePinia(pinia);
  useAuthStore().user = {
    id: 1, username: 'QA-user', email: '', createdAt: '', updatedAt: '', isActive: true,
    userType: 'factory', factoryUser: { factoryId: 'F006', role: 'factory_super_admin', permissions: [] },
  };
  const base = {
    factoryId: 'F006', customerId: 'QA-C1', callType: 'OUTGOING', createdBy: 1,
    callTime: '2026-11-26T10:00:00', audioOssUrl: 'https://example.test/recording.mp3',
  };
  vi.mocked(get).mockResolvedValueOnce({
    success: true,
    data: {
      totalElements: 4, totalPages: 1, count: 4,
      content: [
        { ...base, id: 1, transcriptStatus: 'SUCCESS', transcriptText: '[Sprint 6 W2-C-2 转写 stub] 录音已上传至 OSS' },
        { ...base, id: 2, transcriptStatus: 'FAILED' },
        { ...base, id: 3, transcriptStatus: 'SUCCESS', transcriptText: 'Please call again on Monday.' },
        { ...base, id: 4, callType: 'MISSED', audioOssUrl: undefined },
      ],
    },
  });
  const wrapper = mount(AudioRecordingsTab, {
    props: { customerId: 'QA-C1', customer: null },
    global: {
      plugins: [pinia],
      components: { ElButton, ElCard, ElTag, ElTimeline, ElTimelineItem },
      stubs: { PrivateFilePreview: true, ElPagination: true, ElDialog: true, ElSkeleton: true },
    },
  });
  await flushPromises();
  expect(get).toHaveBeenCalledWith('/F006/customer/QA-C1/call-record', { params: { page: 0, size: 20 } });
  expect(wrapper.findAll('.transcript-failed').map(row => row.text())).toEqual([
    expect.stringContaining('common.attachmentlist.notTranscribed'),
    expect.stringContaining('common.attachmentlist.notTranscribed'),
  ]);
  expect(wrapper.findAll('.transcript-text').map(row => row.text())).toEqual(['Please call again on Monday.']);
  expect(wrapper.findAll('.audio-block')).toHaveLength(3);
  wrapper.unmount();
});
