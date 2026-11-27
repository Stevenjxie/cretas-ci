export const TOUR_FRAME_PARAM = '_demoTour';

const embeddedTour = typeof window !== 'undefined' && window.parent !== window
  && new URLSearchParams(window.location.search).get(TOUR_FRAME_PARAM) === '1';

export function isTourFrame(): boolean { return embeddedTour; }

export function recordTourApiFailure(status: string): void {
  if (isTourFrame()) document.documentElement.dataset.tourApiError ||= status;
}

export function tourReadAllowed(method: string, path: string): boolean {
  // This typed SmartBI endpoint aggregates existing rows and returns the result.
  if (method.toUpperCase() === 'POST') {
    return /^(?:\/smartbi-api)?\/api\/client-requirement\/completeness\/compute$/.test(path);
  }
  // The executive insights GET endpoints may generate when the cache is cold.
  return /^(GET|HEAD)$/i.test(method)
    && !/\/smart-bi\/dashboard\/executive\/insights(?:\/|$)/i.test(path)
    // Loading the ledger reconciles pending work items on the server.
    && !/\/digital-crew\/ledger\/?$/i.test(path)
    && !/\/(?:generate(?:[-/]|$)|refresh-insight|chart-insight|ai-ask|ask-stream)(?:[^/]*)(?:\/|$)/i.test(path);
}

function recordFailure(url: URL, status: number): void {
  if (/^(?:\/smartbi-api)?\/api\//.test(url.pathname)) {
    recordTourApiFailure(status ? String(status) : 'network');
  }
}

/** Installed inside the preview document before router/component setup. */
export function installTourFrameNetworkGuard(): void {
  const originalFetch = window.fetch.bind(window);
  window.fetch = async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), location.href);
    const method = init?.method ?? (input instanceof Request ? input.method : 'GET');
    if (!tourReadAllowed(method, url.pathname) || (method.toUpperCase() === 'POST' && url.origin !== location.origin)) {
      throw new DOMException('Read-only preview', 'AbortError');
    }
    try {
      const response = await originalFetch(input, init);
      if (!response.ok) recordFailure(url, response.status);
      return response;
    } catch (error) {
      if (!(error instanceof DOMException && error.name === 'AbortError')) recordFailure(url, 0);
      throw error;
    }
  };

  const open = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method: string, input: string | URL, asynchronous: boolean = true, user?: string | null, password?: string | null) {
    const url = new URL(input, location.href);
    if (!tourReadAllowed(method, url.pathname) || (method.toUpperCase() === 'POST' && url.origin !== location.origin)) {
      throw new DOMException('Read-only preview', 'AbortError');
    }
    this.addEventListener('loadend', () => {
      if (this.status >= 400) recordFailure(url, this.status);
    }, { once: true });
    this.addEventListener('error', () => recordFailure(url, 0), { once: true });
    open.call(this, method, input, asynchronous, user, password);
  };
  navigator.sendBeacon = () => false;
}
