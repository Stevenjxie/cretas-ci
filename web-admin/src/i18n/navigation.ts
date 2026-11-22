import { i18n } from './index';
import { defaultLocale } from './preferences';
import type { LocaleMessages } from './catalog.mjs';

const { nav } = i18n.global.getLocaleMessage(defaultLocale) as LocaleMessages;
const menu = typeof nav === 'object' && typeof nav.menu === 'object' ? nav.menu : {};
const menuKeys = new Map(Object.entries(menu).map(([key, label]) => [label, `nav.menu.${key}`]));

export function navigationLabel(title: string): string {
  const key = menuKeys.get(title);
  return key ? i18n.global.t(key) : title;
}

export const translateNavigation = i18n.global.t;
