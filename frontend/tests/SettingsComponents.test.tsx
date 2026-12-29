// Component tests for BasicOptions, StatusOptions, ModOptions, CandidateFilters,
// TuningOptions, SiteHeader, PlayerProfileModal, and RecommendationSettingsModal.

import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import * as apiClient from "@/api/client";
import BasicOptions from "@/components/BasicOptions";
import CandidateFilters from "@/components/CandidateFilters";
import ModOptions from "@/components/ModOptions";
import PlayerProfileModal from "@/components/recommendations/PlayerProfilePanel";
import RecommendationSettingsModal from "@/components/recommendations/RecommendationSettingsModal";
import SiteHeader, { type SiteHeaderProps } from "@/components/SiteHeader";
import StatusOptions from "@/components/StatusOptions";
import TuningOptions from "@/components/TuningOptions";
import type { PlayerProfile, RecommendationSettings } from "@/types/recommendation";
import { createDefaultSettings } from "@/utils/recommendation";
import { renderSettings, renderWithApp } from "./helpers";

describe("BasicOptions & StatusOptions", () => {
  it("updates player ID with bounds and exclusion selects", async () => {
    const { user, latest } = renderSettings(BasicOptions);
    const input = screen.getByLabelText("Player ID");

    await user.type(input, "12345");
    expect(latest.settings.player_id).toBe(12345);

    await user.clear(input);
    expect(latest.settings.player_id).toBeNull();

    fireEvent.change(input, { target: { value: "0" } });
    expect(latest.settings.player_id).toBe(1);

    fireEvent.change(input, { target: { value: "123456789012345678901" } });
    expect(latest.settings.player_id).toBe(1);

    await user.selectOptions(screen.getByLabelText("Already Played"), "false");
    expect(latest.settings.exclude_already_played).toBe(false);

    await user.selectOptions(screen.getByLabelText("Recent Plays"), "true");
    expect(latest.settings.exclude_recent_plays).toBe(true);
  });

  it("updates date range inputs, enforces bounds, supports relative presets, and clears", async () => {
    const { user, latest } = renderSettings(BasicOptions);
    const getFrom = () => screen.getByLabelText("From date") as HTMLInputElement;
    const getTo = () => screen.getByLabelText("To date") as HTMLInputElement;

    fireEvent.change(getFrom(), { target: { value: "2024-06-15" } });
    expect(latest.settings.min_date).toBe("2024-06-15");

    fireEvent.change(getFrom(), { target: { value: "1999-01-01" } });
    expect(latest.settings.min_date).toBe("2024-06-15");

    fireEvent.change(getTo(), { target: { value: "2023-01-01" } });
    expect(latest.settings.max_date).toBeNull();

    fireEvent.change(getTo(), { target: { value: "2025-12-01" } });
    expect(latest.settings.max_date).toBe("2025-12-01");
    fireEvent.change(getFrom(), { target: { value: "2026-01-01" } });
    expect(latest.settings.min_date).toBe("2024-06-15");

    fireEvent.change(getFrom(), { target: { value: "" } });
    expect(latest.settings.min_date).toBeNull();

    for (const label of ["Last 30 days", "Last 3 months", "Last 1 year"]) {
      await user.click(screen.getByRole("button", { name: label }));
      expect(latest.settings.min_date).toMatch(/^\d{4}-\d{2}-\d{2}$/);
      expect(latest.settings.max_date).toBeNull();
    }

    await user.click(screen.getByRole("button", { name: "Clear date range" }));
    expect(latest.settings.min_date).toBeNull();
    expect(latest.settings.max_date).toBeNull();
  });

  it("displays dismissed map count and supports cancel/confirm reset flow", async () => {
    const countSpy = vi.spyOn(apiClient, "getDismissedCount").mockResolvedValue({ count: 3 });
    const clearSpy = vi.spyOn(apiClient, "clearDismissedMaps").mockResolvedValue(undefined);

    try {
      const { user } = renderSettings(BasicOptions);
      await waitFor(() => expect(screen.getByText(/Dismissed maps:/i)).toBeInTheDocument());
      expect(screen.getByText("3")).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Reset dismissed" }));
      await user.click(screen.getByRole("button", { name: "Cancel" }));
      expect(clearSpy).not.toHaveBeenCalled();

      await user.click(screen.getByRole("button", { name: "Reset dismissed" }));
      await user.click(screen.getByRole("button", { name: "Confirm reset" }));
      await waitFor(() => expect(clearSpy).toHaveBeenCalledTimes(1));
      await waitFor(() => expect(screen.queryByText(/Dismissed maps:/i)).not.toBeInTheDocument());
    } finally {
      countSpy.mockRestore();
      clearSpy.mockRestore();
    }
  });

  it("renders StatusOptions checkboxes, quick links, last-synced date, and protects last selected status", async () => {
    const { user, latest } = renderSettings((props) => (
      <StatusOptions {...props} catalogSyncedAt="2026-12-27T18:00:00Z" />
    ));

    expect(screen.getByText(/synced Dec 27, 2026/i)).toBeInTheDocument();

    await user.click(screen.getByLabelText("Graveyard"));
    expect(latest.settings.beatmap_statuses).toEqual(["ranked", "loved", "graveyard"]);

    await user.click(screen.getByRole("button", { name: "Unranked" }));
    expect(latest.settings.beatmap_statuses).toEqual(["qualified", "pending", "wip", "graveyard"]);

    await user.click(screen.getByRole("button", { name: "All" }));
    expect(latest.settings.beatmap_statuses).toEqual([
      "ranked",
      "loved",
      "qualified",
      "pending",
      "wip",
      "graveyard",
    ]);

    await user.click(screen.getByRole("button", { name: "Ranked + Loved" }));
    expect(latest.settings.beatmap_statuses).toEqual(["ranked", "loved"]);

    await user.click(screen.getByLabelText("Loved"));
    expect(latest.settings.beatmap_statuses).toEqual(["ranked"]);
    expect(screen.getByLabelText("Ranked")).toBeDisabled();
  });
});

