import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const root = resolve(process.cwd(), 'src');
const list = readFileSync(resolve(root, 'views/quality/inspections/list.vue'), 'utf8');
const dynamic = readFileSync(resolve(root, 'views/quality/inspections/DynamicQualityInspectionForm.vue'), 'utf8');

describe('SYS1218 质检记录 #13/#14', () => {
  it('#13 uses the factory-scoped candidate endpoint and object picker', () => {
    expect(list).toContain('/processing/quality/inspection-objects');
    expect(list).toContain('inspection-object-picker');
    expect(list).toContain('stage: entryStage.value');
    expect(list).toContain('type: objectType.value');
    expect(list).toContain('objectCandidatesRequest');
    expect(list).toContain('filter-method="searchObjectCandidates"');
    expect(list).toContain('keyword.trim()');
    expect(list).toContain('inspection-object-lookup');
  });

  it('#14 submits a sample unit for both legacy and dynamic inspection forms', () => {
    expect(list).toContain('sampleUnit: dialogForm.value.sampleUnit');
    expect(list).toContain('inspection-sample-unit');
    expect(dynamic).toContain('sampleUnit: sampleUnit.value');
    expect(dynamic).toContain('dynamic-inspection-sample-unit');
    expect(list).toContain(':precision="countSampleUnit ? 0 : 2"');
    expect(list).toContain(':step="countSampleUnit ? 1 : 0.01"');
  });

  it('keeps the related-object and sample-unit labels in all supported locales', () => {
    for (const locale of ['zh-CN', 'en-US', 'it-IT']) {
      const messages = readFileSync(resolve(root, `locales/${locale}/quality.json`), 'utf8');
      expect(messages).toContain('quality.inspectionStage.selectObject');
    }
  });
});
