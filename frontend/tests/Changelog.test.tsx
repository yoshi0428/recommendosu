// Tests for pages/Changelog.tsx, with the API call replaced by a fake.

import { screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { getChangelog } from "@/api/client";
import Changelog from "@/pages/Changelog";
import { renderWithApp } from "./helpers";

vi.mock("@/api/client", () => ({ getChangelog: vi.fn() }));
const getChangelogMock = vi.mocked(getChangelog);

describe("Changelog", () => {
  it("shows each entry with its UTC date, autolinks URLs, and handles empty/error states", async () => {
    getChangelogMock.mockResolvedValue([
      { date: "2026-11-01", title: "Fixes", changes: ["Cancelling no longer shows an error."] },
      {
        date: "2026-10-19",
        title: "Discord bot",
        changes: [
          "Added /rec.",
          "fixed this map (https://osu.ppy.sh/beatmapsets/2321908). see https://example.com/a?b=1.",
        ],
      },
    ]);
    const { unmount } = renderWithApp(<Changelog />);

    expect(await screen.findByRole("heading", { name: "Fixes" })).toBeInTheDocument();
    expect(screen.getByText("November 1, 2026")).toHaveAttribute("datetime", "2026-11-01");
    expect(screen.getAllByRole("listitem")).toHaveLength(3);

    const links = screen.getAllByRole("link", { name: /^https/ });
    expect(links.map((l) => l.getAttribute("href"))).toEqual([
      "https://osu.ppy.sh/beatmapsets/2321908",
      "https://example.com/a?b=1",
    ]);
    unmount();

    getChangelogMock.mockResolvedValue([]);
    const empty = renderWithApp(<Changelog />);
    expect(await screen.findByText("No changes posted yet.")).toBeInTheDocument();
    empty.unmount();

    getChangelogMock.mockRejectedValue(new Error("Failed to load the changelog (status 500)."));
    renderWithApp(<Changelog />);
    expect(await screen.findByRole("alert")).toHaveTextContent("status 500");
  });
});
