import { afterEach, describe, expect, it, vi } from 'vitest';
import { easeInOutCubic, nextIndex, restoreProgress, selection, type TourStep } from '../model';
import { ANCHOR_TIMEOUT, bubbleLength, characterDelayMs, holdMs } from '../timing';
import { executeTourAction, setTourInput } from '../actions';
import { activateReadOnlyFocus, inspectTarget, placeBubble, pointerDuration, pointerPosition, resolveFocus, waitForTarget } from '../target';
import { tourReadAllowed } from '../frame';
import { clearTourProgress, loadTourProgress, rememberTourOrigin, saveTourProgress, takeTourOrigin } from '../storage';

const steps: TourStep[] = ['one', 'two', 'three'].map(id => ({
  id, route: '/inventory', query: { tab: id }, anchor: 'inventory.tabs', kind: 'read', title: id, bubble: id,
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
    expect(pointerDuration(from, from)).toBe(2000);
    expect(pointerDuration(from, to)).toBeGreaterThan(2000);
    expect(pointerDuration(from, { x: 5000, y: 20 })).toBe(3500);
  });

  it('uses localized character count, reading speed, data allowance and transition timing', () => {
    const read = { kind: 'read' as const };
    expect(bubbleLength('生产 计划\n。')).toBe(5);
    expect(holdMs(read, '短', 'fast')).toBe(5000);
    const text = '数'.repeat(30);
    expect(holdMs(read, text, 'slow')).toBe(13500);
    expect(holdMs(read, text, 'medium')).toBe(10500);
    expect(holdMs(read, text, 'fast')).toBe(8400);
    expect(holdMs({ ...read, inspectData: true }, text.repeat(3), 'medium')).toBe(17000);
    expect(holdMs({ kind: 'transition' }, text, 'slow')).toBe(2500);
    expect(holdMs({ ...read, holdSeconds: 8 }, text, 'medium')).toBe(8000);
    const delays = Array.from({ length: 41 }, (_, index) => characterDelayMs(index));
    expect(Math.min(...delays)).toBe(80);
    expect(Math.max(...delays)).toBe(120);
  });

  it('mutates marked local inputs and never activates an unmarked submit button', () => {
    const target = document.createElement('div');
    target.innerHTML = '<input data-tour="example.input" data-tour-action="type"><input type="date" data-tour="example.date" data-tour-action="select" value="2026-11-30"><button data-tour="example.submit"></button>';
    const [input, date] = target.querySelectorAll('input');
    const submit = vi.fn();
    const events = vi.fn();
    date.addEventListener('change', events);
    target.querySelector('button')!.addEventListener('click', submit);
    setTourInput(input, '示例批次');
    executeTourAction(date, { type: 'select', nextDate: true });
    executeTourAction(target.querySelector('button')!, { type: 'click' });
    expect(input.value).toBe('示例批次');
    expect(date.value).toBe('2026-12-01');
    expect(events).toHaveBeenCalledOnce();
    expect(submit).not.toHaveBeenCalled();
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
    const element = document.createElement('div');
    lookup.mockReturnValue({ kind: 'ready', element, focus: element });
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
      expect(inspectTarget(frame, steps[0])).toEqual({ kind: 'denied' });
      state.tourRouteError = 'true';
      expect(inspectTarget(frame, steps[0])).toEqual({ kind: 'route' });
    } finally { frame.remove(); }
  });

  it('chooses a visible focus child and never centers an empty container', () => {
    const anchor = document.createElement('div');
    anchor.innerHTML = '<p>Summary</p><button>Open</button><span data-tour="inventory.count">42</span>';
    document.body.append(anchor);
    for (const element of [anchor, ...anchor.children]) {
      vi.spyOn(element, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 20, 15));
    }
    try {
      expect(resolveFocus(anchor, 'inventory.count')).toBe(anchor.lastElementChild);
      expect(resolveFocus(anchor, 'inventory.removed')).toBeUndefined();
      expect(resolveFocus(anchor)).toBe(anchor.querySelector('button'));
      anchor.querySelector('button')?.remove();
      expect(resolveFocus(anchor)).toBe(anchor.firstElementChild);
      anchor.replaceChildren();
      expect(resolveFocus(anchor)).toBeUndefined();
    } finally { anchor.remove(); }
  });

  it('invokes only an explicitly marked read-only tab and ignores disabled tabs', () => {
    const tab = document.createElement('button');
    tab.role = 'tab';
    const child = tab.appendChild(document.createElement('span'));
    const click = vi.fn();
    tab.addEventListener('click', click);
    activateReadOnlyFocus(child);
    child.dataset.tourAction = 'read-only-tab';
    activateReadOnlyFocus(child);
    tab.setAttribute('aria-disabled', 'true');
    activateReadOnlyFocus(child);
    expect(click).toHaveBeenCalledTimes(1);
  });

  it('restores the step, mode, speed, pause and original location from session storage', () => {
    rememberTourOrigin('/dashboard?tab=business#latest', 180);
    const origin = takeTourOrigin(steps[0]);
    saveTourProgress({ ...origin, id: 'two', mode: 'manual', speed: 'fast', paused: true });
    expect(loadTourProgress(steps)).toEqual({
      id: 'two', mode: 'manual', speed: 'fast', paused: true, returnTo: '/dashboard?tab=business#latest', scrollTop: 180,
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
    expect(tourReadAllowed('GET', '/api/mobile/FACTORY/digital-crew/members')).toBe(true);
    expect(tourReadAllowed('GET', '/api/mobile/FACTORY/digital-crew/ledger')).toBe(false);
    expect(tourReadAllowed('POST', '/smartbi-api/api/client-requirement/completeness/compute')).toBe(false);
    expect(tourReadAllowed('POST', '/smartbi-api/api/client-requirement/completeness/compute/other')).toBe(false);
    for (const method of ['POST', 'PUT', 'PATCH', 'DELETE']) {
      expect(tourReadAllowed(method, '/api/mobile/FACTORY/production/plans')).toBe(false);
    }
    for (const path of ['/api/mobile/FACTORY/smart-bi/dashboard/executive/insights', '/api/mobile/FACTORY/smart-bi/dashboard/executive/insights/custom/stream', '/smartbi-api/api/chart-insight']) {
      expect(tourReadAllowed('GET', path)).toBe(false);
    }
  });
});
