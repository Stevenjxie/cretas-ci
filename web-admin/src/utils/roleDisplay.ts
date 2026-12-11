import { ROLE_METADATA } from '@/types/auth';
import { ROLE_LABELS } from '@/utils/enumDisplay';

/**
 * 角色名在界面上的显示: 角色码有翻译 (ROLE_LABELS) 就用当前语言的, 没有就保留 store 给的 displayName。
 * 只在 displayName 就是角色表原文时才替换 —— 餐饮 / 物流等按业务域改写过的名字不是角色表里的,
 * 保持原样, 不会被同码的通用名盖掉。
 */
export function roleDisplayName(role: string | null | undefined, displayName: string | null | undefined): string {
  const shown = displayName ?? '';
  if (!role || !shown) return shown;
  const metadata = ROLE_METADATA[role];
  if (!metadata || metadata.displayName !== shown) return shown;
  return ROLE_LABELS[role] ?? shown;
}
