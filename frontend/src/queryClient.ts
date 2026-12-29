import { QueryClient } from "@tanstack/react-query";

// Release unreferenced paginated recommendation slices promptly so long scrolling
// sessions stay within a tight memory ceiling.
export const RECOMMENDATION_PAGE_GC_TIME_MS = 60_000;

/**
 * Creates the application's TanStack Query client with defaults tuned for this app.
 */
export function createQueryClient(): QueryClient {
  const client = new QueryClient({
    defaultOptions: {
      queries: {
        // Surface backend/rate-limit errors immediately instead of hammering osu!-backed endpoints.
        retry: false,
        // Users frequently alt-tab to osu! beatmap pages; avoid unexpected refetches on return.
        refetchOnWindowFocus: false,
      },
    },
  });

  client.setQueryDefaults(["recommendationPage"], {
    gcTime: RECOMMENDATION_PAGE_GC_TIME_MS,
  });

  return client;
}
