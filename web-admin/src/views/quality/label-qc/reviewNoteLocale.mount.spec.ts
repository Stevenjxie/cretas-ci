import { afterEach, expect, it, vi } from 'vitest';
import { flushPromises, shallowMount } from '@vue/test-utils';
import type { LabelQcTaskDetail } from '@/api/labelQc';
import { getLabelQcPhotoImageBlob } from '@/api/labelQc';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import Workbench from './LabelQcReviewWorkbench.vue';

vi.mock('@/api/labelQc', () => ({
  getLabelQcPhotoImageBlob: vi.fn().mockRejectedValue(new Error('Fixture has no image file')),
}));

const detail: LabelQcTaskDetail = {
  task: {
    id: 'task-1', productTypeId: 'product-1', skuCode: 'SKU-1', skuName: 'Sample',
    batchNumber: 'LOT-1', productionDate: '2026-11-24', createdBy: 1,
    status: 'NEEDS_REVIEW', version: 1, photoCount: 1, aiCandidateCount: 1,
    finalDefectCount: 0, archived: false, trainingStatus: 'PENDING',
    createdAt: '2026-11-24T01:00:00', updatedAt: '2026-11-24T01:00:00',
  },
  photos: [{
    id: 'photo-1', attachmentId: 'image-1', orderIndex: 0, imageWidth: 640, imageHeight: 480,
    status: 'NEEDS_REVIEW',
    annotations: [{ id: 'annotation-1', source: 'AI', aiLabel: 'MISSING_WHITE_LABEL',
      bbox: { xMin: 0.1, yMin: 0.1, xMax: 0.2, yMax: 0.2 } }],
  }],
};

afterEach(() => setExplicitLocale('zh-CN'));

it('renders the default rejection note in Italian and emits the original Chinese note', async () => {
  await loadLocaleModule('quality');
  setExplicitLocale('it-IT');
  const page = shallowMount(Workbench, {
    props: { factoryId: 'F-1', detail: { ...detail, photos: [
      { ...detail.photos[0]!, imageUrl: 'https://example.invalid/photo-1?signed=yes' },
    ] }, canReview: true, submitting: false, retrying: false },
    global: { stubs: { CompatInput: { props: ['modelValue'], template: '<input :value="modelValue" />' } } },
  });
  expect(page.findAll('[aria-label]').map((node) => node.attributes('aria-label')))
    .toContain('Foto 1, In attesa di conferma');
  const vm = page.vm as unknown as {
    selectedKey: string | null;
    rejectAiCandidate: () => void;
    confirmCurrentPhoto: () => void;
    submitReview: () => void;
  };
  vm.selectedKey = 'annotation-1';
  vm.rejectAiCandidate();
  await flushPromises();
  vm.selectedKey = 'annotation-1';
  await flushPromises();
  expect((page.get('input.review-note').element as HTMLInputElement).value)
    .toBe("Revisione manuale: anomalia segnalata dall'AI esclusa");
  vm.confirmCurrentPhoto();
  vm.submitReview();
  expect(page.emitted('submit')?.[0]?.[0]).toMatchObject({
    photos: [{ photoId: 'photo-1', annotations: [{ annotationId: 'annotation-1', label: 'NO_DEFECT', notes: '人工复核：AI 疑点不成立' }] }],
  });
  page.unmount();
});

it('fetches a newly signed photo through the proxy when a rail thumbnail expires', async () => {
  const expired = 'https://example.invalid/photo-2?sig=expired';
  const blob = new Blob(['image'], { type: 'image/jpeg' });
  const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:refreshed-photo');
  const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
  const imageApi = vi.mocked(getLabelQcPhotoImageBlob);
  imageApi.mockClear();
  imageApi.mockResolvedValueOnce(blob);
  const page = shallowMount(Workbench, {
    props: {
      factoryId: 'F-1',
      detail: { ...detail, photos: [...detail.photos, { ...detail.photos[0]!, id: 'photo-2', orderIndex: 1, imageUrl: expired }] },
      canReview: true, submitting: false, retrying: false,
    },
  });
  try {
    const thumbnail = page.get('.photo-rail img');
    expect(thumbnail.attributes('src')).toBe(expired);
    await thumbnail.trigger('error');
    await flushPromises();
    expect(imageApi).toHaveBeenCalledWith('F-1', 'photo-2');
    expect(thumbnail.attributes('src')).toBe('blob:refreshed-photo');
    await thumbnail.trigger('error');
    expect(imageApi.mock.calls.filter(([, id]) => id === 'photo-2')).toHaveLength(1);
  } finally {
    page.unmount();
    expect(revokeUrl).toHaveBeenCalledWith('blob:refreshed-photo');
    createUrl.mockRestore();
    revokeUrl.mockRestore();
  }
});

it('marks an unavailable photo and still opens the next photo in the review workbench', async () => {
  await loadLocaleModule('quality');
  setExplicitLocale('en-US');
  const signedUrl = 'https://example.invalid/photo-2?signed=yes';
  const imageApi = vi.mocked(getLabelQcPhotoImageBlob);
  imageApi.mockClear();
  const page = shallowMount(Workbench, {
    props: {
      factoryId: 'F-1',
      detail: { ...detail, photos: [
        { ...detail.photos[0]!, imageUrl: null },
        { ...detail.photos[0]!, id: 'photo-2', orderIndex: 1, imageUrl: signedUrl },
      ] },
      canReview: true, submitting: false, retrying: false,
    },
  });
  await flushPromises();
  const photos = page.findAll('.photo-thumb');
  expect(photos).toHaveLength(2);
  expect(photos[0]!.text()).toContain('Photo unavailable');
  expect(page.get('.image-load-error').text()).toContain('This photo has no accessible address.');
  expect(imageApi).not.toHaveBeenCalled();
  expect(photos[1]!.get('img').attributes('src')).toBe(signedUrl);
  expect(page.get('.whole-confirm').attributes()).toHaveProperty('disabled');
  expect(page.get('.whole-normal').attributes()).toHaveProperty('disabled');
  expect(page.get('.next').attributes()).not.toHaveProperty('disabled');

  await page.get('.next').trigger('click');
  await flushPromises();
  expect(imageApi).toHaveBeenCalledWith('F-1', 'photo-2');
  expect(page.get('img[data-photo-id="photo-2"]').attributes('src')).toBe(signedUrl);
});
