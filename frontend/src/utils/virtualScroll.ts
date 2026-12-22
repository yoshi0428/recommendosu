/**
 * Virtual scroll compression helpers for lists with hundreds of thousands of rows.
 *
 * Browsers lose GPU compositor float32 sub-pixel precision above ~8.4M–16.7M px
 * (causing visible 1–4px scroll judder deep in long lists) and hard-clamp element
 * height / scrollTop at ~17.9M px (Firefox) or ~33.5M px (Chromium).
 *
 * Capping the DOM scroll track to MAX_DOM_SCROLL_HEIGHT keeps all DOM coordinates
 * and CSS transforms in the sub-pixel-accurate range while preserving 1:1 native
 * wheel/trackpad/touch scrolling and full-range scrollbar thumb dragging.
 */

export const MAX_DOM_SCROLL_HEIGHT = 500_000;
export const RECENTER_MARGIN = 50_000;
export const SCROLLBAR_ZONE_PX = 16;

export interface ScrollPosition {
  domScrollTop: number;
  scrollShift: number;
}

export function getDomTrackHeight(virtualTotalHeight: number): number {
  return Math.min(Math.max(0, virtualTotalHeight), MAX_DOM_SCROLL_HEIGHT);
}

export function computeScrollbarShift(
  domScrollTop: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): number {
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  if (maxShift === 0 || maxDomScroll <= 0) {
    return 0;
  }
  const ratio = Math.max(0, Math.min(1, domScrollTop / maxDomScroll));
  const targetVirtual = ratio * maxVirtualScroll;
  return Math.max(0, Math.min(maxShift, targetVirtual - domScrollTop));
}

export function computeRecenter(
  virtualOffset: number,
  domScrollTop: number,
  scrollShift: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): ScrollPosition | null {
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  if (maxShift === 0 || maxDomScroll <= RECENTER_MARGIN * 2) {
    return null;
  }

  const clampedVirtual = Math.max(0, Math.min(maxVirtualScroll, virtualOffset));

  if (domScrollTop < RECENTER_MARGIN && scrollShift > 0) {
    if (clampedVirtual <= RECENTER_MARGIN) {
      return { domScrollTop: clampedVirtual, scrollShift: 0 };
    }
    const nextDom = Math.round(maxDomScroll / 2);
    const nextShift = Math.max(0, Math.min(maxShift, clampedVirtual - nextDom));
    return { domScrollTop: clampedVirtual - nextShift, scrollShift: nextShift };
  }

  if (domScrollTop > maxDomScroll - RECENTER_MARGIN && scrollShift < maxShift) {
    if (maxVirtualScroll - clampedVirtual <= RECENTER_MARGIN) {
      return {
        domScrollTop: Math.min(maxDomScroll, clampedVirtual - maxShift),
        scrollShift: maxShift,
      };
    }
    const nextDom = Math.round(maxDomScroll / 2);
    const nextShift = Math.max(0, Math.min(maxShift, clampedVirtual - nextDom));
    return { domScrollTop: clampedVirtual - nextShift, scrollShift: nextShift };
  }

  return null;
}

export function computeProgrammaticScroll(
  targetVirtual: number,
  currentShift: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): ScrollPosition {
  const clampedTarget = Math.max(0, Math.min(maxVirtualScroll, targetVirtual));
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);

  if (maxShift === 0) {
    return { domScrollTop: clampedTarget, scrollShift: 0 };
  }
  if (clampedTarget === 0) {
    return { domScrollTop: 0, scrollShift: 0 };
  }
  if (clampedTarget >= maxVirtualScroll) {
    return { domScrollTop: maxDomScroll, scrollShift: maxShift };
  }

  const candidateDom = clampedTarget - currentShift;
  if (
    candidateDom >= RECENTER_MARGIN &&
    candidateDom <= maxDomScroll - RECENTER_MARGIN
  ) {
    return { domScrollTop: candidateDom, scrollShift: currentShift };
  }

  const ratio = maxVirtualScroll > 0 ? clampedTarget / maxVirtualScroll : 0;
  const approxDom = ratio * maxDomScroll;
  const nextShift = Math.max(0, Math.min(maxShift, clampedTarget - approxDom));
  return { domScrollTop: clampedTarget - nextShift, scrollShift: nextShift };
}
