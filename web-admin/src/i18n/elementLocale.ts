import { computed } from 'vue';
import zhCn from 'element-plus/es/locale/lang/zh-cn';
import en from 'element-plus/es/locale/lang/en';
import it from 'element-plus/es/locale/lang/it';
import { effectiveLocale } from './preferences';

const locales = { 'zh-CN': zhCn, 'en-US': en, 'it-IT': it };
export const elementLocale = computed(() => locales[effectiveLocale.value]);
