import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const source = readFileSync(resolve(__dirname, '../SupplierDetailDrawer.vue'), 'utf8');

describe('供应原料关系：原料参考价、规格换算与自动命名', () => {
  it('选择物料后展示原料档案参考价，并明确不会自动带入供应关系价格', () => {
    expect(source).toContain('relationMaterial?.materialReferencePrice != null');
    expect(source).toContain("t('supplier.referencePrice.description')");
    expect(source).toContain('materialReferencePriceUnit');
  });

  it('采购规格表单先展示包装单位和换算系数，再展示自动生成的规格名称', () => {
    const packageUnit = source.indexOf('label="采购包装单位"');
    const factor = source.indexOf('label="换算系数"');
    const generatedName = source.indexOf('根据换算系数、库存单位和采购包装单位自动生成');
    expect(packageUnit).toBeGreaterThan(-1);
    expect(factor).toBeGreaterThan(packageUnit);
    expect(generatedName).toBeGreaterThan(factor);
    expect(source).toContain('function generatedSpecName(');
  });

  it('规格报价由供应关系含税价乘换算系数计算，且输入框只读', () => {
    expect(source).toContain('const inlineSpecQuotedPrice = computed');
    expect(source).toContain('base * factor');
    expect(source).toContain(':model-value="inlineSpecQuotedPrice"');
    expect(source).toContain('@update:model-value="onInlineSpecShapeChange"');
  });
});
