import { afterEach, describe, expect, it, vi } from 'vitest';
import { installFetchLocale } from '../network';
import { setExplicitLocale } from '../preferences';

afterEach(() => {
  setExplicitLocale();
  vi.unstubAllGlobals();
});

describe('locale transport', () => {
  it('sets the latest locale on direct and streaming fetch, preserving other headers and leaving assets alone', async () => {
    const transport = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(''));
    vi.stubGlobal('fetch', transport);
    installFetchLocale();
    const stream = new Request(new URL('/smartbi-api/api/smartbi/chart-insight', location.href), {
      method: 'POST',
      headers: { Accept: 'text/event-stream', 'X-Correlation-Id': 'fixture-correlation' },
      body: '{}',
    });
    await fetch('/api/mobile/settings');
    setExplicitLocale('en-US');
    await fetch('/api/mobile/settings', { headers: { 'Accept-Language': 'de-DE' } });
    setExplicitLocale('it-IT');
    await fetch(stream);
    await fetch('https://uploads.example.test/api/signed-file', { method: 'PUT' });
    await fetch('/fonts/simhei-subset.ttf');

    const [zh, en, it, signed, asset] = transport.mock.calls;
    expect(new Headers(zh[1]?.headers).get('Accept-Language')).toBe('zh-CN');
    expect(new Headers(en[1]?.headers).get('Accept-Language')).toBe('en-US');
    expect(it[0]).toBe(stream);
    expect(new Headers(it[1]?.headers).get('Accept-Language')).toBe('it-IT');
    expect(new Headers(it[1]?.headers).get('Accept')).toBe('text/event-stream');
    expect(new Headers(it[1]?.headers).get('X-Correlation-Id')).toBe('fixture-correlation');
    expect(signed[1]).toEqual({ method: 'PUT' });
    expect(asset[1]).toBeUndefined();
  });
});
