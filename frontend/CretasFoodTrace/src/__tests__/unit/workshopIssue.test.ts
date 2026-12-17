import { mergeIssueLines, availableLots } from '../../screens/workshop-supervisor/batches/workshopIssue';

const bag = { materialTypeId: 'bag', materialName: 'Bag', standardQuantity: 1, unit: 'pc' };
const raw = { ...bag, materialTypeId: 'raw', standardQuantity: null, unit: 'kg' };
it('shows the pinned recipe before any issue, preserving unknown requirements', () => {
  expect(mergeIssueLines([raw, bag], 2, [])).toMatchObject([
    { materialTypeId: 'raw', planned: null, consumed: 0, remaining: null },
    { materialTypeId: 'bag', planned: 2, consumed: 0, remaining: 2 },
  ]);
});
it('joins on ID and unit, counts each issue once and never offers negative remaining', () => {
  const issued = { materialTypeId: 'bag', unit: 'pc', quantity: 1 };
  expect(mergeIssueLines([bag, bag, raw], 2, [issued, issued, { ...issued, quantity: 3 }]))
    .toMatchObject([{ planned: 4, consumed: 5, remaining: 0 }, { consumed: 0 }]);
});
it('keeps server FEFO order and excludes unavailable, expired and unrelated lots', () => {
  const lot = { id: 'z', materialTypeId: 'bag', batchNumber: 'Z', status: 'AVAILABLE', currentQuantity: 5, quantityUnit: 'pc' };
  expect(availableLots([lot, { ...lot, status: 'RESERVED' }, { ...lot, currentQuantity: 0 },
    { ...lot, materialTypeId: 'raw' }, { ...lot, expireDate: '2000-01-01' },
    { ...lot, id: 'a' }], bag, '2026-12-17').map(x => x.id)).toEqual(['z', 'a']);
});