describe("ModOptions", () => {
  const mod = (name: string) => screen.getByRole("checkbox", { name });

  it("cycles allowed -> required -> excluded -> allowed and re-allows default exclusions", async () => {
    const { user, latest } = renderSettings(ModOptions);

    for (const m of ["EZ", "HT", "FL"]) expect(mod(m)).toBePartiallyChecked();
    expect(mod("HD")).not.toBeChecked();
    expect(mod("HD")).not.toBePartiallyChecked();

    await user.click(mod("HD"));
    expect(mod("HD")).toBeChecked();
    expect(latest.settings.mods).toEqual(["HD"]);

    await user.click(mod("HD"));
    expect(mod("HD")).toBePartiallyChecked();
    expect(latest.settings.mods).toEqual([]);
    expect(latest.settings.excluded_mods).toContain("HD");

    await user.click(mod("HD"));
    expect(mod("HD")).not.toBeChecked();
    expect(latest.settings.excluded_mods).not.toContain("HD");

    await user.click(mod("EZ"));
    expect(latest.settings.excluded_mods).toEqual(["HT", "FL"]);

    for (const name of ["NM", "HD", "HR", "DT", "EZ", "HT", "FL"]) {
      expect(mod(name)).toBeEnabled();
    }
  });

  it("supports exact combination mode, valid catalog combinations, and NM exclusivity", async () => {
    const { user, latest } = renderSettings(ModOptions, { mods: ["HD"] });
    const exactSwitch = screen.getByLabelText("Exact combination");

    await user.click(exactSwitch);
    expect(latest.settings).toMatchObject({ exact_mods: true, mods: [], excluded_mods: [] });

    await user.click(mod("HD"));
    await user.click(mod("DT"));
    expect(latest.settings.mods).toEqual(["HD", "DT"]);
    expect(mod("HR")).toBeEnabled();
    for (const name of ["FL", "EZ", "HT", "NM"]) expect(mod(name)).toBeDisabled();

    // Unchecking in exact mode removes without excluding.
    await user.click(mod("HD"));
    await user.click(mod("DT"));
    expect(latest.settings.mods).toEqual([]);
    expect(latest.settings.excluded_mods).toEqual([]);

    // NM locks every other mod.
    await user.click(mod("NM"));
    expect(mod("NM")).toBeChecked();
    for (const name of ["HD", "HR", "DT", "EZ", "HT", "FL"]) expect(mod(name)).toBeDisabled();

    // Switching off restores default exclusions.
    await user.click(exactSwitch);
    expect(latest.settings).toMatchObject({
      exact_mods: false,
      mods: [],
      excluded_mods: ["EZ", "HT", "FL"],
    });
  });
});

