import { describe, expect, it } from "vitest";

import {
  computeProgrammaticScroll,
  computeRecenter,
  computeScrollbarShift,
  getDomTrackHeight,
  MAX_DOM_SCROLL_HEIGHT,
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
    // Mid-track has plenty of runway — no recenter.
    expect(
      computeRecenter(20_000_000, 250_000, 19_750_000, maxDom, maxVirtual)
    ).toBeNull();

    // Near top of DOM track while far from real top -> re-center to mid-track.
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

    // Near real top -> snap shift to 0 so user can reach scrollTop === 0.
    const nearTop = computeRecenter(30_000, 10_000, 20_000, maxDom, maxVirtual);
    expect(nearTop).toEqual({ domScrollTop: 30_000, scrollShift: 0 });

    // Near bottom of DOM track while far from real bottom -> re-center to mid-track.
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

    // Near real bottom -> snap shift to maxShift so user can reach the last row.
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

    // Target within current local window preserves currentShift.
    const local = computeProgrammaticScroll(
      20_000_000,
      19_750_000,
      maxDom,
      maxVirtual
    );
    expect(local).toEqual({ domScrollTop: 250_000, scrollShift: 19_750_000 });

    // Distant target maps proportionally and preserves exact virtual offset.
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
});
