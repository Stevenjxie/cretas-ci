import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { LEGACY_OVERLAY_SELECTOR, isLegacyOverlayEvent } from '../legacyOverlay';

// Shape of reka's pointerDownOutside event: a CustomEvent whose detail.originalEvent is the real pointerdown.
function outsideEvent(target: Element): Event {
  const original = new Event('pointerdown', { bubbles: true });
  Object.defineProperty(original, 'target', { value: target });
  return new CustomEvent('dismissableLayer.pointerDownOutside', { detail: { originalEvent: original } });
}

afterEach(() => { document.body.innerHTML = ''; });

describe('legacy Element Plus overlays above Nuxt UI modals', () => {
  it('treats a click on an ElMessageBox button as inside a legacy overlay', () => {
    document.body.innerHTML = '<div class="el-overlay is-message-box"><div class="el-message-box"><button id="ok">ok</button></div></div>';
    expect(isLegacyOverlayEvent(outsideEvent(document.getElementById('ok')!))).toBe(true);
  });

  it('treats a click in a teleported select popper as inside a legacy overlay', () => {
    document.body.innerHTML = '<div class="el-popper el-select__popper"><li id="opt">a</li></div>';
    expect(isLegacyOverlayEvent(outsideEvent(document.getElementById('opt')!))).toBe(true);
  });

  it('still treats a click on the plain page as outside (negative control)', () => {
    document.body.innerHTML = '<main><button id="page">page</button></main>';
    expect(isLegacyOverlayEvent(outsideEvent(document.getElementById('page')!))).toBe(false);
  });

  it('re-enables pointer events for exactly the same overlays in the theme CSS', () => {
    const css = readFileSync(resolve(__dirname, '../../../styles/cs-theme/overlays.css'), 'utf-8');
    const rule = css.match(/((?:html:root body \.[\w-]+,\s*)*html:root body \.[\w-]+)\s*\{\s*pointer-events:\s*auto;\s*\}/);
    expect(rule).not.toBeNull();
    const cssSelectors = rule![1].split(',').map((s) => s.trim().replace('html:root body ', '')).sort();
    const tsSelectors = LEGACY_OVERLAY_SELECTOR.split(',').map((s) => s.trim()).sort();
    expect(cssSelectors).toEqual(tsSelectors);
  });

  it('is wired into both Nuxt modal adapters before they decide to close', () => {
    for (const file of ['CompatDrawer.vue', 'CompatDialog.vue']) {
      const src = readFileSync(resolve(__dirname, '..', file), 'utf-8');
      const outside = src.match(/function outside\(event: Event\) \{([\s\S]*?)\n\}/);
      expect(outside, file).not.toBeNull();
      const body = outside![1];
      expect(body.indexOf('isLegacyOverlayEvent(event)'), file).toBeGreaterThan(-1);
      expect(body.indexOf('isLegacyOverlayEvent(event)'), file).toBeLessThan(body.indexOf('closeOnClickModal'));
    }
  });
});
