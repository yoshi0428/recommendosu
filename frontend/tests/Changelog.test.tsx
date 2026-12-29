// Tests for pages/Changelog.tsx, with the API call replaced by a fake.

import { screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { getChangelog } from "@/api/client";
import Changelog from "@/pages/Changelog";
import { renderWithApp } from "./helpers";

vi.mock("@/api/client", () => ({ getChangelog: vi.fn() }));
const getChangelogMock = vi.mocked(getChangelog);

describe("Changelog", () => {
  it("renders Markdown bodies (paragraphs, subheadings, lists, autolinks) and handles empty/error states", async () => {
    getChangelogMock.mockResolvedValue([
      {
        date: "2026-11-01",
        title: "Fixes",
        body: "Cancelling no longer shows an error.",
      },
      {
        date: "2026-10-19",
        title: "Discord bot",
        body: [
          "### Highlights",
          "",
          "- Added /rec.",
          "- fixed this map (https://osu.ppy.sh/beatmapsets/2321908). see https://example.com/a?b=1.",
          "",
          "### Technical notes",
          "",
          "Runs on Java 25.",
        ].join("\n"),
      },
    ]);
    const { unmount } = renderWithApp(<Changelog />);

    expect(await screen.findByRole("heading", { name: "Fixes" })).toBeInTheDocument();
    expect(screen.getByText("November 1, 2026")).toHaveAttribute("datetime", "2026-11-01");
    expect(screen.getByText("Cancelling no longer shows an error.")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Highlights" })).toBeInTheDocument();
    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    const techSummary = screen.getByText("Technical notes");
    expect(techSummary.closest("details")).not.toHaveAttribute("open");
    expect(screen.getByText("Runs on Java 25.")).toBeInTheDocument();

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
