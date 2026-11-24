import { i18n } from '@/i18n';
import { defaultLocale } from '@/i18n/preferences';

/** 菜单与路由的标题用源语言文案, 显示时由 navigationLabel 换成当前语言。 */
export const sampleConsumptionsTitle = i18n.global.t('nav.menu.qc_sample_consumption', {}, { locale: defaultLocale });
export const sampleConsumptionsRoles = ['quality_inspector', 'quality_manager', 'factory_super_admin'];
