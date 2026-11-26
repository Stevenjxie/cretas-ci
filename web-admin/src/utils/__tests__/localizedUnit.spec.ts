import { afterEach, describe, expect, it } from 'vitest';
import { i18n, whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { localizedUnit } from '../localizedUnit';
import { displayProductSpecification } from '../productSpecification';
import { displayUnit, formatPriceUnit } from '../unitPricing';

const countLabels = ['个', '只', '件'];

afterEach(() => setExplicitLocale());

describe('localizedUnit', () => {
  it.each([
    ['en-US', ['unit', 'head', 'item'], ['case', 'bag', 'pack', 'bottle', 'box', 'pail']],
    ['it-IT', ['unità', 'capo', 'articolo'], ['cartone', 'sacchetto', 'confezione', 'bottiglia', 'scatola', 'secchio']],
  ] as const)('%s distinguishes all three count labels and translates known packaging', async (locale, counts, packages) => {
    setExplicitLocale(locale);
    await whenLocaleReady();
    expect(new Set(countLabels.map(unit => localizedUnit(unit))).size).toBe(3);
    expect(countLabels.map(unit => localizedUnit(unit))).toEqual(counts);
    expect(countLabels.map(unit => localizedUnit(`pcs:${unit}`))).toEqual(counts);
    expect(['case', '袋', 'pack', '瓶', 'box', '桶'].map(unit => localizedUnit(unit))).toEqual(packages);
    expect(['千克', 'g', 'l', '毫升'].map(unit => localizedUnit(unit))).toEqual(['kg', 'g', 'L', 'mL']);
    expect(localizedUnit('  特制周转袋  ')).toBe('  特制周转袋  ');
    expect(localizedUnit('vendor.pack')).toBe('vendor.pack');
    expect(localizedUnit(null)).toBe('');
    expect(formatPriceUnit('盒')).toBe(`元/${packages[4]}`);
    expect(displayProductSpecification('1kg/pack 10包/箱 3特制包/盒')).toBe(
      `1kg/${packages[2]} 10${packages[2]}/${packages[0]} 3特制包/${packages[4]}`,
    );
  });

  it('zh-CN retains the exact legacy text even when catalog entries differ', async () => {
    setExplicitLocale('zh-CN');
    await whenLocaleReady();
    const original = i18n.global.getLocaleMessage('zh-CN');
    i18n.global.setLocaleMessage('zh-CN', {
      ...original,
      common: { ...original.common, units: { 个: 'unit', 只: 'head', 件: 'item', 盒: 'box' } },
    });
    try {
      const inputs = [...countLabels, 'pcs:只', 'box', 'g', '克', 'ml', '特制周转袋', '', null];
      expect(inputs.map(unit => localizedUnit(unit))).toEqual(inputs.map(displayUnit));
      expect(localizedUnit('box', 'box')).toBe('box');
      expect(localizedUnit('  特制周转袋  ', '  特制周转袋  ')).toBe('  特制周转袋  ');
    } finally {
      i18n.global.setLocaleMessage('zh-CN', original);
    }
  });
});
