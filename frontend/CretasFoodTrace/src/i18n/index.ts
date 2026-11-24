/**
 * i18n 国际化配置
 * 使用 i18next + react-i18next
 */
import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import 'intl-pluralrules'; // Android polyfill

import { resources } from './resources';
import { DEFAULT_LANGUAGE, SUPPORTED_LANGUAGES, localeOptions, NAMESPACES } from './types';

// 初始化 i18n
i18n.use(initReactI18next).init({
  resources,
  lng: DEFAULT_LANGUAGE, // 默认中文，用户可在设置里切换
  supportedLngs: SUPPORTED_LANGUAGES,
  fallbackLng: {
    ...Object.fromEntries(localeOptions.map(entry => [entry.code, entry.fallback ? [entry.fallback] : []])),
    default: [DEFAULT_LANGUAGE],
  },

  // 命名空间配置
  defaultNS: 'common',
  ns: [...NAMESPACES],

  // 插值配置
  interpolation: {
    escapeValue: false, // React 已自动转义
  },

  // React Native 特定配置
  react: {
    useSuspense: false, // React Native 不使用 Suspense
  },

  // 兼容性配置
  compatibilityJSON: 'v4',

  // 调试模式（仅开发环境）
  debug: __DEV__,

  // 缺失翻译处理
  saveMissing: __DEV__,
  missingKeyHandler: (lngs, ns, key) => {
    if (__DEV__) {
      console.warn(`[i18n] Missing translation: ${ns}:${key} for ${lngs.join(', ')}`);
    }
  },
});

export default i18n;

// 导出常用类型和工具
export { useTranslation, Trans, withTranslation } from 'react-i18next';
export type { TFunction } from 'i18next';
export * from './types';
