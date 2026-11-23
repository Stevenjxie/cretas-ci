import { useT } from '@/i18n-pilot/useT';

// 路由 meta.title / 菜单 title 是固定中文标题：侧栏用它当 key 去 nav.menu.process_check_records 翻译，
// 所以这里取 zh，不取随语言变化的 t，否则非中文界面下查不到菜单译文。
export const processChecksTitle = useT().zh('quality.processChecks.title');
export const processChecksRoles = ['quality_inspector', 'quality_manager', 'factory_super_admin'];
