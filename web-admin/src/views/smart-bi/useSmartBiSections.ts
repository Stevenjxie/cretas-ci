import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { isFactoryViewPageRoute } from '@/store/modules/platformFactoryContext';
import { canAccessSmartBiSource } from '@/router/guards';
import type { BiSource } from '@/router/smartBiSources';

export function useSmartBiSections() {
  const router = useRouter();
  const auth = useAuthStore();
  const permissions = usePermissionStore();
  return (section: BiSource) => canAccessSmartBiSource(router, section, {
    role: auth.currentRole,
    factoryType: auth.factoryType,
    canAccess: permissions.canAccess,
    factoryViewAllows: auth.isFactoryViewReadOnly ? isFactoryViewPageRoute : undefined,
  });
}
