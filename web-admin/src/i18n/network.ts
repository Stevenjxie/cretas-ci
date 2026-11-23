import { defaultLocale, effectiveLocale } from './preferences';
import { pseudoLocale } from './pseudoLocale';

export const languageHeader = 'Accept-Language';
export const requestLanguage = () => effectiveLocale.value === pseudoLocale ? defaultLocale : effectiveLocale.value;

export function installFetchLocale(): void {
  const transport = window.fetch.bind(window);
  const origin = window.location.origin;
  const apiBases = [
    new URL('/api', origin),
    new URL(import.meta.env.VITE_API_BASE_URL || '/api/mobile', origin),
    new URL(import.meta.env.VITE_SMARTBI_URL || '/smartbi-api', origin),
  ];

  window.fetch = (input, init) => {
    const request = input instanceof Request ? input : undefined;
    let url: URL;
    try {
      url = new URL(request?.url ?? String(input), document.baseURI);
    } catch {
      return transport(input, init);
    }
    const applicationApi = apiBases.some(base => {
      const path = base.pathname.replace(/\/$/, '');
      return base.origin === url.origin && (url.pathname === path || url.pathname.startsWith(`${path}/`));
    });
    if (!applicationApi) return transport(input, init);
    const headers = new Headers(init?.headers ?? request?.headers);
    headers.set(languageHeader, requestLanguage());
    return transport(input, { ...init, headers });
  };
}
