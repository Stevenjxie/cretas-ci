import { defineConfig } from 'vitest/config';
import vue from '@vitejs/plugin-vue';
import { resolve } from 'path';
import { localeBundle } from './scripts/i18n/localeBundle';
import localeManifest from './src/locales/locales.json';

export default defineConfig({
  plugins: [vue(), localeBundle(localeManifest)],
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src'),
    },
  },
  test: {
    globals: true,
    environment: 'jsdom',
    include: ['src/**/*.test.ts', 'src/**/*.spec.ts'],
    setupFiles: ['src/__tests__/setup.ts'],
  },
});
