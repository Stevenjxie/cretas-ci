import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { effectScope, nextTick, ref } from 'vue';

const { overview, authorizations } = vi.hoisted(() => ({ overview: vi.fn(), authorizations: vi.fn() }));
vi.mock('@/api/smartbi/factoryGold', () => ({ getExternalProductionOverview: overview }));
vi.mock('@/api/externalIntegrations', () => ({
  getFactoryExternalAuthorizations: authorizations,
  isExternalAuthorized: (value: { blacklake?: { authorized: boolean } }) => value.blacklake?.authorized === true,
}));
import { SOURCE_VERIFICATION_TIMEOUT_MS, useFixedBiSource } from '../useFixedBiSource';

describe('factory source verification', () => {
  beforeEach(() => { vi.useFakeTimers(); overview.mockReset(); authorizations.mockReset(); });
  afterEach(() => vi.useRealTimers());

  it('leaves checking when the overview never settles, ignores a late response, and retries', async () => {
    let finish!: (value: unknown) => void;
    overview.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce({ success: true, data: null });
    const scope = effectScope();
    const source = scope.run(() => useFixedBiSource(ref('LIUSHANMEN'))) !;
    expect(source.state.value).toBe('pending');
    await vi.advanceTimersByTimeAsync(SOURCE_VERIFICATION_TIMEOUT_MS);
    expect(source.state.value).toBe('failed');
    finish({ success: true, data: { sourceSystem: 'blacklake' } });
    await nextTick();
    expect(source.state.value).toBe('failed');
    source.reload();
    await vi.waitFor(() => expect(source.state.value).toBe('native'));
    scope.stop();
  });

  it('bounds the 403 authorization lookup and rejects malformed success responses', async () => {
    overview.mockRejectedValueOnce({ status: 403 }).mockResolvedValueOnce({ success: true, data: {} });
    authorizations.mockReturnValue(new Promise(() => {}));
    const scope = effectScope();
    const source = scope.run(() => useFixedBiSource(ref('F006'))) !;
    await vi.advanceTimersByTimeAsync(SOURCE_VERIFICATION_TIMEOUT_MS);
    expect(source.state.value).toBe('failed');
    source.reload();
    await vi.waitFor(() => expect(source.state.value).toBe('failed'));
    scope.stop();
  });

  it('accepts a verified blacklake response and rejects an explicit failure', async () => {
    overview.mockResolvedValueOnce({ success: true, data: { sourceSystem: 'blacklake' } })
      .mockResolvedValueOnce({ success: false, data: null });
    const scope = effectScope();
    const source = scope.run(() => useFixedBiSource(ref('LIUSHANMEN'))) !;
    await vi.waitFor(() => expect(source.state.value).toBe('blacklake'));
    source.reload();
    await vi.waitFor(() => expect(source.state.value).toBe('failed'));
    scope.stop();
  });
});
