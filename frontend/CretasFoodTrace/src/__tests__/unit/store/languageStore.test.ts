jest.mock('expo-localization', () => ({ getLocales: jest.fn(() => [{ languageCode: 'zh' }]) }));

import AsyncStorage from '@react-native-async-storage/async-storage';
import { getLocales } from 'expo-localization';
import i18n from '../../../i18n';
import { getIntlLocale } from '../../../i18n/formatting';
import { useLanguageStore } from '../../../store/languageStore';
import { formatNumberWithCommas } from '../../../utils/formatters';

const language = useLanguageStore.getState;
const deviceLocales = jest.mocked(getLocales);
const locales = (...languageTags: string[]): ReturnType<typeof getLocales> =>
  languageTags.map(languageTag => ({ languageTag } as ReturnType<typeof getLocales>[number]));

beforeEach(async () => {
  await useLanguageStore.persist.rehydrate();
  useLanguageStore.setState({
    language: 'zh-CN',
    isSystemLanguage: false,
    preferences: {},
    context: 'anonymous',
    factoryLanguage: undefined,
  });
  language().initializeLanguage();
  deviceLocales.mockReturnValue(locales('zh-Hans-CN'));
});

test('defaults to Chinese even on an Italian device until system language is chosen', () => {
  deviceLocales.mockReturnValue(locales('ja-JP', 'it-CH'));
  language().initializeLanguage();
  expect(language().language).toBe('zh-CN');
  expect(language().getSystemLanguage()).toBe('it-IT');

  language().setSystemLanguage(true);
  expect(language().isSystemLanguage).toBe(true);
  expect(i18n.resolvedLanguage).toBe('it-IT');
  language().setSystemLanguage(false);
  expect(language().isSystemLanguage).toBe(false);
  expect(language().language).toBe('it-IT');
});

test('cycles from the login and profile action through the enabled catalog and persists the selection', async () => {
  const label = i18n.t('common:buttons.retry');
  expect(label).toBe('重试');
  language().cycleLanguage();
  expect(i18n.t('common:buttons.retry')).toBe('Retry');
  language().cycleLanguage();
  expect(i18n.t('common:buttons.retry')).toBe('Riprovare');
  expect(getIntlLocale()).toBe('it-IT');
  expect(formatNumberWithCommas(12345.5)).toBe('12.345,50');
  expect(new Intl.DateTimeFormat(getIntlLocale(), {
    year: 'numeric', month: '2-digit', day: '2-digit', timeZone: 'UTC',
  }).format(new Date('2026-11-24'))).toBe('24/11/2026');
  const saved = await AsyncStorage.getItem('language-storage');
  expect(JSON.parse(saved ?? '{}').state.preferences.anonymous).toEqual({ language: 'it-IT' });
  language().cycleLanguage();
  expect(i18n.t('common:buttons.retry')).toBe('重试');
});

test('applies personal preference before the factory language and rejects late responses after switching accounts', () => {
  language().setLocaleContext('person-1');
  language().setFactoryLanguage('person-1', 'it-IT');
  expect(language().language).toBe('it-IT');
  language().setLanguage('en-US');
  language().setFactoryLanguage('person-1', 'it-IT');
  expect(language().language).toBe('en-US');
  language().setLocaleContext('person-2');
  language().setFactoryLanguage('person-1', 'it-IT');
  expect(language().language).toBe('zh-CN');
  language().setFactoryLanguage('person-2', 'unregistered');
  expect(language().language).toBe('zh-CN');
  language().setLocaleContext('person-1');
  expect(language().language).toBe('en-US');
});

test('migrates the old device setting without storing the derived factory default', async () => {
  await AsyncStorage.setItem('language-storage', JSON.stringify({
    version: 0, state: { language: 'en-US', isSystemLanguage: false },
  }));
  await useLanguageStore.persist.rehydrate();
  expect(language().language).toBe('en-US');
  language().setLocaleContext('factory-user');
  language().setFactoryLanguage('factory-user', 'it-IT');
  expect(language().language).toBe('en-US');
  language().setLocaleContext('other-factory-user');
  language().setFactoryLanguage('other-factory-user', 'it-IT');
  expect(language().language).toBe('it-IT');
  const saved = JSON.parse(await AsyncStorage.getItem('language-storage') ?? '{}');
  expect(saved.state.preferences['factory-user']).toEqual({ language: 'en-US' });
  expect(saved.state.preferences['other-factory-user']).toBeUndefined();
});

test.each([
  ['zh-CN', 'Retry', '重试', '成功'],
  ['en-US', 'Retry', 'Retry', 'Success'],
  ['it-IT', 'Riprova', 'Riprova', 'Operazione riuscita'],
])('resolves the three feedback references in %s', (locale, factoryRetry, qualityRetry, success) => {
  language().setLanguage(locale);
  expect(i18n.t('common:screenActions.factoryHomeRetry')).toBe(factoryRetry);
  expect(i18n.t('common:screenActions.qualityCheckRetry')).toBe(qualityRetry);
  expect(i18n.t('common:screenActions.conversationClosed')).toBe(success);
});

test('selects Italian one and other with i18next and falls back for an untranslated platform page', () => {
  language().setLanguage('it-IT');
  expect(i18n.t('management:productTypeManagement.sku.steps', { count: 1 })).toBe('1 fase di produzione');
  expect(i18n.t('management:productTypeManagement.sku.steps', { count: 2 })).toBe('2 fasi di produzione');
  expect(i18n.t('platform:common.sessionExpired')).toBe('Sessione scaduta. Accedere di nuovo.');
  expect(i18n.t('platform:errors.loadFailed')).toBe('Caricamento non riuscito');
  expect(i18n.t('platform:title')).toBe('平台管理中心');
});
