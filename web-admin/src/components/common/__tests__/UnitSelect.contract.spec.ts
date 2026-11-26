import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { useT } from '@/i18n-pilot/useT';
import UnitSelect from '../UnitSelect.vue';

const source = readFileSync(resolve(import.meta.dirname, '../UnitSelect.vue'), 'utf8');
const apiSource = readFileSync(resolve(import.meta.dirname, '../../../api/systemUnits.ts'), 'utf8');
const productSource = readFileSync(resolve(import.meta.dirname, '../../../views/system/products/index.vue'), 'utf8');
const processSource = readFileSync(resolve(import.meta.dirname, '../../../views/system/work-processes/index.vue'), 'utf8');

describe('shared UnitSelect contract', () => {
  it('compiles as a Vue component', () => {
    expect(UnitSelect).toBeTruthy();
  });

  it('offers dictionary-backed create-first behavior without allow-create ghost values', () => {
    const { zh } = useT();
    expect(apiSource).toContain('/system-config/units');
    expect(source).toContain("localize('common.unitselect.text_765bb9ec4fd0', { name: query.trim() })");
    expect(zh('common.unitselect.text_765bb9ec4fd0', { name: 'X' })).toBe('＋ 新增单位「X」');
    expect(source).toContain('findDuplicateUnit(units.value, [form.unitName, form.unitSymbol])');
    expect(source).toContain('form.unitCode = generatedUnitCode(form.unitName.trim())');
    expect(source).toContain("localize('common.unitselect.text_9c5050f9d618')");
    expect(zh('common.unitselect.text_9c5050f9d618')).toBe('单位代码由系统自动生成；名称、符号或别名重复时，将直接选择已有单位。');
    expect(source).not.toContain('<el-form-item label="单位代码"');
    expect(source).toContain("localize('common.unitselect.text_eee33291914b')");
    expect(zh('common.unitselect.text_eee33291914b')).toBe('创建并选中');
    expect(source).toContain('await loadUnits();');
    expect(source.match(/ElMessage\.warning\(localize\('common\.unitselect\.text_fb30143c63a8', \{ name: duplicate\.unitName \}\)\)/g)).toHaveLength(2);
    expect(zh('common.unitselect.text_fb30143c63a8', { name: 'X' })).toBe('单位已存在，已选择「X」');
    expect(source).not.toContain('allow-create');
  });

  it('is shared by SKU while work-process master data no longer owns port units', () => {
    expect(productSource).toContain('<UnitSelect');
    expect(productSource).toContain('label="基础规格"');
    expect(productSource).toContain('placeholder="选择销售单位"');
    expect(productSource).toContain(':show-symbol="false"');
    expect(productSource).toContain("每 1 {{ localizedUnit(formData.unit) || '销售单位' }}");
    expect(processSource).not.toContain('<UnitSelect');
    expect(processSource).not.toContain('label="投入单位"');
    expect(processSource).not.toContain('label="产出单位"');
  });

  it('never emits the historic display label as part of the canonical unit code', () => {
    expect(apiSource).toContain("{ unitCode: '个', unitName: '个'");
    expect(apiSource).toContain("{ unitCode: '只', unitName: '只'");
    expect(apiSource).not.toContain("unitCode: 'pcs:只'");
    expect(source).toContain('canonicalSystemUnitCode(current?.unitCode || props.modelValue)');
    expect(source).toContain('canonicalSystemUnitCode(findDuplicateUnit(activeUnits.value, [value])?.unitCode || value)');
  });

  it('can consume a caller-filtered authoritative option set without free text', () => {
    expect(source).toContain('options?: SystemUnit[] | null');
    expect(source).toContain('const sourceUnits = computed(() => props.options ?? units.value)');
    expect(source).toContain('if (props.options !== null) return');
    expect(source).not.toContain('allow-create');
  });
});
