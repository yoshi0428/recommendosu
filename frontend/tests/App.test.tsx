// Integration tests for src/App.tsx routing and src/hooks/useAuth.ts.

import { QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { getChangelog, getCurrentUser, logout } from "@/api/client";
import App from "@/App";
import { createQueryClient } from "@/queryClient";
import { stubStorage } from "./setup";

vi.mock("@/api/client", () => ({
  getCurrentUser: vi.fn(),
  logout: vi.fn(),
  login: vi.fn(),
  getChangelog: vi.fn(async () => []),
  getRecommendations: vi.fn(async () => null),
  getRecommendationPage: vi.fn(async () => ({
    recommendations: [],
    total_count: 0,
  })),
  cancelRecommendation: vi.fn(async () => ({})),
  sendFeedback: vi.fn(async () => {}),
  submitFeedback: vi.fn(async () => {}),
  getDismissedCount: vi.fn(async () => ({ count: 0 })),
  clearDismissedMaps: vi.fn(async () => {}),
  listRemotePresets: vi.fn(async () => []),
  saveRemotePreset: vi.fn(async () => ({})),
  deleteRemotePreset: vi.fn(async () => ({ deleted: true })),
}));

const getCurrentUserMock = vi.mocked(getCurrentUser);
const logoutMock = vi.mocked(logout);
const getChangelogMock = vi.mocked(getChangelog);

beforeEach(() => {
  stubStorage("localStorage");
  getCurrentUserMock.mockReset();
  logoutMock.mockReset();
  getChangelogMock.mockReset();
  getChangelogMock.mockResolvedValue([]);
});

function renderApp(initialPath = "/") {
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={createQueryClient()}>
      <MemoryRouter initialEntries={[initialPath]}>
        <App />
      </MemoryRouter>
    </QueryClientProvider>
  );
  return { user };
}

describe("App and useAuth", () => {
  it("shows a loading screen while checking authentication, then renders AuthScreen when signed out", async () => {
    let resolveAuth: (value: null) => void = () => {};
    getCurrentUserMock.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveAuth = resolve;
        })
    );

    renderApp("/");

    expect(
      await screen.findByText("Checking authentication...")
    ).toBeInTheDocument();

    resolveAuth(null);

    expect(
      await screen.findByRole("button", { name: /Log in with osu!/i })
    ).toBeInTheDocument();
  });

  it("treats an auth check error as signed out so the login screen remains usable", async () => {
    getCurrentUserMock.mockRejectedValue(new Error("Network error"));

    renderApp("/");

    expect(
      await screen.findByRole("button", { name: /Log in with osu!/i })
    ).toBeInTheDocument();
  });

  it("renders RecommendationsPage when authenticated and returns to AuthScreen after logout", async () => {
    getCurrentUserMock.mockResolvedValue({ player_id: 12345 });
    logoutMock.mockResolvedValue(undefined);

    const { user } = renderApp("/");

    expect(
      await screen.findByRole("button", { name: "Apply & Run" })
    ).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Logout" }));

    expect(logoutMock).toHaveBeenCalledTimes(1);
    expect(
      await screen.findByRole("button", { name: /Log in with osu!/i })
    ).toBeInTheDocument();
  });

  it("renders public content routes and redirects unknown routes to /", async () => {
    getCurrentUserMock.mockResolvedValue(null);

    renderApp("/about");
    expect(await screen.findByRole("heading", { name: "About" })).toBeInTheDocument();
  });

  it("renders /changelog, /terms, /privacy and redirects unknown paths", async () => {
    getCurrentUserMock.mockResolvedValue(null);

    const { unmount } = render(
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter initialEntries={["/unknown-page"]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    );

    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: /Log in with osu!/i })
      ).toBeInTheDocument()
    );
    unmount();

    renderApp("/terms");
    expect(
      await screen.findByRole("heading", { name: "Terms of Service" })
    ).toBeInTheDocument();
  });

  it("renders /changelog and /privacy routes", async () => {
    getCurrentUserMock.mockResolvedValue(null);

    const { unmount } = render(
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter initialEntries={["/changelog"]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    );
    expect(
      await screen.findByRole("heading", { name: "Changelog" })
    ).toBeInTheDocument();
    unmount();

    renderApp("/privacy");
    expect(
      await screen.findByRole("heading", { name: "Privacy Policy" })
    ).toBeInTheDocument();
  });
});
