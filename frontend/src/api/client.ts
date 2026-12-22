import type {
  ChangelogEntry,
  FeedbackEvent,
  RecommendationPageResponse,
  RecommendationSettings,
  User,
} from "../types/recommendation";

const API_BASE = "/api/v1";

interface ValidationErrorItem {
  loc?: Array<string | number>;
  msg?: string;
}

interface ErrorResponseBody {
  detail?: string | ValidationErrorItem[];
}

// Backend validation errors may return `detail` as an array of `{ loc, msg }`
// entries instead of a plain string; normalize both shapes for Error messages.
function formatDetail(detail: ErrorResponseBody["detail"]): string | undefined {
  if (!Array.isArray(detail)) {
    return detail;
  }
  return detail
    .map((err) => `${err.loc?.join(".") ?? ""}: ${err.msg ?? ""}`)
    .join("\n");
}

async function responseError(
  response: Response,
  request: string
): Promise<Error> {
  const data = (await response.json().catch(() => null)) as ErrorResponseBody | null;
  return new Error(
    formatDetail(data?.detail) || `${request} failed with status ${response.status}`
  );
}

async function apiJson<T>(
  path: string,
  request: string,
  options?: RequestInit
): Promise<T> {
  const response = await fetch(`${API_BASE}${path}`, options);
  if (!response.ok) {
    throw await responseError(response, request);
  }
  return (await response.json()) as T;
}

/**
 * Fetches the currently authenticated user session.
 */
export async function getCurrentUser(): Promise<User | null> {
  const response = await fetch(`${API_BASE}/auth/me`, {
    credentials: "include",
  });
  return response.ok ? ((await response.json()) as User) : null;
}

/**
 * Ends the current authenticated session on the server.
 */
export async function logout(): Promise<void> {
  const response = await fetch(`${API_BASE}/auth/logout`, {
    method: "POST",
    credentials: "include",
  });
  if (!response.ok) {
    throw new Error("Failed to log out.");
  }
}

/**
 * Loads the public changelog entries from the backend.
 */
export function getChangelog(): Promise<ChangelogEntry[]> {
  return apiJson<ChangelogEntry[]>("/changelog", "Changelog request");
}

/**
 * Redirects the browser to start the osu! OAuth login flow.
 */
export function login(): void {
  window.location.href = `${API_BASE}/auth/osu`;
}

export interface GetRecommendationsOptions {
  signal?: AbortSignal;
  recommendationId?: string;
}

/**
 * Starts a recommendation run and returns the initial page of results,
 * or `null` if cancelled (204).
 */
export async function getRecommendations(
  body: RecommendationSettings,
  options: GetRecommendationsOptions = {}
): Promise<RecommendationPageResponse | null> {
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    ...(options.recommendationId && {
      "X-Recommendation-Id": options.recommendationId,
    }),
  };

  const response = await fetch(`${API_BASE}/recommend`, {
    method: "POST",
    credentials: "include",
    headers,
    body: JSON.stringify(body),
    signal: options.signal,
  });

  // A server-cancelled request ends with 204 and no body.
  if (response.status === 204) {
    return null;
  }

  // Long recommendation runs can hit the reverse proxy timeout and return an HTML 504 page.
  if (response.status === 504) {
    throw new Error(
      "Recommendation generation took too long. " +
        "The server timed out while waiting for the recommendations."
    );
  }

  const contentType = response.headers.get("content-type") || "";
  if (contentType.includes("application/json")) {
    if (!response.ok) {
      throw await responseError(response, "Recommendation request");
    }
    return (await response.json()) as RecommendationPageResponse;
  }

  // Non-JSON proxy error page (e.g. HTML 502): surface status and content type instead of a JSON parse failure.
  throw new Error(
    `Recommendation request failed with status ${response.status}. ` +
      `Server returned ${contentType || "an unknown response type"}.`
  );
}

export interface GetRecommendationPageOptions {
  signal?: AbortSignal;
  query?: string;
}

/**
 * Fetches a paginated slice of an existing recommendation result set, optionally filtered by query.
 */
export function getRecommendationPage(
  recommendationId: string,
  offset: number,
  limit: number,
  options: GetRecommendationPageOptions = {}
): Promise<RecommendationPageResponse> {
  const params = new URLSearchParams({
    offset: String(offset),
    limit: String(limit),
    ...(options.query && { q: options.query }),
  });

  return apiJson<RecommendationPageResponse>(
    `/recommend/${recommendationId}/page?${params}`,
    "Recommendation page request",
    { credentials: "include", signal: options.signal }
  );
}

/**
 * Requests server-side cancellation of an in-flight recommendation run.
 */
export function cancelRecommendation(
  recommendationId: string
): Promise<Record<string, unknown>> {
  return apiJson<Record<string, unknown>>(
    `/recommend/${recommendationId}/cancel`,
    "Cancellation request",
    { method: "POST", credentials: "include" }
  );
}

/**
 * Sends a fire-and-forget user interaction event (preview, details, open) to the backend.
 * Uses `keepalive` so events survive tab/page navigation and swallows errors to never disrupt UX.
 */
export async function sendFeedback(event: FeedbackEvent): Promise<void> {
  try {
    await fetch(`${API_BASE}/feedback`, {
      method: "POST",
      credentials: "include",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(event),
      keepalive: true,
    });
  } catch {
    // Telemetry is best-effort; drop failed events silently.
  }
}

/**
 * Submits an explicit user feedback mutation (dismiss, undo_dismiss, like, unlike)
 * and throws on HTTP or network failure so optimistic UI updates can roll back cleanly.
 */
export async function submitFeedback(event: FeedbackEvent): Promise<void> {
  const response = await fetch(`${API_BASE}/feedback`, {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(event),
  });
  if (!response.ok) {
    throw await responseError(response, "Feedback request");
  }
}

/**
 * Fetches the number of beatmaps currently dismissed by the signed-in player.
 */
export function getDismissedCount(): Promise<{ count: number }> {
  return apiJson<{ count: number }>("/dismissed", "Dismissed count request", {
    credentials: "include",
  });
}

/**
 * Clears all persisted beatmap dismissals for the signed-in player.
 */
export async function clearDismissedMaps(): Promise<void> {
  const response = await fetch(`${API_BASE}/dismissed`, {
    method: "DELETE",
    credentials: "include",
  });
  if (!response.ok) {
    throw await responseError(response, "Clear dismissed request");
  }
}

export interface RemotePresetResponse {
  name: string;
  settings: Partial<RecommendationSettings>;
  created_at: string;
  updated_at: string;
}

/** Lists server-saved filter presets for the authenticated player (synced with Discord). */
export function listRemotePresets(): Promise<RemotePresetResponse[]> {
  return apiJson<RemotePresetResponse[]>("/presets", "List presets request", {
    credentials: "include",
  });
}

/** Creates or overwrites a named filter preset on the server. */
export function saveRemotePreset(
  name: string,
  settings: Partial<RecommendationSettings>
): Promise<RemotePresetResponse> {
  return apiJson<RemotePresetResponse>("/presets", "Save preset request", {
    method: "PUT",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name, settings }),
  });
}

/** Deletes a named filter preset on the server (case-insensitive). */
export function deleteRemotePreset(name: string): Promise<{ deleted: boolean }> {
  return apiJson<{ deleted: boolean }>(
    `/presets/${encodeURIComponent(name)}`,
    "Delete preset request",
    {
      method: "DELETE",
      credentials: "include",
    }
  );
}
