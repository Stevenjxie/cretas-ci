import { i18n } from './index';
import { defaultLocale } from './preferences';
import type { LocaleMessages } from './catalog.mjs';

const { nav } = i18n.global.getLocaleMessage(defaultLocale) as LocaleMessages;
const menu = typeof nav === 'object' && typeof nav.menu === 'object' ? nav.menu : {};
const menuKeys = new Map(Object.entries(menu).map(([key, label]) => [label, `nav.menu.${key}`]));
export function menuTitle(key: string): string {
  const title = menu[key];
  if (typeof title !== 'string') throw new Error(`Missing nav.menu.${key}`);
  return title;
}
export const systemRuntimeLogTitle = `${menu.system_operations} · ${menu.activity_logs}`;
const productCostLabel = menu.cost_by_product;
if (typeof productCostLabel !== 'string') throw new Error('Missing nav.menu.cost_by_product');
export const productCostTitle: string = productCostLabel;
const costSummaryLabel = menu.cost_summary;
if (typeof costSummaryLabel !== 'string') throw new Error('Missing nav.menu.cost_summary');
export const costSummaryTitle: string = costSummaryLabel;
const shortageLabel = menu.material_shortages;
if (typeof shortageLabel !== 'string') throw new Error('Missing nav.menu.material_shortages');
export const shortageTitle: string = shortageLabel;

export function navigationLabel(title: string): string {
  if (title === systemRuntimeLogTitle) {
    return `${i18n.global.t('nav.menu.system_operations')} · ${i18n.global.t('nav.menu.activity_logs')}`;
  }
  const key = menuKeys.get(title);
  return key ? i18n.global.t(key) : title;
}

export const translateNavigation = i18n.global.t;
