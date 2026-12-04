const API_BASE = "/api/v1";

function formatDetail(detail) {
  if (!Array.isArray(detail)) {
    return detail;
  }
  return detail
    .map((err) => `${err.loc?.join(".") ?? ""}: ${err.msg}`)
    .join("\n");
}

// Make an Error from a failed response using the backend's "detail" field if present.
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

export async function getCurrentUser() {
  const response = await fetch(`${API_BASE}/auth/me`, {
    credentials: "include",
  });
  return response.ok ? response.json() : null;
}

export async function logout() {
  const response = await fetch(`${API_BASE}/auth/logout`, {
    method: "POST",
    credentials: "include",
  });
  if (!response.ok) {
    throw new Error("Failed to log out.");
  }
}

export function getChangelog() {
  return apiJson("/changelog", "Changelog request");
}

export function login() {
  window.location.href = `${API_BASE}/auth/osu`;
}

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

  // A cancelled request ends with 204 and no body.
  if (response.status === 204) {
    return null;
  }

  // If the backend takes too long, Nginx can return an HTML 504 page.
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

  // Non-JSON proxy error page (e.g. HTML 502): report its status and type.
  throw new Error(
    `Recommendation request failed with status ${response.status}. ` +
      `Server returned ${contentType || "an unknown response type"}.`
  );
}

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

export function cancelRecommendation(recommendationId) {
  return apiJson(
    `/recommend/${recommendationId}/cancel`,
    "Cancellation request",
    { method: "POST", credentials: "include" }
  );
}

// Log what the user did with a recommendation, ignoring network errors.
// keepalive lets the request finish after the user navigates away.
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
    // The event is lost.
  }
}
