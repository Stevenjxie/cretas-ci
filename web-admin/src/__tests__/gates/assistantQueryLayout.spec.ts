import { expect, it } from 'vitest';
import assistant from '@/components/layout/FactoryConfigAssistant.vue?raw';

it('keeps the launcher in flow after the query page on narrow screens only', () => {
  expect(assistant).toMatch(/\.config-assistant-launch\s*\{\s*position: fixed;/);
  expect(assistant).toMatch(/@media \(max-width: 768px\)\s*\{\s*\.app-layout:has\(\.ai-query-page\) > \.config-assistant-launch\s*\{\s*position: static;/);
});