describe("CandidateFilters", () => {
  it("starts empty, stores numbers, clears to null, and maps every min/max box to its setting", async () => {
    const { user, latest } = renderSettings(CandidateFilters);

    for (const input of screen.getAllByRole("spinbutton")) {
      expect(input).toHaveValue(null);
    }

    const fields = {
      "Min Stars": "min_stars",
      "Max Stars": "max_stars",
      "Min BPM": "min_bpm",
      "Max BPM": "max_bpm",
      "Min PP": "min_pp",
      "Max PP": "max_pp",
      "Min CS": "min_cs",
      "Max CS": "max_cs",
      "Min AR": "min_ar",
      "Max AR": "max_ar",
      "Min OD": "min_od",
      "Max OD": "max_od",
      "Min Length": "min_length",
      "Max Length": "max_length",
      "Min Combo": "min_combo",
      "Max Combo": "max_combo",
    } as const;

    let value = 1;
    for (const [label, key] of Object.entries(fields)) {
      await user.type(screen.getByLabelText(label), String(value));
      expect(latest.settings[key], key).toBe(value);
      value += 1;
    }

    await user.clear(screen.getByLabelText("Max BPM"));
    expect(latest.settings.max_bpm).toBeNull();
  });
});

describe("TuningOptions", () => {
  it("updates difficulty floor/weight maps and scoring numeric settings via updateSetting", () => {
    const { latest } = renderSettings(TuningOptions);

    const starInputs = screen.getAllByLabelText("Star Rating");
    expect(starInputs).toHaveLength(2);

    fireEvent.change(starInputs[0], { target: { value: "0.5" } });
    expect(latest.settings.difficulty_std_floors.star_rating).toBe(0.5);

    fireEvent.change(starInputs[1], { target: { value: "6.5" } });
    expect(latest.settings.difficulty_feature_weights.star_rating).toBe(6.5);

    fireEvent.change(screen.getByLabelText("Top Play Weight"), { target: { value: "4.5" } });
    expect(latest.settings.top_weight).toBe(4.5);

    fireEvent.change(screen.getByLabelText("Recency Half-Life (days)"), { target: { value: "60" } });
    expect(latest.settings.recency_half_life_days).toBe(60);
  });
});

