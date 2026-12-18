import { expect, it, vi } from 'vitest';

const post = vi.fn();
vi.mock('./request', () => ({ post }));

it('submits only indexed line identities and selected purchase specs', async () => {
  post.mockResolvedValueOnce({ success: true, data: { id: 'po-1' } });
  const { convertToPO } = await import('./purchaseRequisition');
  await convertToPO('F006', 'req-1', 'supplier-1', [
    { itemIndex: 0, materialTypeId: 'M1', purchasePackagingSpecId: 'spec-1' },
    { itemIndex: 2, materialTypeId: 'M1', purchasePackagingSpecId: 'spec-2' },
  ]);
  expect(post).toHaveBeenCalledWith(
    '/F006/purchase-requisitions/req-1/convert-to-po',
    {
      supplierId: 'supplier-1',
      itemSelections: [
        { itemIndex: 0, materialTypeId: 'M1', purchasePackagingSpecId: 'spec-1' },
        { itemIndex: 2, materialTypeId: 'M1', purchasePackagingSpecId: 'spec-2' },
      ],
    },
  );
});
