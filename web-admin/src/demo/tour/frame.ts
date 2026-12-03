export const TOUR_FRAME_PARAM = '_demoTour';
export const TOUR_PLAYER_PATH = '/demo-tour';

const embeddedTour = typeof window !== 'undefined' && window.parent !== window
  && new URLSearchParams(window.location.search).get(TOUR_FRAME_PARAM) === '1';

export function isTourFrame(): boolean { return embeddedTour; }

export function recordTourApiFailure(status: string): void {
  if (isTourFrame()) document.documentElement.dataset.tourApiError ||= status;
}

export function tourReadAllowed(method: string, path: string): boolean {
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

let pendingRequests = 0;
function trackPending(delta: 1 | -1): void {
  pendingRequests = Math.max(0, pendingRequests + delta);
  document.documentElement.dataset.tourPending = String(pendingRequests);
}

/** Installed inside the preview document before router/component setup. */
export function installTourFrameNetworkGuard(): void {
  const originalFetch = window.fetch.bind(window);
  window.fetch = async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : String(input), location.href);
    const method = init?.method ?? (input instanceof Request ? input.method : 'GET');
    if (!tourReadAllowed(method, url.pathname)) {
      throw new DOMException('Read-only preview', 'AbortError');
    }
    trackPending(1);
    try {
      const response = await originalFetch(input, init);
      if (!response.ok) recordFailure(url, response.status);
      return response;
    } catch (error) {
      if (!(error instanceof DOMException && error.name === 'AbortError')) recordFailure(url, 0);
      throw error;
    } finally {
      trackPending(-1);
    }
  };

  const open = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method: string, input: string | URL, asynchronous: boolean = true, user?: string | null, password?: string | null) {
    const url = new URL(input, location.href);
    if (!tourReadAllowed(method, url.pathname)) {
      throw new DOMException('Read-only preview', 'AbortError');
    }
    this.addEventListener('loadend', () => {
      if (this.status >= 400) recordFailure(url, this.status);
    }, { once: true });
    this.addEventListener('error', () => recordFailure(url, 0), { once: true });
    open.call(this, method, input, asynchronous, user, password);
  };
  const send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function (body?: Document | XMLHttpRequestBodyInit | null) {
    trackPending(1);
    this.addEventListener('loadend', () => trackPending(-1), { once: true });
    send.call(this, body);
  };
  navigator.sendBeacon = () => false;
}
