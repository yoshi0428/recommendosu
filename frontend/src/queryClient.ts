import { QueryClient } from "@tanstack/react-query";

/**
 * Creates the application's TanStack Query client with defaults tuned for this app.
 */
export function createQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        // Surface backend/rate-limit errors immediately instead of hammering osu!-backed endpoints.
        retry: false,
        // Users frequently alt-tab to osu! beatmap pages; avoid unexpected refetches on return.
        refetchOnWindowFocus: false,
      },
    },
  });
}