describe("SiteHeader", () => {
  function renderHeader(overrides: Partial<SiteHeaderProps> = {}) {
    const props: SiteHeaderProps = {
      settings: createDefaultSettings(),
      updateSetting: vi.fn(),
      onRunRecommendations: vi.fn(),
      onCancelRecommendations: vi.fn(),
      loading: false,
      ...overrides,
    };
    return {
      user: userEvent.setup(),
      props,
      ...render(
        <MemoryRouter>
          <SiteHeader {...props} />
        </MemoryRouter>
      ),
    };
  }

  it("submits to run, cancels when loading, updates quick ranges, and toggles Logout", async () => {
    const updateSetting = vi.fn();
    const settings: RecommendationSettings = { ...createDefaultSettings(), min_stars: 5.5 };
    const { user, props, container, rerender } = renderHeader({
      settings,
      updateSetting,
      logout: undefined,
    });

    expect(screen.queryByRole("button", { name: "Logout" })).not.toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("Minimum stars"), { target: { value: "" } });
    expect(updateSetting).toHaveBeenCalledWith("min_stars", null);
    fireEvent.change(screen.getByLabelText("Maximum PP"), { target: { value: "450" } });
    expect(updateSetting).toHaveBeenCalledWith("max_pp", 450);

    await user.click(screen.getByRole("button", { name: "Apply & Run" }));
    expect(props.onRunRecommendations).toHaveBeenCalledTimes(1);

    const logout = vi.fn(async () => {});
    rerender(
      <MemoryRouter>
        <SiteHeader {...props} loading={true} logout={logout} />
      </MemoryRouter>
    );

    fireEvent.submit(container.querySelector("form")!);
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(props.onCancelRecommendations).toHaveBeenCalledTimes(2);

    await user.click(screen.getByRole("button", { name: "Logout" }));
    expect(logout).toHaveBeenCalledTimes(1);
  });
});

describe("PlayerProfileModal & RecommendationSettingsModal", () => {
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
    skill_preferences: { NM1: 0.42, NM2: 0.25, NM3: 0.15, NM4: 0.1, NM5: 0.08 },
  };

  it("renders PlayerProfileModal only for non-empty profiles and displays stats/mods/skills", async () => {
    const { container, rerender } = render(<PlayerProfileModal profile={null} />);
    expect(container).toBeEmptyDOMElement();

    rerender(<PlayerProfileModal profile={{ ...SAMPLE_PROFILE, score_count: 0 }} />);
    expect(container).toBeEmptyDOMElement();

    rerender(<PlayerProfileModal profile={SAMPLE_PROFILE} />);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Profile" }));

    expect(screen.getByText("Player Profile")).toBeInTheDocument();
    expect(screen.getByText(/142 plays analyzed/i)).toBeInTheDocument();
    expect(screen.getByText("6.45★")).toBeInTheDocument();
    expect(screen.getByText("345pp")).toBeInTheDocument();
    expect(screen.getByText("+HD")).toBeInTheDocument();
    expect(screen.getByText("NM1")).toBeInTheDocument();
    expect(screen.getByText("42%")).toBeInTheDocument();

    await user.click(screen.getAllByRole("button", { name: "Close" })[0]);
  });

  it("switches RecommendationSettingsModal tabs, copies filter link, and toggles Run/Cancel", async () => {
    const onRun = vi.fn();
    const onCancel = vi.fn();
    const onCopyFilterLink = vi.fn();
    const modalProps = {
      settings: createDefaultSettings(),
      updateSetting: vi.fn(),
      onRunRecommendations: onRun,
      onCancelRecommendations: onCancel,
      onCopyFilterLink,
    };

    const { user, rerender } = renderWithApp(
      <RecommendationSettingsModal {...modalProps} loading={false} />
    );

    await user.click(screen.getByRole("button", { name: /Advanced/i }));
    expect(screen.getByText("Recommendation Settings")).toBeInTheDocument();

    await user.click(screen.getByRole("tab", { name: /Scoring & Tuning/i }));
    expect(screen.getByText(/Difficulty Profile/i)).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /Share Filters/i }));
    expect(onCopyFilterLink).toHaveBeenCalledTimes(1);
    expect(screen.getByText("Link Copied")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Run Recommender" }));
    expect(onRun).toHaveBeenCalledTimes(1);

    rerender(
      <RecommendationSettingsModal {...modalProps} loading={true} />
    );
    await user.click(screen.getByRole("button", { name: "Cancel Request" }));
    expect(onCancel).toHaveBeenCalledTimes(1);
  });
});
