import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { getCurrentUser, logout } from "../api/client";
import type { User } from "../types/recommendation";

const AUTH_QUERY_KEY = ["auth", "me"] as const;

export interface UseAuthResult {
  user: User | null;
  loading: boolean;
  logout: () => Promise<void>;
}

/**
 * Manages the authenticated osu! user session via TanStack Query.
 */
export function useAuth(): UseAuthResult {
  const queryClient = useQueryClient();

  const { data: user = null, isPending } = useQuery<User | null>({
    queryKey: AUTH_QUERY_KEY,
    queryFn: async () => {
      try {
        return await getCurrentUser();
      } catch {
        // Treat unreachable auth checks as signed out so the login screen remains usable.
        return null;
      }
    },
    // Session state only changes via full-page OAuth redirect or logoutMutation, so never background-refetch.
    staleTime: Infinity,
  });

  // Errors propagate to the caller so the page can display a dismissible alert.
  const logoutMutation = useMutation({
    mutationFn: logout,
    onSuccess: () => {
      queryClient.setQueryData(AUTH_QUERY_KEY, null);
    },
  });

  return {
    user,
    loading: isPending,
    logout: () => logoutMutation.mutateAsync(),
  };
}
