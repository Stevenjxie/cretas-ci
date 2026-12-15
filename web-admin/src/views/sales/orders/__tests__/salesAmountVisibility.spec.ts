import { effectScope, nextTick, reactive } from 'vue';
import { flushPromises } from '@vue/test-utils';
import { describe, expect, it, vi } from 'vitest';
import { useSalesAmountVisibility } from '../../useSalesAmountVisibility';

const auth = reactive({ factoryId: 'F1', user: { id: 7 } });
const get = vi.fn();
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/api/request', () => ({ get: (url: string) => get(url) }));

describe('configured sales amount visibility', () => {
  it('fails closed and ignores a late response for the previous account', async () => {
    const scope = effectScope();
    let resolveFirst!: (result: unknown) => void;
    get.mockReturnValueOnce(new Promise(resolve => { resolveFirst = resolve; }))
      .mockResolvedValueOnce({ success: true, data: false })
      .mockResolvedValueOnce({ success: true, data: true })
      .mockRejectedValueOnce(new Error('offline'));
    const visible = scope.run(useSalesAmountVisibility)!;
    expect(get).toHaveBeenCalledWith('/F1/permissions/current/sales-amount-visibility');
    expect(visible.value).toBe(false);
    auth.user.id++;
    await nextTick();
    resolveFirst({ success: true, data: true });
    await flushPromises();
    expect(visible.value).toBe(false);
    auth.factoryId = 'F2';
    await flushPromises();
    expect(visible.value).toBe(true);
    auth.user.id++;
    await flushPromises();
    expect(visible.value).toBe(false);
    scope.stop();
  });
});
