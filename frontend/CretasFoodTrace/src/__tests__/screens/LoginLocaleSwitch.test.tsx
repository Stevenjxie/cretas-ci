import React from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react-native';
import i18n from '../../i18n';
import { EnhancedLoginScreen } from '../../screens/auth/EnhancedLoginScreen';
import { useLanguageStore } from '../../store/languageStore';

jest.mock('expo-application', () => ({ nativeApplicationVersion: '1.0.0' }));
jest.mock('expo-linear-gradient', () => ({ LinearGradient: 'LinearGradient' }));
jest.mock('expo-localization', () => ({ getLocales: () => [] }));
jest.mock('../../hooks/useLogin', () => ({
  useLogin: () => ({ autoLogin: async () => false, isLoading: false }),
}));

test('the landing button immediately cycles Chinese, English and Italian using real catalogs', async () => {
  await useLanguageStore.persist.rehydrate();
  const store = useLanguageStore.getState();
  store.setLanguage('zh-CN');
  render(<EnhancedLoginScreen navigation={{}} />);
  await act(async () => {});

  const zhLoginLabel = i18n.getFixedT('zh-CN', 'auth')('login.loginButton');
  const enLoginLabel = i18n.getFixedT('en-US', 'auth')('login.loginButton');
  const itLoginLabel = i18n.getFixedT('it-IT', 'auth')('login.loginButton');
  expect(screen.getByText(zhLoginLabel)).toBeTruthy();
  fireEvent.press(screen.getByText('简体中文'));
  expect(screen.getByText(enLoginLabel)).toBeTruthy();
  fireEvent.press(screen.getByText('English'));
  expect(screen.getByText(itLoginLabel)).toBeTruthy();
  fireEvent.press(screen.getByText('Italiano'));
  expect(screen.getByText(zhLoginLabel)).toBeTruthy();
});
