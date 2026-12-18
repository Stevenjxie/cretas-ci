import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { compileStyle, parse } from '@vue/compiler-sfc';
import { describe, expect, it } from 'vitest';

const filename = resolve('src/views/procurement/orders/list.vue');
const { descriptor } = parse(readFileSync(filename, 'utf8'), { filename });
const style = descriptor.styles.find(block => block.scoped)!;
const compiled = compileStyle({
  filename, id: 'data-v-order', source: style.content, scoped: true, preprocessLang: 'scss',
});

describe('purchase order table layout', () => {
  it('uses the same left inset for the detail header and editable rows', () => {
    expect(compiled.code).toMatch(/\.item-header\[data-v-order\],\s*\.item-block\[data-v-order\]\s*\{\s*border-left: 2px solid transparent;\s*padding-left: 8px;/);
  });

  it('allows supplier names to wrap even for an unbroken identifier', () => {
    const slot = descriptor.template!.content.split('#supplierName-cell')[1].split('</template>')[0];
    expect(slot).toContain('supplier-name');
    expect(slot).not.toContain('truncate');
    expect(compiled.errors).toEqual([]);
    const rule = compiled.code.match(/\.supplier-name\[data-v-order\]\s*\{([^}]+)\}/)?.[1];
    expect(rule).toContain('white-space: normal');
    expect(rule).toContain('overflow-wrap: anywhere');
  });

  it('targets the rendered Nuxt table from the native wrapper and covers pinned cells', () => {
    expect(compiled.code).toContain('.page-wrapper[data-v-order] .purchase-table td[data-pinned="right"]');
    expect(compiled.code).toMatch(/\.page-wrapper\[data-v-order\] \.purchase-table th,\s*\.item-header\[data-v-order\]\s*\{\s*font-size: var\(--cs-font-small\);\s*font-weight: 500;/);
    expect(compiled.code).toContain('.page-wrapper[data-v-order] .purchase-table th button');
    expect(compiled.code).toContain('background-color: var(--cs-surface)');
  });
});
