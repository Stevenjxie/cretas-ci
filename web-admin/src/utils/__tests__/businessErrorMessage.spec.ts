import { describe, expect, it } from 'vitest';
import { businessErrorMessage, MATERIAL_BATCH_ERROR_CODES } from '../businessErrorMessage';

describe('businessErrorMessage', () => {
  it('covers both BOM codes and the complete MaterialBatchStatus family', () => {
    expect(businessErrorMessage('BOM_PACKAGING_REQUIRED', '成品尚未配置任何包材关系', key => key)).toBe(
      'errors.business.bom_packaging_required',
    );
    expect(businessErrorMessage('BOM_SKU_NET_CONTENT_REQUIRED', 'SKU 未配置有效净含量，不能创建或激活 BOM', key => key)).toBe(
      'errors.business.bom_sku_net_content_required',
    );
    expect(MATERIAL_BATCH_ERROR_CODES).toHaveLength(12);
    for (const code of MATERIAL_BATCH_ERROR_CODES) {
      expect(businessErrorMessage(code, null, key => key)).toBe(
        `errors.business.material_batch_${code.slice('MATERIAL_BATCH_'.length).toLowerCase()}`,
      );
    }
  });

  it('keeps a non-canonical server detail and leaves unknown codes unchanged', () => {
    expect(businessErrorMessage('BOM_PACKAGING_REQUIRED', '包材缺失：请先选择食品盒', key => key)).toBe('errors.business.bom_packaging_required');
    expect(businessErrorMessage('MATERIAL_BATCH_EXPIRED', '批次 BT-7 已过期', key => key)).toContain('BT-7');
    expect(businessErrorMessage('NEW_CODE', '未来错误详情', key => key)).toBe('未来错误详情');
  });
});
