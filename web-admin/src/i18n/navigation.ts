import { i18n } from './index';
import { defaultLocale } from './preferences';
import type { LocaleMessages } from './catalog.mjs';

const { nav } = i18n.global.getLocaleMessage(defaultLocale) as LocaleMessages;
const menu = typeof nav === 'object' && typeof nav.menu === 'object' ? nav.menu : {};
const menuKeys = new Map(Object.entries(menu).map(([key, label]) => [label, `nav.menu.${key}`]));
export const systemRuntimeLogTitle = `${menu.system_operations} · ${menu.activity_logs}`;

export function navigationLabel(title: string): string {
  if (title === systemRuntimeLogTitle) {
    return `${i18n.global.t('nav.menu.system_operations')} · ${i18n.global.t('nav.menu.activity_logs')}`;
  }
  const key = menuKeys.get(title);
  return key ? i18n.global.t(key) : title;
}

export const translateNavigation = i18n.global.t;
