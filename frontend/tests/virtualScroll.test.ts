import { describe, expect, it } from "vitest";

import {
  computeProgrammaticScroll,
  computeRecenter,
  computeScrollbarShift,
  computeThumbMetrics,
  computeVirtualOffsetFromThumbTop,
  computeVisibleRange,
  getDomTrackHeight,
  isLargeScrollJump,
  MAX_DOM_SCROLL_HEIGHT,
  MIN_SCROLLBAR_THUMB_PX,
  RECENTER_MARGIN,
} from "@/utils/virtualScroll";

describe("virtualScroll", () => {
  const viewport = 800;
  const maxDom = MAX_DOM_SCROLL_HEIGHT - viewport; // 499,200
  const virtualTotal = 40_000_000;
  const maxVirtual = virtualTotal - viewport; // 39,999,200
  const maxShift = maxVirtual - maxDom; // 39,500,000

  it("caps DOM track height at MAX_DOM_SCROLL_HEIGHT", () => {
    expect(getDomTrackHeight(0)).toBe(0);
    expect(getDomTrackHeight(120_000)).toBe(120_000);
    expect(getDomTrackHeight(40_000_000)).toBe(MAX_DOM_SCROLL_HEIGHT);
  });

  it("computes O(1) visible ranges with overscan clamping", () => {
    expect(computeVisibleRange(0, 800, 0, 67, 10)).toBeNull();
    expect(computeVisibleRange(0, 800, 10_000_000, 67, 10)).toEqual({
      startIndex: 0,
      endIndex: 22,
    });
    expect(computeVisibleRange(670_000_000 - 800, 800, 10_000_000, 67, 10)).toEqual({
      startIndex: 9_999_978,
      endIndex: 9_999_999,
    });
  });

  it("detects large single-frame jumps on compressed tracks", () => {
    expect(isLargeScrollJump(600, 800)).toBe(false);
    expect(isLargeScrollJump(2000, 800)).toBe(false);
    expect(isLargeScrollJump(8001, 800)).toBe(true);
    expect(isLargeScrollJump(250_000, 800)).toBe(true);
  });

  it("maps scrollbar drag positions proportionally across the full virtual range", () => {
    expect(computeScrollbarShift(0, maxDom, maxVirtual)).toBe(0);
    expect(computeScrollbarShift(maxDom, maxDom, maxVirtual)).toBe(maxShift);

    const midDom = maxDom / 2;
    const midShift = computeScrollbarShift(midDom, maxDom, maxVirtual);
    expect(midDom + midShift).toBeCloseTo(maxVirtual / 2, 5);

    // Uncompressed list never shifts.
    expect(computeScrollbarShift(5000, 10_000, 10_000)).toBe(0);
  });

  it("re-centers silently near track boundaries while preserving exact virtualOffset", () => {
    expect(
      computeRecenter(20_000_000, 250_000, 19_750_000, maxDom, maxVirtual)
    ).toBeNull();

    const upVirtual = 20_000_000;
    const up = computeRecenter(
      upVirtual,
      RECENTER_MARGIN - 1000,
      upVirtual - (RECENTER_MARGIN - 1000),
      maxDom,
      maxVirtual
    );
    expect(up).not.toBeNull();
    expect(up!.domScrollTop + up!.scrollShift).toBe(upVirtual);
    expect(up!.domScrollTop).toBe(Math.round(maxDom / 2));

    const nearTop = computeRecenter(30_000, 10_000, 20_000, maxDom, maxVirtual);
    expect(nearTop).toEqual({ domScrollTop: 30_000, scrollShift: 0 });

    const downVirtual = 20_000_000;
    const downDom = maxDom - RECENTER_MARGIN + 1000;
    const down = computeRecenter(
      downVirtual,
      downDom,
      downVirtual - downDom,
      maxDom,
      maxVirtual
    );
    expect(down).not.toBeNull();
    expect(down!.domScrollTop + down!.scrollShift).toBe(downVirtual);
    expect(down!.domScrollTop).toBe(Math.round(maxDom / 2));

    const nearBottomVirtual = maxVirtual - 20_000;
    const nearBottom = computeRecenter(
      nearBottomVirtual,
      maxDom - 10_000,
      nearBottomVirtual - (maxDom - 10_000),
      maxDom,
      maxVirtual
    );
    expect(nearBottom).toEqual({
      domScrollTop: nearBottomVirtual - maxShift,
      scrollShift: maxShift,
    });
  });

  it("handles programmatic scroll targets cleanly at top, bottom, local, and distant offsets", () => {
    expect(computeProgrammaticScroll(0, 10_000_000, maxDom, maxVirtual)).toEqual({
      domScrollTop: 0,
      scrollShift: 0,
    });
    expect(
      computeProgrammaticScroll(maxVirtual, 0, maxDom, maxVirtual)
    ).toEqual({
      domScrollTop: maxDom,
      scrollShift: maxShift,
    });

    const local = computeProgrammaticScroll(
      20_000_000,
      19_750_000,
      maxDom,
      maxVirtual
    );
    expect(local).toEqual({ domScrollTop: 250_000, scrollShift: 19_750_000 });

    const distant = computeProgrammaticScroll(
      15_000_000,
      0,
      maxDom,
      maxVirtual
    );
    expect(distant.domScrollTop + distant.scrollShift).toBe(15_000_000);
    expect(distant.domScrollTop).toBeGreaterThanOrEqual(0);
    expect(distant.domScrollTop).toBeLessThanOrEqual(maxDom);
  });

  it("computes custom scrollbar thumb metrics and inverse drag offsets accurately", () => {
    const atTop = computeThumbMetrics(0, 800, 670_000_000, 700);
    expect(atTop.thumbHeight).toBe(MIN_SCROLLBAR_THUMB_PX);
    expect(atTop.thumbTop).toBe(0);
    expect(atTop.ratio).toBe(0);

    const maxVirt = 670_000_000 - 800;
    const atMid = computeThumbMetrics(maxVirt / 2, 800, 670_000_000, 700);
    expect(atMid.ratio).toBeCloseTo(0.5, 5);
    expect(atMid.thumbTop).toBeCloseTo((700 - MIN_SCROLLBAR_THUMB_PX) / 2, 5);

    const roundTrip = computeVirtualOffsetFromThumbTop(
      atMid.thumbTop,
      700,
      atMid.thumbHeight,
      maxVirt
    );
    expect(roundTrip).toBeCloseTo(maxVirt / 2, 0);

    expect(
      computeVirtualOffsetFromThumbTop(700, 700, MIN_SCROLLBAR_THUMB_PX, maxVirt)
    ).toBe(maxVirt);
  });
});
