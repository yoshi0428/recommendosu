// Component tests for BasicOptions, DifficultyProfile, ScoringOptions, and SiteHeader.

import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import BasicOptions from "@/components/BasicOptions";
import DifficultyProfile from "@/components/DifficultyProfile";
import ScoringOptions from "@/components/ScoringOptions";
import SiteHeader, { type SiteHeaderProps } from "@/components/SiteHeader";
import type { RecommendationSettings } from "@/types/recommendation";
import { createDefaultSettings } from "@/utils/recommendation";
import { renderSettings } from "./SettingsHarness";

describe("BasicOptions", () => {
  it("updates and clears player ID, clamping values below 1 and ignoring >20 chars", async () => {
    const { user, latest } = renderSettings(BasicOptions);
    const input = screen.getByLabelText("Player ID");

    await user.type(input, "12345");
    expect(latest.settings.player_id).toBe(12345);

    await user.clear(input);
    expect(latest.settings.player_id).toBeNull();

    fireEvent.change(input, { target: { value: "0" } });
    expect(latest.settings.player_id).toBe(1);

    // >20 character input is ignored.
    fireEvent.change(input, { target: { value: "123456789012345678901" } });
    expect(latest.settings.player_id).toBe(1);
  });

  it("updates Already Played, Recent Plays, and Map Status selects", async () => {
    const { user, latest } = renderSettings(BasicOptions);

    await user.selectOptions(screen.getByLabelText("Already Played"), "false");
    expect(latest.settings.exclude_already_played).toBe(false);

    await user.selectOptions(screen.getByLabelText("Recent Plays"), "true");
    expect(latest.settings.exclude_recent_plays).toBe(true);

    await user.selectOptions(screen.getByLabelText("Map Status"), "loved");
    expect(latest.settings.beatmap_status).toBe("loved");
  });

  it("commits valid 4-digit years on blur, reverts invalid years, and clears to null", async () => {
    const { user, latest } = renderSettings(BasicOptions);
    const getFrom = () => screen.getByLabelText("From year") as HTMLInputElement;
    const getTo = () => screen.getByLabelText("To year") as HTMLInputElement;

    // Non-digits are stripped; valid 4-digit year commits on blur.
    await user.type(getFrom(), "20a18");
    expect(getFrom().value).toBe("2018");
    await user.tab();
    expect(latest.settings.min_year).toBe(2018);

    // Partial (<4 digits) reverts to last committed value on blur.
    await user.clear(getFrom());
    await user.type(getFrom(), "20");
    await user.tab();
    expect(getFrom().value).toBe("2018");
    expect(latest.settings.min_year).toBe(2018);

    // Year below MIN_YEAR (2007) reverts.
    await user.clear(getFrom());
    await user.type(getFrom(), "1999");
    await user.tab();
    expect(getFrom().value).toBe("2018");

    // To year below min_year (2018) reverts to empty.
    await user.type(getTo(), "2015");
    await user.tab();
    expect(getTo().value).toBe("");
    expect(latest.settings.max_year).toBeNull();

    // Valid To year commits on blur.
    await user.type(getTo(), "2024");
    await user.tab();
    expect(latest.settings.max_year).toBe(2024);

    // Clearing From year commits null on blur.
    await user.clear(getFrom());
    await user.tab();
    expect(latest.settings.min_year).toBeNull();
  });
});

describe("DifficultyProfile", () => {
  it("calls updateNestedSetting when floor or weight inputs change", () => {
    const updateNestedSetting = vi.fn();
    render(
      <DifficultyProfile
        settings={createDefaultSettings()}
        updateNestedSetting={updateNestedSetting}
      />
    );

    const starInputs = screen.getAllByLabelText("Star Rating");
    expect(starInputs).toHaveLength(2);

    fireEvent.change(starInputs[0], { target: { value: "0.5" } });
    expect(updateNestedSetting).toHaveBeenCalledWith(
      "difficulty_std_floors",
      "star_rating",
      0.5
    );

    fireEvent.change(starInputs[1], { target: { value: "6.5" } });
    expect(updateNestedSetting).toHaveBeenCalledWith(
      "difficulty_feature_weights",
      "star_rating",
      6.5
    );
  });
});

describe("ScoringOptions", () => {
  it("updates scoring and ability numeric settings", () => {
    const { latest } = renderSettings(ScoringOptions);

    fireEvent.change(screen.getByLabelText("Top Play Weight"), {
      target: { value: "4.5" },
    });
    expect(latest.settings.top_weight).toBe(4.5);

    fireEvent.change(screen.getByLabelText("Recency Half-Life (days)"), {
      target: { value: "60" },
    });
    expect(latest.settings.recency_half_life_days).toBe(60);
  });
});

describe("SiteHeader", () => {
  function renderHeader(overrides: Partial<SiteHeaderProps> = {}) {
    const props: SiteHeaderProps = {
      settings: createDefaultSettings(),
      updateSetting: vi.fn(),
      updateNestedSetting: vi.fn(),
      onRunRecommendations: vi.fn(),
      onCancelRecommendations: vi.fn(),
      loading: false,
      ...overrides,
    };

    const user = userEvent.setup();
    const result = render(
      <MemoryRouter>
        <SiteHeader {...props} />
      </MemoryRouter>
    );
    return { user, props, ...result };
  }

  it("submits to run recommendations when idle and cancels when loading", async () => {
    const { user, props, container, rerender } = renderHeader({
      loading: false,
    });

    await user.click(screen.getByRole("button", { name: "Apply & Run" }));
    expect(props.onRunRecommendations).toHaveBeenCalledTimes(1);

    rerender(
      <MemoryRouter>
        <SiteHeader {...props} loading={true} />
      </MemoryRouter>
    );

    // Submitting the form while loading triggers cancel.
    fireEvent.submit(container.querySelector("form")!);
    expect(props.onCancelRecommendations).toHaveBeenCalledTimes(1);

    // Clicking the Cancel button also triggers cancel.
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(props.onCancelRecommendations).toHaveBeenCalledTimes(2);
  });

  it("updates and clears desktop quick range inputs", () => {
    const updateSetting = vi.fn();
    const settings: RecommendationSettings = {
      ...createDefaultSettings(),
      min_stars: 5.5,
    };
    renderHeader({ settings, updateSetting });

    fireEvent.change(screen.getByLabelText("Minimum stars"), {
      target: { value: "" },
    });
    expect(updateSetting).toHaveBeenCalledWith("min_stars", null);

    fireEvent.change(screen.getByLabelText("Maximum PP"), {
      target: { value: "450" },
    });
    expect(updateSetting).toHaveBeenCalledWith("max_pp", 450);
  });

  it("renders Logout only when logout callback is provided", async () => {
    const { rerender } = renderHeader({ logout: undefined });
    expect(
      screen.queryByRole("button", { name: "Logout" })
    ).not.toBeInTheDocument();

    const logout = vi.fn(async () => {});
    rerender(
      <MemoryRouter>
        <SiteHeader
          settings={createDefaultSettings()}
          updateSetting={vi.fn()}
          updateNestedSetting={vi.fn()}
          onRunRecommendations={vi.fn()}
          loading={false}
          logout={logout}
        />
      </MemoryRouter>
    );

    await userEvent.setup().click(screen.getByRole("button", { name: "Logout" }));
    expect(logout).toHaveBeenCalledTimes(1);
  });
});
