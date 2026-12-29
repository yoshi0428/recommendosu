import { useCallback, useEffect, useRef } from "react";

/**
 * Manages a keyed map of `setTimeout` handles with automatic cleanup on unmount.
 */
export function useTimerMap<K>() {
  const timersRef = useRef<Map<K, ReturnType<typeof setTimeout>>>(new Map());

  const clear = useCallback((key: K) => {
    const timer = timersRef.current.get(key);
    if (timer !== undefined) {
      clearTimeout(timer);
      timersRef.current.delete(key);
    }
  }, []);

  const schedule = useCallback(
    (key: K, callback: () => void, delayMs: number) => {
      clear(key);
      const timerId = setTimeout(() => {
        timersRef.current.delete(key);
        callback();
      }, delayMs);
      timersRef.current.set(key, timerId);
    },
    [clear]
  );

  const clearAll = useCallback(() => {
    timersRef.current.forEach((timerId) => clearTimeout(timerId));
    timersRef.current.clear();
  }, []);

  useEffect(() => clearAll, [clearAll]);

  return { schedule, clear, clearAll };
}

/**
 * Manages a single `setTimeout` handle with automatic replacement and unmount cleanup.
 */
export function useTimeout() {
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clear = useCallback(() => {
    if (timerRef.current !== null) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
  }, []);

  const schedule = useCallback(
    (callback: () => void, delayMs: number) => {
      clear();
      timerRef.current = setTimeout(() => {
        timerRef.current = null;
        callback();
      }, delayMs);
    },
    [clear]
  );

  useEffect(() => clear, [clear]);

  return { schedule, clear };
}
