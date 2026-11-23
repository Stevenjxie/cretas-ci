import { computed } from 'vue';
import { packs } from 'virtual:cretas-element-locales';
import { effectiveLocale } from './preferences';
import { localeChain } from './localeRegistry';

export const elementLocale = computed(() => localeChain(effectiveLocale.value)
  .map(entry => packs[entry.element])
  .find(pack => pack !== undefined));
