import { getPreviewCapacityUnit } from '../capacityUnit';

describe('getPreviewCapacityUnit', () => {
  it.each(['PIECE', 'KG', 'BATCH'])('preserves the server preview code %s', code => {
    expect(getPreviewCapacityUnit(code)).toBe(code);
  });

  it.each(['件', '个', '盒', '袋', '批', 'piece', 'kg', ' 公斤 ', '千克', '斤', '吨'])(
    'does not infer a preview code from the product label %s', label => {
      expect(getPreviewCapacityUnit(label)).toBeNull();
    },
  );

  it.each([undefined, null, ''])('requires a server code when the response value is %s', unit => {
    expect(getPreviewCapacityUnit(unit)).toBeNull();
  });
});
