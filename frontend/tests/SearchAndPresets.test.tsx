// Tests for RecommendationSearchBar, FilterPresetBar, PresetSaveControl, and useFilterPresets.

import { act, fireEvent, render, renderHook, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createRef } from "react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import FilterPresetBar from "@/components/recommendations/FilterPresetBar";
import PresetSaveControl from "@/components/recommendations/PresetSaveControl";
import RecommendationSearchBar from "@/components/recommendations/RecommendationSearchBar";
import { useFilterPresets } from "@/hooks/useFilterPresets";
import type { FilterPreset } from "@/types/recommendation";
import {
  DEFAULT_PRESET_ID,
  extractPresetFilters,
} from "@/utils/filterPresets";
import { createDefaultSettings } from "@/utils/recommendation";
import { stubStorage } from "./setup";

beforeEach(() => {
  stubStorage("localStorage");
});

describe("RecommendationSearchBar", () => {
  it("formats singular, plural, and filtered counts and shows a spinner while searching", () => {
    const { container, rerender } = render(
      <RecommendationSearchBar
        query=""
        onChange={vi.fn()}
        onClear={vi.fn()}
        totalCount={1}
        filteredCount={1}
        isFiltered={false}
        searching={false}
      />
    );

    expect(screen.getByText("1 result")).toBeInTheDocument();
    expect(
      container.querySelector(".recommendation-search-spinner")
    ).not.toBeInTheDocument();

    rerender(
      <RecommendationSearchBar
        query="xi"
        onChange={vi.fn()}
        onClear={vi.fn()}
        totalCount={10}
        filteredCount={2}
        isFiltered={true}
        searching={true}
      />
    );

    expect(screen.getByText("2 of 10")).toBeInTheDocument();
    expect(
      container.querySelector(".recommendation-search-spinner")
    ).toBeInTheDocument();
  });

  it("clears on first Escape when query is active, blurs on Escape when empty, and refocuses on clear button", async () => {
    const onClear = vi.fn();
    const inputRef = createRef<HTMLInputElement>();

    const { rerender } = render(
      <RecommendationSearchBar
        query="freedom"
        onChange={vi.fn()}
        onClear={onClear}
        inputRef={inputRef}
        totalCount={5}
        filteredCount={1}
        isFiltered={true}
        searching={false}
      />
    );

    const input = screen.getByRole("searchbox", {
      name: "Search recommendations",
    });
    input.focus();
    expect(input).toHaveFocus();

    // Non-Escape key does nothing special.
    fireEvent.keyDown(input, { key: "Enter" });
    expect(onClear).not.toHaveBeenCalled();

    // First Escape clears the query while keeping focus.
    fireEvent.keyDown(input, { key: "Escape" });
    expect(onClear).toHaveBeenCalledTimes(1);
    expect(input).toHaveFocus();

    // Clicking the clear button calls onClear and refocuses the input.
    const clearButton = screen.getByRole("button", { name: "Clear search" });
    clearButton.focus();
    fireEvent.click(clearButton);
    expect(onClear).toHaveBeenCalledTimes(2);
    expect(input).toHaveFocus();

    // Second Escape when empty blurs the input.
    rerender(
      <RecommendationSearchBar
        query=""
        onChange={vi.fn()}
        onClear={onClear}
        inputRef={inputRef}
        totalCount={5}
        filteredCount={5}
        isFiltered={false}
        searching={false}
      />
    );

    input.focus();
    fireEvent.keyDown(input, { key: "Escape" });
    expect(input).not.toHaveFocus();
  });
});

