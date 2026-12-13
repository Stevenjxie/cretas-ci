import { computed } from 'vue';
import { usePermissionStore } from '@/store/modules/permission';

export function useRequisitionDraftAccess() {
  const permissions = usePermissionStore();
  // canWrite 排除只读工厂视图，hasFullAccess 排除仅写 w，与后端 read_write 保持一致。
  return computed(() => permissions.canWrite('procurement') && permissions.hasFullAccess('procurement'));
}
