import i18next from 'i18next';
import { intlLocale } from './locales';

export const getIntlLocale = (): string => intlLocale(i18next.resolvedLanguage);
