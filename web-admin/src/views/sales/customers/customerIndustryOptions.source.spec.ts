import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const source = readFileSync(resolve(__dirname, 'list.vue'), 'utf8');

describe('customer industry options', () => {
  it('uses saved customer values and allows a new value instead of an invalid settings route', () => {
    expect(source).toContain("CUSTOMER_INDUSTRY_CATEGORY = 'CUSTOMER_INDUSTRY'");
    expect(source).toContain('listEnums(factoryId.value, CUSTOMER_INDUSTRY_CATEGORY)');
    expect(source).toContain('resolveEnum(factoryId.value, CUSTOMER_INDUSTRY_CATEGORY)');
    expect(source).toContain(':allow-create="canManageIndustry"');
    expect(source).not.toContain('to="/system/settings"');
  });

  it('allows only the backend-authorized roles to create or toggle options', () => {
    expect(source).toContain("['factory_super_admin', 'permission_admin']");
    expect(source).toContain('createEnum(factoryId.value');
    expect(source).toContain('updateEnum(factoryId.value');
    expect(source).toContain('option.enabled');
  });

  it('keeps a disabled historical value only while editing', () => {
    expect(source).toContain("dialogMode.value !== 'add'");
    expect(source).toContain('sales.customer_industry.legacy');
    expect(source).toContain('same-label dictionary row');
  });
});
