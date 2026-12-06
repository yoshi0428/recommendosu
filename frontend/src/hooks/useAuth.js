import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { getCurrentUser, logout } from "../api/client";

const AUTH_QUERY_KEY = ["auth", "me"];

/**
 * Manages the authenticated osu! user session via TanStack Query.
 *
 * @returns {{
 *   user: object | null,
 *   loading: boolean,
 *   logout: () => Promise<void>
 * }} Current user (or `null` when signed out), initial loading flag, and logout trigger.
 */
export function useAuth() {
  const queryClient = useQueryClient();

  const { data: user = null, isPending } = useQuery({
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
