// Tests for src/api/client.ts: the functions that send requests to the backend.

import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  cancelRecommendation,
  getChangelog,
  getCurrentUser,
  getRecommendationPage,
  getRecommendations,
  login,
  logout,
  sendFeedback,
  submitFeedback,
} from "@/api/client";
import type { FeedbackEvent, RecommendationSettings } from "@/types/recommendation";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

let fetchMock: ReturnType<typeof vi.fn<typeof fetch>>;

beforeEach(() => {
  fetchMock = vi.fn<typeof fetch>();
  vi.stubGlobal("fetch", fetchMock);
});

// The URL and the options of the n-th fetch call.
function fetchCall(n = 0) {
  const [url, options] = fetchMock.mock.calls[n];
  return { url, options: options ?? {} };
}

const EMPTY_SETTINGS = {} as RecommendationSettings;

describe("getRecommendations", () => {
  it("POSTs the settings with the recommendation ID header", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ recommendation_id: "abc", recommendations: [] })
    );
    const signal = new AbortController().signal;

    const data = await getRecommendations(
      { beatmap_statuses: ["ranked", "loved"] } as RecommendationSettings,
      { recommendationId: "abc", signal }
    );

    expect(data?.recommendation_id).toBe("abc");

    const { url, options } = fetchCall();
    expect(url).toBe("/api/v1/recommend");
    expect(options.method).toBe("POST");
    expect(options.credentials).toBe("include");
    expect(
      (options.headers as Record<string, string>)["X-Recommendation-Id"]
    ).toBe("abc");
    expect(JSON.parse(String(options.body))).toEqual({
      beatmap_statuses: ["ranked", "loved"],
    });
    expect(options.signal).toBe(signal);
  });

  it("shows the backend's error message", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ detail: "osu! player 1 was not found." }, 404)
    );

    await expect(getRecommendations(EMPTY_SETTINGS)).rejects.toThrow(
      "osu! player 1 was not found."
    );
  });

  it("formats FastAPI validation errors (422) readably", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse(
        {
          detail: [
            {
              loc: ["body", "min_year"],
              msg: "Input should be greater than or equal to 2007",
            },
            { loc: ["body", "beatmap_statuses"], msg: "Field required" },
          ],
        },
        422
      )
    );

    await expect(getRecommendations(EMPTY_SETTINGS)).rejects.toThrow(
      "body.min_year: Input should be greater than or equal to 2007\nbody.beatmap_statuses: Field required"
    );
  });

  it("explains an nginx timeout instead of failing to parse HTML", async () => {
    fetchMock.mockResolvedValue(
      new Response("<html>504 Gateway Time-out</html>", {
        status: 504,
        headers: { "Content-Type": "text/html" },
      })
    );

    await expect(getRecommendations(EMPTY_SETTINGS)).rejects.toThrow(
      "took too long"
    );
  });

  it("rejects other non-JSON responses with the status", async () => {
    fetchMock.mockResolvedValue(
      new Response("<html>Bad Gateway</html>", {
        status: 502,
        headers: { "Content-Type": "text/html" },
      })
    );

    await expect(getRecommendations(EMPTY_SETTINGS)).rejects.toThrow(
      "status 502. Server returned text/html"
    );
  });

  it("returns null for a cancelled request (204, no body)", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }));

    await expect(getRecommendations(EMPTY_SETTINGS)).resolves.toBeNull();
  });

  it("passes an abort through as an AbortError", async () => {
    fetchMock.mockRejectedValue(new DOMException("aborted", "AbortError"));

    await expect(getRecommendations(EMPTY_SETTINGS)).rejects.toMatchObject({
      name: "AbortError",
    });
  });
});

