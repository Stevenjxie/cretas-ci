import { beforeEach, describe, expect, it, vi } from 'vitest';
import { refreshToken } from '../auth';
import request from '../request';

vi.mock('../request', () => ({ default: { post: vi.fn() } }));

describe('auth refresh transport', () => {
  beforeEach(() => vi.clearAllMocks());

  it('puts an explicit refresh credential in JSON', async () => {
    await refreshToken('synthetic-refresh-fixture');
    expect(request.post).toHaveBeenCalledExactlyOnceWith('/auth/refresh', {
      refreshToken: 'synthetic-refresh-fixture',
    });
  });

  it('uses the Web session cookie when no explicit credential is provided', async () => {
    await refreshToken();
    expect(request.post).toHaveBeenCalledExactlyOnceWith('/auth/refresh');
  });
});
