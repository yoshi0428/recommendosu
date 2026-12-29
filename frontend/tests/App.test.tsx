// Integration tests for src/App.tsx routing and src/hooks/useAuth.ts.

import { screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { getChangelog, getCurrentUser, logout } from "@/api/client";
import App from "@/App";
import { renderWithApp } from "./helpers";
import { stubStorage } from "./setup";

vi.mock("@/api/client", async () => (await import("./helpers")).createApiClientMock());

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

describe("App and useAuth", () => {
  it("shows a loading screen while checking authentication, then renders AuthScreen when signed out", async () => {
    let resolveAuth: (value: null) => void = () => {};
    getCurrentUserMock.mockImplementation(
      () => new Promise((resolve) => { resolveAuth = resolve; })
    );

    renderWithApp(<App />);
    expect(await screen.findByText("Checking authentication...")).toBeInTheDocument();

    resolveAuth(null);
    expect(await screen.findByRole("button", { name: /Log in with osu!/i })).toBeInTheDocument();
  });

  it("treats an auth check error as signed out so the login screen remains usable", async () => {
    getCurrentUserMock.mockRejectedValue(new Error("Network error"));
    renderWithApp(<App />);
    expect(await screen.findByRole("button", { name: /Log in with osu!/i })).toBeInTheDocument();
  });

  it("renders RecommendationsPage when authenticated and returns to AuthScreen after logout", async () => {
    getCurrentUserMock.mockResolvedValue({ player_id: 12345 });
    logoutMock.mockResolvedValue(undefined);

    const { user } = renderWithApp(<App />);
    expect(await screen.findByRole("button", { name: "Apply & Run" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Logout" }));
    expect(logoutMock).toHaveBeenCalledTimes(1);
    expect(await screen.findByRole("button", { name: /Log in with osu!/i })).toBeInTheDocument();
  });

  it.each([
    ["/about", "About"],
    ["/changelog", "Changelog"],
    ["/terms", "Terms of Service"],
    ["/privacy", "Privacy Policy"],
  ])("renders public route %s", async (path, heading) => {
    getCurrentUserMock.mockResolvedValue(null);
    renderWithApp(<App />, { initialPath: path });
    expect(await screen.findByRole("heading", { name: heading })).toBeInTheDocument();
  });

  it("redirects unknown paths to /", async () => {
    getCurrentUserMock.mockResolvedValue(null);
    renderWithApp(<App />, { initialPath: "/unknown-page" });
    await waitFor(() =>
      expect(screen.getByRole("button", { name: /Log in with osu!/i })).toBeInTheDocument()
    );
  });
});
