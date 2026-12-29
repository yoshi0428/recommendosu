import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { getRecommendationPage, getRecommendations } from "@/api/client";
import {
  MAX_CACHED_PAGES,
  RECOMMENDATION_PAGE_SIZE,
  useRecommendationResults,
} from "@/hooks/useRecommendationResults";
import { createQueryClient } from "@/queryClient";
import type {
  RecommendationPageResponse,
  RecommendationSettings,
} from "@/types/recommendation";
import { makeRec } from "./helpers";

vi.mock("@/api/client", () => ({
  getRecommendations: vi.fn(),
  getRecommendationPage: vi.fn(),
  cancelRecommendation: vi.fn(async () => ({ cancelled: true })),
  sendFeedback: vi.fn(async () => {}),
  submitFeedback: vi.fn(async () => {}),
}));

const getRecommendationsMock = vi.mocked(getRecommendations);
const getRecommendationPageMock = vi.mocked(getRecommendationPage);

function makeSlice(offset: number, totalCount: number): RecommendationPageResponse {
  const count = Math.min(RECOMMENDATION_PAGE_SIZE, Math.max(0, totalCount - offset));
  return {
    total_count: totalCount,
    recommendations: Array.from({ length: count }, (_, idx) => {
      const slot = offset + idx;
      return makeRec({ beatmap_id: slot + 1, variant_id: slot + 1, title: `Song ${slot}` });
    }),
  };
}

beforeEach(() => {
  getRecommendationsMock.mockReset();
  getRecommendationPageMock.mockReset();
});

describe("useRecommendationResults bounded page cache", () => {
  it("evicts distant pages past MAX_CACHED_PAGES while preserving firstRow and cancelling out-of-window fetches", async () => {
    const totalCount = RECOMMENDATION_PAGE_SIZE * 50;
    const queryClient = createQueryClient();
    const wrapper = ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    );

    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-1",
      player_id: 42,
      ...makeSlice(0, totalCount),
    });
    const abortedSignals: AbortSignal[] = [];
    getRecommendationPageMock.mockImplementation((_id, offset, _limit, opts) => {
      if (offset === RECOMMENDATION_PAGE_SIZE * 49) {
        return new Promise((_resolve, reject) => {
          opts?.signal?.addEventListener("abort", () => {
            abortedSignals.push(opts.signal!);
            reject(new DOMException("Aborted", "AbortError"));
          });
        });
      }
      return Promise.resolve(makeSlice(offset, totalCount));
    });

    const { result } = renderHook(() => useRecommendationResults(), { wrapper });
    await act(async () => {
      await result.current.runRecommendations({ player_id: 42 } as RecommendationSettings);
    });
    expect(result.current.result.firstRow?.title).toBe("Song 0");

    for (let page = 1; page <= MAX_CACHED_PAGES + 4; page++) {
      const start = page * RECOMMENDATION_PAGE_SIZE;
      act(() => {
        result.current.loadRange(start, start + 20);
      });
      await waitFor(() => expect(result.current.result.loadedPages.has(page)).toBe(true));
    }

    expect(result.current.result.loadedPages.size).toBeLessThanOrEqual(MAX_CACHED_PAGES);
    expect(result.current.result.firstRow?.title).toBe("Song 0");

    act(() => {
      result.current.loadRange(RECOMMENDATION_PAGE_SIZE * 49, RECOMMENDATION_PAGE_SIZE * 49 + 10);
    });
    act(() => {
      result.current.loadRange(RECOMMENDATION_PAGE_SIZE * 5, RECOMMENDATION_PAGE_SIZE * 5 + 10);
    });
    await waitFor(() => expect(abortedSignals.length).toBeGreaterThan(0));
  });
});
