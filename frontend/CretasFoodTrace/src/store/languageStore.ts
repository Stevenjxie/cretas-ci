import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import AsyncStorage from '@react-native-async-storage/async-storage';
import { getLocales } from 'expo-localization';
import i18n from '../i18n';
import { DEFAULT_LANGUAGE, matchDeviceLanguage, nextLanguage, supportedLanguage } from '../i18n/locales';
import type { SupportedLanguage } from '../i18n/locales';

const ANONYMOUS = 'anonymous';
const LEGACY_DEVICE = 'legacy-device';
type Preferences = Record<string, { language?: SupportedLanguage; isSystemLanguage?: boolean }>;

interface LanguageState {
  language: SupportedLanguage;
  isSystemLanguage: boolean;
  context: string;
  preferences: Preferences;
  factoryLanguage?: SupportedLanguage;
  setLanguage: (language: SupportedLanguage) => void;
  cycleLanguage: () => void;
  setSystemLanguage: (follow: boolean) => void;
  setLocaleContext: (context: string) => void;
  setFactoryLanguage: (context: string, language: unknown) => void;
  initializeLanguage: () => void;
  getSystemLanguage: () => SupportedLanguage;
}

function detectSystemLanguage(): SupportedLanguage {
  try {
    for (const { languageTag, languageCode } of getLocales()) {
      const matched = matchDeviceLanguage(languageTag) ?? matchDeviceLanguage(languageCode);
      if (matched) return matched;
    }
  } catch (error) {
    console.warn('[LanguageStore] Unable to read device language', error);
  }
  return DEFAULT_LANGUAGE;
}

export const useLanguageStore = create<LanguageState>()(
  persist(
    (set, get) => ({
      language: DEFAULT_LANGUAGE,
      isSystemLanguage: false,
      context: ANONYMOUS,
      preferences: {},

      setLanguage: (language) => {
        if (!supportedLanguage(language)) return;
        const { context, preferences } = get();
        set({ preferences: { ...preferences, [context]: { language } } });
        get().initializeLanguage();
      },

      cycleLanguage: () => get().setLanguage(nextLanguage(get().language)),

      setSystemLanguage: (follow) => {
        const { context, preferences, language } = get();
        set({
          preferences: {
            ...preferences,
            [context]: follow ? { isSystemLanguage: true } : { language },
          },
        });
        get().initializeLanguage();
      },

      setLocaleContext: (context) => {
        const state = get();
        if (state.context === context) return;
        const { [LEGACY_DEVICE]: legacy, ...preferences } = state.preferences;
        if (context !== ANONYMOUS && legacy) {
          preferences[context] ??= legacy;
          set({ context, factoryLanguage: undefined, preferences });
        } else {
          set({ context, factoryLanguage: undefined });
        }
        get().initializeLanguage();
      },

      setFactoryLanguage: (context, language) => {
        if (get().context !== context) return;
        set({ factoryLanguage: supportedLanguage(language) });
        get().initializeLanguage();
      },

      initializeLanguage: () => {
        const { context, preferences, factoryLanguage } = get();
        const preference = preferences[context];
        const isSystemLanguage = preference?.isSystemLanguage === true;
        const language = isSystemLanguage
          ? detectSystemLanguage()
          : supportedLanguage(preference?.language) ?? factoryLanguage ?? DEFAULT_LANGUAGE;
        void i18n.changeLanguage(language);
        if (get().language !== language || get().isSystemLanguage !== isSystemLanguage) {
          set({ language, isSystemLanguage });
        }
      },

      getSystemLanguage: detectSystemLanguage,
    }),
    {
      name: 'language-storage',
      version: 1,
      storage: createJSONStorage(() => AsyncStorage),
      partialize: ({ preferences }) => ({ preferences }),
      migrate: (persisted) => {
        // V0 used one device-wide choice. Carry it forward for the first account
        // and retain the same choice on the signed-out screen.
        const legacy = persisted as { language?: unknown; isSystemLanguage?: boolean } | undefined;
        const language = supportedLanguage(legacy?.language);
        const preference = legacy?.isSystemLanguage === true
          ? { isSystemLanguage: true }
          : language && language !== DEFAULT_LANGUAGE ? { language } : undefined;
        return { preferences: preference ? { [ANONYMOUS]: preference, [LEGACY_DEVICE]: preference } : {} };
      },
      onRehydrateStorage: () => (state) => state?.initializeLanguage(),
    }
  )
);

export { SUPPORTED_LANGUAGES, LANGUAGE_NAMES, DEFAULT_LANGUAGE } from '../i18n/locales';
export type { SupportedLanguage } from '../i18n/locales';
