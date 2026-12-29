import {
  type PointerEvent as ReactPointerEvent,
  useCallback,
  useEffect,
  useRef,
  useState,
} from "react";

import {
  computeThumbMetrics,
  computeVirtualOffsetFromThumbTop,
} from "../../utils/virtualScroll";

export interface VirtualScrollbarProps {
  controlsId: string;
  virtualOffset: number;
  viewportHeight: number;
  virtualTotalHeight: number;
  totalCount: number;
  rowHeight: number;
  topInsetPx: number;
  onScrollToOffset: (nextVirtualOffset: number) => void;
  onScrubStateChange?: (scrubbing: boolean) => void;
}

/**
 * Interactive virtual scrollbar rail for large recommendation lists (up to 10M+ rows).
 * Keeps a comfortable, easy-to-grab thumb, maps track clicks and drags directly
 * across 0-100% of the virtual range, and displays a live row-position pill while scrubbing.
 */
function VirtualScrollbar({
  controlsId,
  virtualOffset,
  viewportHeight,
  virtualTotalHeight,
  totalCount,
  rowHeight,
  topInsetPx,
  onScrollToOffset,
  onScrubStateChange,
}: Readonly<VirtualScrollbarProps>) {
  const trackRef = useRef<HTMLDivElement | null>(null);
  const dragOffsetRef = useRef<number | null>(null);
  const scrubbingRef = useRef(false);
  const onScrubStateChangeRef = useRef(onScrubStateChange);
  const [trackHeight, setTrackHeight] = useState(0);
  const [isDragging, setIsDragging] = useState(false);

  useEffect(() => {
    onScrubStateChangeRef.current = onScrubStateChange;
  }, [onScrubStateChange]);

  const setScrubbing = useCallback((active: boolean) => {
    if (scrubbingRef.current !== active) {
      scrubbingRef.current = active;
      onScrubStateChangeRef.current?.(active);
    }
  }, []);

  useEffect(() => () => setScrubbing(false), [setScrubbing]);

  const maxVirtualScroll = Math.max(0, virtualTotalHeight - viewportHeight);
  const isScrollable = maxVirtualScroll > 0 && totalCount > 0;

  useEffect(() => {
    const node = trackRef.current;
    if (!node) return;
    const syncHeight = () => setTrackHeight(node.clientHeight);
    syncHeight();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(syncHeight);
    observer.observe(node);
    return () => observer.disconnect();
  }, [isScrollable]);

  const effectiveTrackHeight = trackHeight || Math.max(1, viewportHeight);
  const { thumbHeight, thumbTop } = computeThumbMetrics(
    virtualOffset,
    viewportHeight,
    virtualTotalHeight,
    effectiveTrackHeight
  );

  const jumpFromClientY = useCallback(
    (clientY: number, grabOffsetPx: number) => {
      const node = trackRef.current;
      if (!node) return;
      const rect = node.getBoundingClientRect();
      const height = rect.height || effectiveTrackHeight;
      const nextThumbTop = clientY - rect.top - grabOffsetPx;
      const nextVirtual = computeVirtualOffsetFromThumbTop(
        nextThumbTop,
        height,
        thumbHeight,
        maxVirtualScroll
      );
      onScrollToOffset(nextVirtual);
    },
    [effectiveTrackHeight, thumbHeight, maxVirtualScroll, onScrollToOffset]
  );

  const handleTrackPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (e.button !== 0 && e.pointerType === "mouse") return;
    e.preventDefault();
    const node = trackRef.current;
    if (!node) return;
    node.setPointerCapture?.(e.pointerId);

    const rect = node.getBoundingClientRect();
    const clickY = e.clientY - rect.top;
    const insideThumb = clickY >= thumbTop && clickY <= thumbTop + thumbHeight;
    const grabOffset = insideThumb ? clickY - thumbTop : thumbHeight / 2;

    dragOffsetRef.current = grabOffset;
    setIsDragging(true);
    if (insideThumb) {
      setScrubbing(true);
    } else {
      jumpFromClientY(e.clientY, grabOffset);
    }
  };

  const handleTrackPointerMove = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (dragOffsetRef.current === null) return;
    e.preventDefault();
    setScrubbing(true);
    jumpFromClientY(e.clientY, dragOffsetRef.current);
  };

  const handleTrackPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (dragOffsetRef.current === null) return;
    dragOffsetRef.current = null;
    setIsDragging(false);
    trackRef.current?.releasePointerCapture?.(e.pointerId);
    setScrubbing(false);
  };

  if (!isScrollable) {
    return null;
  }

  const currentRow = Math.min(
    totalCount,
    Math.max(1, Math.floor(virtualOffset / rowHeight) + 1)
  );
  const pillTop = Math.max(
    4,
    Math.min(effectiveTrackHeight - 28, thumbTop + thumbHeight / 2 - 14)
  );

  return (
    <div
      ref={trackRef}
      role="scrollbar"
      aria-controls={controlsId}
      aria-label="Recommendations scroll position"
      aria-orientation="vertical"
      aria-valuemin={1}
      aria-valuemax={totalCount}
      aria-valuenow={currentRow}
      className={`virtual-scrollbar${isDragging ? " is-dragging" : ""}`}
      style={{
        top: `${topInsetPx}px`,
      }}
      onPointerDown={handleTrackPointerDown}
      onPointerMove={handleTrackPointerMove}
      onPointerUp={handleTrackPointerUp}
      onPointerCancel={handleTrackPointerUp}
    >
      <div
        className="virtual-scrollbar-thumb"
        style={{
          height: `${thumbHeight}px`,
          transform: `translate3d(0, ${thumbTop}px, 0)`,
        }}
      />
      {isDragging && (
        <div
          className="virtual-scrollbar-pill tabular-nums"
          style={{ transform: `translate3d(0, ${pillTop}px, 0)` }}
          aria-live="off"
        >
          #{currentRow.toLocaleString()} / {totalCount.toLocaleString()}
        </div>
      )}
    </div>
  );
}

export default VirtualScrollbar;
