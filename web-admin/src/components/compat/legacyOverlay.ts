// Element Plus overlays (ElMessageBox confirms, el-dialog, select / date poppers, toasts) are teleported to
// <body>, outside any Nuxt UI (reka) modal layer. While a reka modal is open it sets body pointer-events
// to none and treats every pointerdown outside its own layer as "outside". A legacy confirm opened from
// inside a Nuxt drawer or dialog (the process sheet formal-report confirm) must stay clickable and must not count
// as a click outside the drawer. The CSS half lives in styles/cs-theme/overlays.css.
export const LEGACY_OVERLAY_SELECTOR =
  '.el-overlay, .el-popper, .el-message, .el-notification, .el-image-viewer__wrapper';

type OutsideEvent = Event & { detail?: { originalEvent?: Event } };

export function isLegacyOverlayEvent(event: OutsideEvent): boolean {
  const target = event.detail?.originalEvent?.target ?? event.target;
  return target instanceof Element && target.closest(LEGACY_OVERLAY_SELECTOR) !== null;
}