describe("FilterPresetBar", () => {
  const DEFAULT_PRESET: FilterPreset = {
    id: "preset-default-copy",
    name: "Default Copy",
    createdAt: "2026-01-01T00:00:00.000Z",
    filters: extractPresetFilters({}),
  };

  it("translates vertical wheel scrolling into horizontal scroll when overflowing", () => {
    const { container } = render(
      <FilterPresetBar
        presets={[DEFAULT_PRESET]}
        activePresetId={DEFAULT_PRESET_ID}
        onSelectDefault={vi.fn()}
        onSelectPreset={vi.fn()}
        onSavePreset={vi.fn(() => ({ ok: true as const, preset: null, overwritten: false }))}
        onDeletePreset={vi.fn()}
      />
    );

    const scrollEl = container.querySelector(
      ".filter-preset-scroll"
    ) as HTMLDivElement;

    // Not overflowing: wheel does not scroll.
    Object.defineProperty(scrollEl, "scrollWidth", {
      configurable: true,
      value: 200,
    });
    Object.defineProperty(scrollEl, "clientWidth", {
      configurable: true,
      value: 200,
    });
    scrollEl.scrollLeft = 0;
    fireEvent.wheel(scrollEl, { deltaY: 50, deltaX: 0 });
    expect(scrollEl.scrollLeft).toBe(0);

    // Overflowing: vertical wheel translates to horizontal scrollLeft.
    Object.defineProperty(scrollEl, "scrollWidth", {
      configurable: true,
      value: 600,
    });
    fireEvent.wheel(scrollEl, { deltaY: 80, deltaX: 10 });
    expect(scrollEl.scrollLeft).toBe(80);

    // Horizontal wheel is not hijacked.
    fireEvent.wheel(scrollEl, { deltaY: 5, deltaX: 40 });
    expect(scrollEl.scrollLeft).toBe(80);
  });

  it("shows default-settings fallback in delete modal when preset has no overrides", async () => {
    const user = userEvent.setup();
    render(
      <FilterPresetBar
        presets={[DEFAULT_PRESET]}
        activePresetId={DEFAULT_PRESET_ID}
        onSelectDefault={vi.fn()}
        onSelectPreset={vi.fn()}
        onSavePreset={vi.fn(() => ({ ok: true as const, preset: null, overwritten: false }))}
        onDeletePreset={vi.fn()}
      />
    );

    await user.click(
      screen.getByRole("button", { name: "Delete preset Default Copy" })
    );

    const dialog = screen.getByRole("dialog");
    expect(
      within(dialog).getByText("Uses default filter settings.")
    ).toBeInTheDocument();

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
  });
});

describe("PresetSaveControl", () => {
  it("ignores empty submit, handles Escape with/without stopEscapePropagation, and auto-hides savedNotice", () => {
    vi.useFakeTimers();
    try {
      const onSave = vi.fn(() => ({ ok: true }));
      const parentKeyDown = vi.fn();

      const { rerender } = render(
        <div onKeyDown={parentKeyDown}>
          <PresetSaveControl
            onSave={onSave}
            triggerLabel="Save filters"
            triggerIcon={<span>+</span>}
            stopEscapePropagation={true}
            showSavedNotice={true}
          />
        </div>
      );

      // Open the save form.
      fireEvent.click(screen.getByRole("button", { name: /Save filters/i }));
      const input = screen.getByLabelText("Preset name");

      // Submitting whitespace-only does not call onSave.
      fireEvent.change(input, { target: { value: "   " } });
      fireEvent.submit(input.closest("form")!);
      expect(onSave).not.toHaveBeenCalled();

      // Escape with stopEscapePropagation stops bubbling and closes the form.
      fireEvent.keyDown(input, { key: "Escape" });
      expect(parentKeyDown).not.toHaveBeenCalled();
      expect(screen.queryByLabelText("Preset name")).not.toBeInTheDocument();

      // Re-render without stopEscapePropagation: Escape bubbles to parent.
      rerender(
        <div onKeyDown={parentKeyDown}>
          <PresetSaveControl
            onSave={onSave}
            triggerLabel="Save filters"
            triggerIcon={<span>+</span>}
            stopEscapePropagation={false}
            showSavedNotice={true}
          />
        </div>
      );

      fireEvent.click(screen.getByRole("button", { name: /Save filters/i }));
      fireEvent.keyDown(screen.getByLabelText("Preset name"), { key: "Escape" });
      expect(parentKeyDown).toHaveBeenCalledTimes(1);

      // Saving a valid name shows the saved notice, then clears after 2000ms.
      fireEvent.click(screen.getByRole("button", { name: /Save filters/i }));
      const nameInput = screen.getByLabelText("Preset name");
      fireEvent.change(nameInput, { target: { value: "My Preset" } });
      fireEvent.submit(nameInput.closest("form")!);

      expect(onSave).toHaveBeenCalledWith("My Preset");
      expect(screen.getByText('Saved "My Preset"')).toBeInTheDocument();

      act(() => {
        vi.advanceTimersByTime(2000);
      });
      expect(screen.queryByText('Saved "My Preset"')).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });
});

describe("useFilterPresets", () => {
  it("returns empty error for blank names and overwrites existing presets case-insensitively", () => {
    const settings = { ...createDefaultSettings(), min_bpm: 190 };
    const { result } = renderHook(() => useFilterPresets(settings));

    expect(result.current.savePreset("   ")).toEqual({
      ok: false,
      reason: "empty",
    });

    let saveRes: ReturnType<typeof result.current.savePreset> | undefined;
    act(() => {
      saveRes = result.current.savePreset("dt farm", {
        ...settings,
        min_bpm: 220,
      });
    });

    expect(saveRes).toMatchObject({ ok: true, overwritten: true });
    const updated = result.current.presets.find(
      (p) => p.name.toLowerCase() === "dt farm"
    );
    expect(updated?.name).toBe("dt farm");
    expect(updated?.filters.min_bpm).toBe(220);
  });
});
