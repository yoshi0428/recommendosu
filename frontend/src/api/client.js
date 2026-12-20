const API_BASE = "/api/v1";

// Backend validation errors may return `detail` as an array of `{ loc, msg }`
// entries instead of a plain string; normalize both shapes for Error messages.
function formatDetail(detail) {
  if (!Array.isArray(detail)) {
    return detail;
  }
  return detail
    .map((err) => `${err.loc?.join(".") ?? ""}: ${err.msg}`)
    .join("\n");
}

async function responseError(response, request) {
  const data = await response.json().catch(() => null);
  return new Error(
    formatDetail(data?.detail) || `${request} failed with status ${response.status}`
  );
}

async function apiJson(path, request, options) {
  const response = await fetch(`${API_BASE}${path}`, options);
  if (!response.ok) {
    throw await responseError(response, request);
  }
  return response.json();
}

/**
 * Fetches the currently authenticated user session.
 *
 * @returns {Promise<object | null>} User profile object, or `null` when unauthenticated.
 */
export async function getCurrentUser() {
  const response = await fetch(`${API_BASE}/auth/me`, {
    credentials: "include",
  });
  return response.ok ? response.json() : null;
}

/**
 * Ends the current authenticated session on the server.
 *
 * @returns {Promise<void>}
 * @throws {Error} When the logout endpoint returns a non-OK response.
 */
export async function logout() {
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
 *
 * @returns {Promise<Array<{ date: string, title: string, changes: string[] }>>} Changelog entries.
 * @throws {Error} When the request fails.
 */
export function getChangelog() {
  return apiJson("/changelog", "Changelog request");
}

/**
 * Redirects the browser to start the osu! OAuth login flow.
 *
 * @returns {void}
 */
export function login() {
  window.location.href = `${API_BASE}/auth/osu`;
}

/**
 * Starts a recommendation run and returns the initial page of results.
 *
 * @param {object} body - Recommendation settings payload for `POST /recommend`.
 * @param {object} [options] - Optional request controls.
 * @param {AbortSignal} [options.signal] - Signal used to abort the fetch.
 * @param {string} [options.recommendationId] - Client-generated UUID sent as
 *   `X-Recommendation-Id` so the run can be cancelled before the response returns.
 * @returns {Promise<object | null>} Initial recommendation payload, or `null` if cancelled (204).
 * @throws {Error} On gateway timeout (504), JSON API errors, or non-JSON proxy errors.
 */
export async function getRecommendations(body, options = {}) {
  const headers = {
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
    return response.json();
  }

  // Non-JSON proxy error page (e.g. HTML 502): surface status and content type instead of a JSON parse failure.
  throw new Error(
    `Recommendation request failed with status ${response.status}. ` +
      `Server returned ${contentType || "an unknown response type"}.`
  );
}

/**
 * Fetches a paginated slice of an existing recommendation result set, optionally filtered by query.
 *
 * @param {string} recommendationId - Server recommendation result identifier.
 * @param {number} offset - Zero-based row offset to fetch from.
 * @param {number} limit - Maximum number of rows to return.
 * @param {object} [options] - Optional request controls.
 * @param {AbortSignal} [options.signal] - Signal used to cancel the fetch.
 * @param {string} [options.query] - Optional search filter string.
 * @returns {Promise<object>} Page response containing `recommendations`, `total_count`, and optional `positions`.
 * @throws {Error} When the page request fails.
 */
export function getRecommendationPage(
  recommendationId,
  offset,
  limit,
  options = {}
) {
  const params = new URLSearchParams({
    offset: String(offset),
    limit: String(limit),
    ...(options.query && { q: options.query }),
  });

  return apiJson(
    `/recommend/${recommendationId}/page?${params}`,
    "Recommendation page request",
    { credentials: "include", signal: options.signal }
  );
}

/**
 * Requests server-side cancellation of an in-flight recommendation run.
 *
 * @param {string} recommendationId - Identifier matching the run's `X-Recommendation-Id`.
 * @returns {Promise<object>} Cancellation acknowledgement payload.
 * @throws {Error} When the cancellation request fails.
 */
export function cancelRecommendation(recommendationId) {
  return apiJson(
    `/recommend/${recommendationId}/cancel`,
    "Cancellation request",
    { method: "POST", credentials: "include" }
  );
}

/**
 * Sends a fire-and-forget user interaction event (preview, details, open) to the backend.
 * Uses `keepalive` so events survive tab/page navigation and swallows errors to never disrupt UX.
 *
 * @param {object} event - Telemetry payload describing the user action.
 * @returns {Promise<void>}
 */
export async function sendFeedback(event) {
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
 *
 * @param {object} event - Validated feedback payload for `POST /feedback`.
 * @returns {Promise<void>}
 * @throws {Error} When the backend returns a non-OK status or the network fails.
 */
export async function submitFeedback(event) {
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
