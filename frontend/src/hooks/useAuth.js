import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { getCurrentUser, logout } from "../api/client";

const AUTH_QUERY_KEY = ["auth", "me"];

export function useAuth() {
  const queryClient = useQueryClient();

  const { data: user = null, isPending } = useQuery({
    queryKey: AUTH_QUERY_KEY,
    queryFn: async () => {
      try {
        return await getCurrentUser();
      } catch {
        // If the backend does not answer, treat the user as logged out so the login screen shows.
        return null;
      }
    },
    staleTime: Infinity,
  });

  // If the server refuses, this throws and the caller shows the error.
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
