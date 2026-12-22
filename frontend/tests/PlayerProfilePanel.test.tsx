// Component tests for PlayerProfilePanel and RecommendationSettingsModal interactions.

import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import PlayerProfileModal from "@/components/recommendations/PlayerProfilePanel";
import RecommendationSettingsModal from "@/components/recommendations/RecommendationSettingsModal";
import type { PlayerProfile } from "@/types/recommendation";
import { createDefaultSettings } from "@/utils/recommendation";

const SAMPLE_PROFILE: PlayerProfile = {
  player_id: 10961031,
  score_count: 142,
  star_rating_mean: 6.45,
  star_rating_std: 0.42,
  ar_mean: 9.5,
  ar_std: 0.3,
  od_mean: 8.8,
  od_std: 0.4,
  bpm_mean: 196,
  bpm_std: 18,
  pp_mean: 345,
  pp_std: 32,
  mod_preferences: { NM: 0.55, HD: 0.3, DT: 0.15 },
  skill_preferences: {
    NM1: 0.42,
    NM2: 0.25,
    NM3: 0.15,
    NM4: 0.1,
    NM5: 0.08,
  },
};

describe("PlayerProfileModal", () => {
  it("renders nothing when profile is null or has zero scores", () => {
    const { container, rerender } = render(<PlayerProfileModal profile={null} />);
    expect(container).toBeEmptyDOMElement();

    rerender(
      <PlayerProfileModal profile={{ ...SAMPLE_PROFILE, score_count: 0 }} />
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("opens the profile modal showing comfort zone stats, mod affinity, and NM1-NM5 skill focus", async () => {
    const user = userEvent.setup();
    render(<PlayerProfileModal profile={SAMPLE_PROFILE} />);

    await user.click(screen.getByRole("button", { name: "Profile" }));

    expect(screen.getByText("Player Profile")).toBeInTheDocument();
    expect(screen.getByText(/142 plays analyzed/i)).toBeInTheDocument();
    expect(screen.getByText("6.45★")).toBeInTheDocument();
    expect(screen.getByText("345pp")).toBeInTheDocument();
    expect(screen.getByText("196")).toBeInTheDocument();
    expect(screen.getByText("NM")).toBeInTheDocument();
    expect(screen.getByText("55%")).toBeInTheDocument();
    expect(screen.getByText("+HD")).toBeInTheDocument();
    expect(screen.getByText("+DT")).toBeInTheDocument();
    expect(screen.getByText("NM1")).toBeInTheDocument();
    expect(screen.getByText("42%")).toBeInTheDocument();

    await user.click(screen.getAllByRole("button", { name: "Close" })[0]);
  });
});

describe("RecommendationSettingsModal", () => {
  it("switches between Filters & Mods and Scoring & Tuning tabs, copies filter link, and shows cancel while loading", async () => {
    const user = userEvent.setup();
    const onRun = vi.fn();
    const onCancel = vi.fn();
    const onCopyFilterLink = vi.fn();

    const { rerender } = render(
      <RecommendationSettingsModal
        settings={createDefaultSettings()}
        updateSetting={vi.fn()}
        updateNestedSetting={vi.fn()}
        onRunRecommendations={onRun}
        onCancelRecommendations={onCancel}
        onCopyFilterLink={onCopyFilterLink}
        loading={false}
      />
    );

    await user.click(screen.getByRole("button", { name: /Advanced/i }));
    expect(screen.getByText("Recommendation Settings")).toBeInTheDocument();

    // Switch to Scoring & Tuning tab
    await user.click(screen.getByRole("tab", { name: /Scoring & Tuning/i }));
    expect(screen.getByText(/Difficulty Profile/i)).toBeInTheDocument();

    // Copy shareable filter link
    await user.click(screen.getByRole("button", { name: /Share Filters/i }));
    expect(onCopyFilterLink).toHaveBeenCalledTimes(1);
    expect(screen.getByText("Link Copied")).toBeInTheDocument();

    // Run recommender
    await user.click(screen.getByRole("button", { name: "Run Recommender" }));
    expect(onRun).toHaveBeenCalledTimes(1);

    // Loading state switches to Cancel Request
    rerender(
      <RecommendationSettingsModal
        settings={createDefaultSettings()}
        updateSetting={vi.fn()}
        updateNestedSetting={vi.fn()}
        onRunRecommendations={onRun}
        onCancelRecommendations={onCancel}
        onCopyFilterLink={onCopyFilterLink}
        loading={true}
      />
    );

    await user.click(screen.getByRole("button", { name: "Cancel Request" }));
    expect(onCancel).toHaveBeenCalledTimes(1);
  });
});
