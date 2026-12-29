import { useCallback, useRef, useState } from "react";

import type { Recommendation } from "../types/recommendation";
import { useTimerMap } from "./useTimerMap";

export const TOAST_DURATION_MS = 5000;

export interface UndoItem {
  recommendation: Recommendation;
  position: number;
}

export interface FeedbackToast {
  id: number;
  variant: "info" | "danger";
  message: string;
  undoItem?: UndoItem;
}

/**
 * Manages auto-expiring feedback toasts (keeping only the most recent info/undo
 * toast while preserving active error toasts).
 */
export function useFeedbackToasts() {
  const [toasts, setToasts] = useState<FeedbackToast[]>([]);
  const {
    schedule: scheduleTimer,
    clear: clearTimer,
    clearAll: clearAllTimers,
  } = useTimerMap<number>();
  const toastIdRef = useRef(0);
  const activeInfoIdRef = useRef<number | null>(null);

  const clearAllToasts = useCallback(() => {
    clearAllTimers();
    activeInfoIdRef.current = null;
    setToasts([]);
  }, [clearAllTimers]);

  const dismissToast = useCallback(
    (id: number) => {
      clearTimer(id);
      if (activeInfoIdRef.current === id) {
        activeInfoIdRef.current = null;
      }
      setToasts((prev) => prev.filter((item) => item.id !== id));
    },
    [clearTimer]
  );

  const showToast = useCallback(
    (nextToast: Omit<FeedbackToast, "id">) => {
      const id = ++toastIdRef.current;
      if (nextToast.variant === "info") {
        if (activeInfoIdRef.current !== null) {
          clearTimer(activeInfoIdRef.current);
        }
        activeInfoIdRef.current = id;
      }

      setToasts((prev) => {
        // Keep only the most recent Undo toast so rapid dismissals stay tidy,
        // while preserving any active error toasts so failures are never hidden.
        const kept =
          nextToast.variant === "info"
            ? prev.filter((item) => item.variant !== "info")
            : prev;
        return [...kept, { id, ...nextToast }];
      });

      scheduleTimer(
        id,
        () => {
          if (activeInfoIdRef.current === id) {
            activeInfoIdRef.current = null;
          }
          setToasts((prev) => prev.filter((item) => item.id !== id));
        },
        TOAST_DURATION_MS
      );
      return id;
    },
    [clearTimer, scheduleTimer]
  );

  return {
    toasts,
    showToast,
    dismissToast,
    clearAllToasts,
  };
}
