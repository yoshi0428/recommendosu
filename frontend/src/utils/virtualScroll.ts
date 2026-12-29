/**
 * O(1) virtual scroll and compressed-track helpers for lists up to 10M+ rows.
 *
 * Capping the DOM scroll track to MAX_DOM_SCROLL_HEIGHT keeps DOM coordinates
 * and CSS transforms within float32 sub-pixel precision while preserving 1:1
 * wheel/trackpad/touch scrolling and proportional VirtualScrollbar scrubbing.
 */

export const MAX_DOM_SCROLL_HEIGHT = 500_000;
export const RECENTER_MARGIN = 50_000;
export const MIN_SCROLLBAR_THUMB_PX = 44;

export interface ScrollPosition {
  domScrollTop: number;
  scrollShift: number;
}

export interface VisibleRange {
  startIndex: number;
  endIndex: number;
}

export interface ScrollbarThumbMetrics {
  thumbHeight: number;
  thumbTop: number;
  ratio: number;
}

export function getDomTrackHeight(virtualTotalHeight: number): number {
  return Math.min(Math.max(0, virtualTotalHeight), MAX_DOM_SCROLL_HEIGHT);
}

/** Computes the inclusive [startIndex, endIndex] row window in O(1) time. */
export function computeVisibleRange(
  virtualOffset: number,
  viewportHeight: number,
  totalCount: number,
  rowHeight: number,
  overscan: number
): VisibleRange | null {
  if (totalCount <= 0 || rowHeight <= 0) return null;
  const safeOffset = Math.max(0, virtualOffset);
  const safeViewport = Math.max(1, viewportHeight);
  return {
    startIndex: Math.max(0, Math.floor(safeOffset / rowHeight) - overscan),
    endIndex: Math.min(
      totalCount - 1,
      Math.ceil((safeOffset + safeViewport) / rowHeight) + overscan
    ),
  };
}

/** Detects a sudden single-frame jump (> 4 viewports / 8,000px) on a compressed track. */
export function isLargeScrollJump(
  domDelta: number,
  viewportHeight: number
): boolean {
  return domDelta > Math.max(viewportHeight * 4, 8000);
}

export function computeScrollbarShift(
  domScrollTop: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): number {
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  if (maxShift === 0 || maxDomScroll <= 0) return 0;
  const ratio = Math.max(0, Math.min(1, domScrollTop / maxDomScroll));
  return Math.max(0, Math.min(maxShift, ratio * maxVirtualScroll - domScrollTop));
}

export function computeRecenter(
  virtualOffset: number,
  domScrollTop: number,
  scrollShift: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): ScrollPosition | null {
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  if (maxShift === 0 || maxDomScroll <= RECENTER_MARGIN * 2) return null;

  const clamped = Math.max(0, Math.min(maxVirtualScroll, virtualOffset));
  const recenterMid = () => {
    const nextShift = Math.max(
      0,
      Math.min(maxShift, clamped - Math.round(maxDomScroll / 2))
    );
    return { domScrollTop: clamped - nextShift, scrollShift: nextShift };
  };

  if (domScrollTop < RECENTER_MARGIN && scrollShift > 0) {
    return clamped <= RECENTER_MARGIN
      ? { domScrollTop: clamped, scrollShift: 0 }
      : recenterMid();
  }
  if (domScrollTop > maxDomScroll - RECENTER_MARGIN && scrollShift < maxShift) {
    return maxVirtualScroll - clamped <= RECENTER_MARGIN
      ? { domScrollTop: Math.min(maxDomScroll, clamped - maxShift), scrollShift: maxShift }
      : recenterMid();
  }
  return null;
}

export function computeProgrammaticScroll(
  targetVirtual: number,
  currentShift: number,
  maxDomScroll: number,
  maxVirtualScroll: number
): ScrollPosition {
  const clamped = Math.max(0, Math.min(maxVirtualScroll, targetVirtual));
  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  if (maxShift === 0 || clamped === 0) return { domScrollTop: clamped, scrollShift: 0 };
  if (clamped >= maxVirtualScroll) return { domScrollTop: maxDomScroll, scrollShift: maxShift };

  const candidateDom = clamped - currentShift;
  if (candidateDom >= RECENTER_MARGIN && candidateDom <= maxDomScroll - RECENTER_MARGIN) {
    return { domScrollTop: candidateDom, scrollShift: currentShift };
  }
  const approxDom = (maxVirtualScroll > 0 ? clamped / maxVirtualScroll : 0) * maxDomScroll;
  const nextShift = Math.max(0, Math.min(maxShift, clamped - approxDom));
  return { domScrollTop: clamped - nextShift, scrollShift: nextShift };
}

/** Computes thumb geometry for the custom virtual scrollbar rail. */
export function computeThumbMetrics(
  virtualOffset: number,
  viewportHeight: number,
  virtualTotalHeight: number,
  trackHeight: number,
  minThumbHeight = MIN_SCROLLBAR_THUMB_PX
): ScrollbarThumbMetrics {
  const safeTrack = Math.max(0, trackHeight);
  const maxVirtualScroll = Math.max(0, virtualTotalHeight - viewportHeight);
  if (safeTrack === 0 || maxVirtualScroll <= 0) {
    return { thumbHeight: safeTrack, thumbTop: 0, ratio: 0 };
  }
  const thumbHeight = Math.min(
    safeTrack,
    Math.max(Math.min(minThumbHeight, safeTrack), (viewportHeight / virtualTotalHeight) * safeTrack)
  );
  const ratio = Math.max(0, Math.min(1, virtualOffset / maxVirtualScroll));
  return { thumbHeight, thumbTop: ratio * Math.max(0, safeTrack - thumbHeight), ratio };
}

/** Maps a thumb top position inside the custom scrollbar rail back to a virtual offset. */
export function computeVirtualOffsetFromThumbTop(
  thumbTop: number,
  trackHeight: number,
  thumbHeight: number,
  maxVirtualScroll: number
): number {
  const maxThumbTop = Math.max(0, trackHeight - thumbHeight);
  if (maxThumbTop === 0 || maxVirtualScroll <= 0) return 0;
  return Math.max(0, Math.min(1, thumbTop / maxThumbTop)) * maxVirtualScroll;
}
