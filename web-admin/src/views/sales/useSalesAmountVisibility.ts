import { readonly, ref, watch } from 'vue';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';

// The server resolves sales_amount:view for this actor, independently of sales:read.
export function useSalesAmountVisibility() {
  const auth = useAuthStore();
  const visible = ref(false);
  watch(() => [auth.factoryId, auth.user?.id] as const, async ([factoryId], _, onCleanup) => {
    visible.value = false;
    if (!factoryId) return;
    let active = true;
    onCleanup(() => { active = false; });
    try {
      const response = await get<boolean>(`/${encodeURIComponent(factoryId)}/permissions/current/sales-amount-visibility`);
      if (active) visible.value = response.success && response.data === true;
    } catch {
      // Keep monetary columns hidden when the permission snapshot is unavailable.
    }
  }, { immediate: true });
  return readonly(visible);
}
