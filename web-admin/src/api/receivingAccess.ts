import type { usePermissionStore } from '@/store/modules/permission';

// WarehouseReceivingController GET /tasks requires ANY of these actions.
export const RECEIVING_TASK_PERMISSIONS = [
  'warehouse:read_write', 'warehouse:read', 'inventory:write',
] as const;

export function canReadReceivingTasks(permission: ReturnType<typeof usePermissionStore>): boolean {
  if (!permission.isDbLoaded) return false;
  return RECEIVING_TASK_PERMISSIONS.some(code => {
    const [module, action] = code.split(':');
    if (!permission.canAccess(module)) return false;
    const level = permission.getPermissionLevel(module);
    return level === 'rw' || (action === 'read' && level === 'r') || (action === 'write' && level === 'w');
  });
}
