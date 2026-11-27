import { afterEach, describe, expect, it, vi } from 'vitest';
import { ANCHOR_TIMEOUT, easeInOutCubic, nextIndex, restoreProgress, selection, type TourStep } from '../model';
import { inspectTarget, placeBubble, pointerDuration, pointerPosition, waitForTarget } from '../target';
import { tourReadAllowed } from '../frame';
import { clearTourProgress, loadTourProgress, rememberTourOrigin, saveTourProgress, takeTourOrigin } from '../storage';

const steps: TourStep[] = ['one', 'two', 'three'].map(id => ({
  id, route: '/inventory', query: { tab: id }, anchor: 'inventory.tabs', title: id, bubble: id,
}));

afterEach(() => {
  vi.useRealTimers();
  clearTourProgress();
});

describe('customer tour player', () => {
  it('uses a monotonic cubic ease with slow ends and an arc', () => {
    const samples = Array.from({ length: 101 }, (_, i) => easeInOutCubic(i / 100));
    expect(samples[0]).toBe(0);
    expect(samples.at(-1)).toBe(1);
    expect(samples.slice(1).every((value, i) => value > samples[i])).toBe(true);
    expect(samples[1]).toBeLessThan(samples[51] - samples[50]);
    const from = { x: 10, y: 20 };
    const to = { x: 410, y: 20 };
    expect(pointerPosition(from, to, 0)).toEqual(from);
    expect(pointerPosition(from, to, 1)).toEqual(to);
    expect(pointerPosition(from, to, 0.5).y).toBeLessThan(20);
    expect(pointerDuration(from, from)).toBe(600);
    expect(pointerDuration(from, { x: 5000, y: 20 })).toBe(1500);
  });

  it('goes back and jumps with the original query and skips inaccessible steps in both directions', () => {
    const denied = new Set(['two']);
    expect(nextIndex(0, 1, steps, denied)).toBe(2);
    const previous = nextIndex(2, -1, steps, denied)!;
    expect(steps[previous].query).toEqual({ tab: 'one' });
    expect(selection(1, steps, denied)).toBeUndefined();
    expect(steps[selection(2, steps, denied)!].query).toEqual({ tab: 'three' });
    expect(nextIndex(2, 1, steps, denied)).toBeUndefined();
  });

  it('resolves a missing target by eight seconds and accepts a fresh retry', async () => {
    vi.useFakeTimers();
    const lookup = vi.fn<() => ReturnType<typeof inspectTarget>>(() => undefined);
    const attempt = waitForTarget(lookup, new AbortController().signal);
    await vi.advanceTimersByTimeAsync(ANCHOR_TIMEOUT);
    await expect(attempt).resolves.toEqual({ kind: 'missing' });
    lookup.mockReturnValue({ kind: 'ready', element: document.createElement('div') });
    await expect(waitForTarget(lookup, new AbortController().signal)).resolves.toMatchObject({ kind: 'ready' });
    expect(nextIndex(0, 1, steps, new Set())).toBe(1);
  });

  it('surfaces API and route failures and cancels waits on navigation or exit', async () => {
    await expect(waitForTarget(() => ({ kind: 'api', status: '503' }), new AbortController().signal)).resolves.toEqual({ kind: 'api', status: '503' });
    const controller = new AbortController();
    const attempt = waitForTarget(() => undefined, controller.signal);
    controller.abort();
    await expect(attempt).resolves.toEqual({ kind: 'cancelled' });
    const frame = document.body.appendChild(document.createElement('iframe'));
    try {
      const state = frame.contentDocument!.documentElement.dataset;
      state.tourRoute = '/403';
      expect(inspectTarget(frame, '/inventory', 'inventory.tabs')).toEqual({ kind: 'denied' });
      state.tourRouteError = 'true';
      expect(inspectTarget(frame, '/inventory', 'inventory.tabs')).toEqual({ kind: 'route' });
    } finally { frame.remove(); }
  });

  it('restores the step, mode, speed, pause and original location from session storage', () => {
    rememberTourOrigin('/dashboard?tab=business#latest', 180);
    const origin = takeTourOrigin(steps[0]);
    saveTourProgress({ ...origin, id: 'two', mode: 'manual', speed: 1.5, paused: true });
    expect(loadTourProgress(steps)).toEqual({
      id: 'two', mode: 'manual', speed: 1.5, paused: true, returnTo: '/dashboard?tab=business#latest', scrollTop: 180,
    });
    expect(restoreProgress('malformed', steps)).toBeUndefined();
    expect(restoreProgress(JSON.stringify({ id: 'removed' }), steps)).toBeUndefined();
    expect(restoreProgress(JSON.stringify({ id: 'two', returnTo: '//example.test' }), steps)?.returnTo).toBe('/dashboard');
  });

  it('places bubbles inside the preview viewport, including the bottom edge', () => {
    const area = new DOMRect(0, 60, 520, 360);
    const bubble = new DOMRect(0, 0, 260, 70);
    const result = placeBubble({ x: 470, y: 380, width: 45, height: 32 }, bubble, area);
    expect(result.side).toBe('top');
    expect(result.x + bubble.width).toBeLessThan(area.right);
    expect(result.y).toBeGreaterThan(area.top);
  });

  it('allows reads and blocks writes and GET-shaped AI generation', () => {
    expect(tourReadAllowed('GET', '/api/mobile/FACTORY/production/plans')).toBe(true);
    expect(tourReadAllowed('GET', '/api/mobile/FACTORY/smart-bi/dashboard/executive')).toBe(true);
    expect(tourReadAllowed('POST', '/smartbi-api/api/client-requirement/completeness/compute')).toBe(true);
    expect(tourReadAllowed('POST', '/smartbi-api/api/client-requirement/completeness/compute/other')).toBe(false);
    for (const method of ['POST', 'PUT', 'PATCH', 'DELETE']) {
      expect(tourReadAllowed(method, '/api/mobile/FACTORY/production/plans')).toBe(false);
    }
    for (const path of ['/api/mobile/FACTORY/smart-bi/dashboard/executive/insights', '/api/mobile/FACTORY/smart-bi/dashboard/executive/insights/custom/stream', '/smartbi-api/api/chart-insight']) {
      expect(tourReadAllowed('GET', path)).toBe(false);
    }
  });
});
