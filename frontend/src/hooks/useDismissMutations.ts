import { useCallback, useEffect, useRef, useState } from "react";

import { submitFeedback } from "../api/client";
import type {
  EntityId,
  FeedbackEvent,
  FeedbackEventType,
  Recommendation,
} from "../types/recommendation";
import { formatBeatmapTitle, variantKeyOf } from "../utils/recommendation";
import type { FeedbackToast } from "./useFeedbackToasts";
import { useTimerMap } from "./useTimerMap";

// Matches CSS collapse/fade-out transition on dismissed recommendation rows.
export const DISMISS_ANIMATION_MS = 180;

const addToSet = <T,>(set: Set<T>, item: T): Set<T> => {
  if (set.has(item)) return set;
  const next = new Set(set);
  next.add(item);
  return next;
};

const removeFromSet = <T,>(set: Set<T>, item: T): Set<T> => {
  if (!set.has(item)) return set;
  const next = new Set(set);
  next.delete(item);
  return next;
};

export interface UseDismissMutationsParams {
  resolveOriginalPosition: (recommendation: Recommendation) => number;
  buildFeedbackPayload: (
    eventType: FeedbackEventType,
    recommendation: Recommendation,
    positionOverride?: number
  ) => FeedbackEvent | null;
  showToast: (toast: Omit<FeedbackToast, "id">) => number;
  dismissToast: (id: number) => void;
}

/**
 * Manages optimistic dismiss & undo-dismiss feedback, fade-out timers,
 * and automatic rollback toasts on server error.
 */
export function useDismissMutations({
  resolveOriginalPosition,
  buildFeedbackPayload,
  showToast,
  dismissToast,
}: UseDismissMutationsParams) {
  const [dismissedIds, setDismissedIds] = useState<Set<EntityId>>(() => new Set());
  const [dismissingIds, setDismissingIds] = useState<Set<EntityId>>(() => new Set());
  // Mirror dismiss sets in refs so handleDismiss stays referentially stable
  // and does not invalidate React.memo on visible rows during a dismiss.
  const dismissedIdsRef = useRef(dismissedIds);
  const dismissingIdsRef = useRef(dismissingIds);

  useEffect(() => {
    dismissedIdsRef.current = dismissedIds;
  }, [dismissedIds]);

  useEffect(() => {
    dismissingIdsRef.current = dismissingIds;
  }, [dismissingIds]);

  const {
    schedule: scheduleDismissTimer,
    clear: clearDismissTimer,
    clearAll: clearAllDismissTimers,
  } = useTimerMap<EntityId>();

  const restoreKey = useCallback(
    (key: EntityId) => {
      clearDismissTimer(key);
      dismissingIdsRef.current = removeFromSet(dismissingIdsRef.current, key);
      dismissedIdsRef.current = removeFromSet(dismissedIdsRef.current, key);
      setDismissingIds((prev) => removeFromSet(prev, key));
      setDismissedIds((prev) => removeFromSet(prev, key));
    },
    [clearDismissTimer]
  );

  const resetDismissals = useCallback(() => {
    clearAllDismissTimers();
    const empty = new Set<EntityId>();
    dismissedIdsRef.current = empty;
    dismissingIdsRef.current = empty;
    setDismissedIds(empty);
    setDismissingIds(empty);
  }, [clearAllDismissTimers]);

  const handleDismiss = useCallback(
    (recommendation: Recommendation) => {
      const key = variantKeyOf(recommendation);
      if (
        key === undefined ||
        dismissedIdsRef.current.has(key) ||
        dismissingIdsRef.current.has(key)
      ) {
        return;
      }
      const position = resolveOriginalPosition(recommendation);
      const payload = buildFeedbackPayload("dismiss", recommendation, position);
      if (!payload) return;

      dismissingIdsRef.current = addToSet(dismissingIdsRef.current, key);
      setDismissingIds((prev) => addToSet(prev, key));
      scheduleDismissTimer(
        key,
        () => {
          setDismissingIds((prev) => removeFromSet(prev, key));
          setDismissedIds((prev) => addToSet(prev, key));
        },
        DISMISS_ANIMATION_MS
      );

      const undoToastId = showToast({
        variant: "info",
        message: `Dismissed ${formatBeatmapTitle(recommendation)}`,
        undoItem: { recommendation, position },
      });

      void submitFeedback(payload).catch(() => {
        dismissToast(undoToastId);
        restoreKey(key);
        showToast({
          variant: "danger",
          message: `Couldn't dismiss ${formatBeatmapTitle(recommendation)}. Restored to list.`,
        });
      });
    },
    [
      resolveOriginalPosition,
      buildFeedbackPayload,
      scheduleDismissTimer,
      showToast,
      dismissToast,
      restoreKey,
    ]
  );

  const handleUndoDismiss = useCallback(
    (toastItem: FeedbackToast | null | undefined) => {
      const undoItem = toastItem?.undoItem;
      if (!undoItem || !toastItem) return;

      const { recommendation, position } = undoItem;
      const payload = buildFeedbackPayload("undo_dismiss", recommendation, position);
      if (!payload) {
        dismissToast(toastItem.id);
        return;
      }

      const key = variantKeyOf(recommendation);
      if (key === undefined) return;

      restoreKey(key);
      dismissToast(toastItem.id);

      void submitFeedback(payload).catch(() => {
        dismissedIdsRef.current = addToSet(dismissedIdsRef.current, key);
        setDismissedIds((prev) => addToSet(prev, key));
        showToast({
          variant: "danger",
          message: `Couldn't undo dismiss for ${formatBeatmapTitle(recommendation)}.`,
        });
      });
    },
    [buildFeedbackPayload, dismissToast, restoreKey, showToast]
  );

  return {
    dismissedIds,
    dismissingIds,
    resetDismissals,
    handleDismiss,
    handleUndoDismiss,
  };
}