describe("getRecommendationPage", () => {
  it("requests the right slice", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ total_count: 5000, recommendations: [] })
    );

    await getRecommendationPage("abc", 2000, 1000);

    expect(fetchCall().url).toBe(
      "/api/v1/recommend/abc/page?offset=2000&limit=1000"
    );
  });

  it("includes the search query when provided", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({
        total_count: 3,
        recommendations: [],
        positions: [5, 12, 40],
      })
    );

    await getRecommendationPage("abc", 0, 1000, { query: "raise my sword" });

    expect(fetchCall().url).toBe(
      "/api/v1/recommend/abc/page?offset=0&limit=1000&q=raise+my+sword"
    );
  });

  it("surfaces an expired result", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse(
        {
          detail:
            "Recommendation result expired or not found. Run the recommender again.",
        },
        404
      )
    );

    await expect(getRecommendationPage("abc", 0, 1000)).rejects.toThrow(
      "expired"
    );
  });

  it("falls back to the status for non-JSON errors", async () => {
    fetchMock.mockResolvedValue(new Response("oops", { status: 500 }));

    await expect(getRecommendationPage("abc", 0, 1000)).rejects.toThrow(
      "status 500"
    );
  });
});

describe("cancelRecommendation", () => {
  it("POSTs to the cancel endpoint", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ recommendation_id: "abc", cancelled: true })
    );

    expect(await cancelRecommendation("abc")).toEqual({
      recommendation_id: "abc",
      cancelled: true,
    });
    expect(fetchCall().url).toBe("/api/v1/recommend/abc/cancel");
    expect(fetchCall().options.method).toBe("POST");
  });

  it("throws with the backend's message", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ detail: "Not authenticated." }, 401)
    );

    await expect(cancelRecommendation("abc")).rejects.toThrow(
      "Not authenticated."
    );
  });
});

describe("getChangelog", () => {
  it("GETs the public changelog", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse([{ date: "2026-11-01", title: "x", body: "details" }])
    );

    await expect(getChangelog()).resolves.toHaveLength(1);
    expect(fetchCall().url).toBe("/api/v1/changelog");
  });

  it("throws with the status when it fails", async () => {
    fetchMock.mockResolvedValue(new Response("boom", { status: 500 }));

    await expect(getChangelog()).rejects.toThrow("status 500");
  });
});

describe("auth helpers", () => {
  it("getCurrentUser returns the player when logged in", async () => {
    fetchMock.mockResolvedValue(jsonResponse({ player_id: 100 }));
    expect(await getCurrentUser()).toEqual({ player_id: 100 });
  });

  it("getCurrentUser returns null when logged out", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ detail: "Not authenticated." }, 401)
    );
    expect(await getCurrentUser()).toBeNull();
  });

  it("logout succeeds when the server returns ok", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }));
    await expect(logout()).resolves.toBeUndefined();
    expect(fetchCall().url).toBe("/api/v1/auth/logout");
    expect(fetchCall().options.method).toBe("POST");
  });

  it("logout throws if the server refuses", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 500 }));
    await expect(logout()).rejects.toThrow("Failed to log out.");
  });

  it("login redirects to the osu! OAuth endpoint", () => {
    const locationMock = { href: "http://localhost/" };
    Object.defineProperty(window, "location", {
      configurable: true,
      value: locationMock,
    });

    login();

    expect(locationMock.href).toBe("/api/v1/auth/osu");
  });
});

describe("feedback helpers", () => {
  const EVENT: FeedbackEvent = {
    event_type: "open",
    recommendation_id: "rec-1",
    variant_id: 10,
    position: 0,
    for_player_id: 42,
    final_score: 0.9,
  };

  it("sendFeedback POSTs with keepalive and swallows network errors", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }));

    await sendFeedback(EVENT);

    const { url, options } = fetchCall();
    expect(url).toBe("/api/v1/feedback");
    expect(options.method).toBe("POST");
    expect(options.keepalive).toBe(true);
    expect(JSON.parse(String(options.body))).toEqual(EVENT);

    fetchMock.mockRejectedValue(new Error("offline"));
    await expect(sendFeedback(EVENT)).resolves.toBeUndefined();
  });

  it("submitFeedback resolves on ok and throws responseError on failure", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 200 }));
    await expect(submitFeedback(EVENT)).resolves.toBeUndefined();

    fetchMock.mockResolvedValue(
      jsonResponse({ detail: "Invalid feedback event" }, 400)
    );
    await expect(submitFeedback(EVENT)).rejects.toThrow(
      "Invalid feedback event"
    );
  });
});
