import { AxiosError, AxiosHeaders } from 'axios';
import { describe, expect, it } from 'vitest';
import { setExplicitLocale } from '@/i18n/preferences';
import request from '../request';

describe('AI failure translation in the response interceptor', () => {
  it.each([
    ['en-US', 'AI is busy', 'Local AI is busy', 'temporarily unavailable'],
    ['it-IT', 'L’AI è occupata', 'L’AI locale è occupata', 'temporaneamente non disponibile'],
  ] as const)('keeps failures in %s', async (locale, busy, mini, unavailable) => {
    setExplicitLocale(locale);
    try {
      for (const [body, expected] of [
        [{ errorCode: 'LOCAL_MODEL_BUSY' }, busy],
        [{ code: 'SERVICE_UNAVAILABLE', data: { reason: 'local_busy' } }, busy],
        [{ code: 'MINI_BUSY' }, mini],
        [{ errorCode: 'AI_UNAVAILABLE' }, unavailable],
        [{ errorCode: 'UNRELATED' }, 'original'],
      ] as const) {
        for (const status of [200, 503]) {
          await expect(request.get('/F006/analysis', {
            _silent: true,
            adapter: async config => {
              const response = {
                status, statusText: 'Error', headers: new AxiosHeaders(), config,
                data: { success: false, message: 'original', ...body },
              };
              if (status === 503) throw new AxiosError('Error', 'ERR_BAD_RESPONSE', config, undefined, response);
              return response;
            },
          })).rejects.toMatchObject({ message: expect.stringContaining(expected) });
        }
      }
    } finally {
      setExplicitLocale(undefined);
    }
  });
});
