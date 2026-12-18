import { businessErrorMessage, MATERIAL_BATCH_ERROR_CODES } from '../../utils/businessErrorMessage';

describe('business error mapping', () => {
  it('maps both BOM codes and all MaterialBatchStatus codes', () => {
    expect(businessErrorMessage('BOM_PACKAGING_REQUIRED', '成品尚未配置任何包材关系', key => key)).toBe(
      'errors:business.bomPackagingRequired',
    );
    expect(businessErrorMessage('BOM_SKU_NET_CONTENT_REQUIRED', null, key => key)).toBe(
      'errors:business.bomSkuNetContentRequired',
    );
    expect(MATERIAL_BATCH_ERROR_CODES).toHaveLength(12);
    expect(businessErrorMessage('MATERIAL_BATCH_DEFECTIVE', null, key => key)).toBe(
      'errors:business.materialBatch.defective',
    );
  });

  it('preserves useful details and falls back for unknown transport codes', () => {
    expect(businessErrorMessage('MATERIAL_BATCH_EXPIRED', '批次 BT-7 已过期', key => key)).toContain('BT-7');
    expect(businessErrorMessage('UNMAPPED', '原始详情', key => key)).toBe('原始详情');
  });
});
