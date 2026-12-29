import { StrictMode, type ComponentType, type ReactElement, useEffect, useState } from "react";
import { QueryClientProvider } from "@tanstack/react-query";
import { render } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { vi } from "vitest";

import { createQueryClient } from "@/queryClient";
import type {
  Recommendation,
  RecommendationPageResponse,
  RecommendationSettings,
  UpdateSettingFn,
} from "@/types/recommendation";
import { createDefaultSettings } from "@/utils/recommendation";

export function makeRec(overrides: Partial<Recommendation> = {}): Recommendation {
  const id = overrides.beatmap_id ?? 1;
  return {
    beatmap_id: id,
    variant_id: overrides.variant_id ?? id,
    beatmapset_id: 2,
    artist: "Artist",
    title: "Song",
    version: "Insane",
    final_score: 0.9,
    ...overrides,
  };
}

export function makePage(
  recommendations: Recommendation[],
  overrides: Partial<RecommendationPageResponse> = {}
): RecommendationPageResponse {
  return {
    recommendation_id: "rec-1",
    player_id: 42,
    total_count: recommendations.length,
    recommendations,
    ...overrides,
  };
}

export function toRowMap(
  items: ReadonlyArray<Recommendation | undefined>
): Map<number, Recommendation> {
  const map = new Map<number, Recommendation>();
  items.forEach((item, idx) => {
    if (item !== undefined) map.set(idx, item);
  });
  return map;
}

export function createApiClientMock() {
  return {
    getCurrentUser: vi.fn(),
    logout: vi.fn(),
    login: vi.fn(),
    getChangelog: vi.fn().mockResolvedValue([]),
    getRecommendations: vi.fn().mockResolvedValue(null),
    getRecommendationPage: vi.fn().mockResolvedValue({
      recommendations: [],
      total_count: 0,
    }),
    cancelRecommendation: vi.fn().mockResolvedValue({}),
    sendFeedback: vi.fn().mockResolvedValue(undefined),
    submitFeedback: vi.fn().mockResolvedValue(undefined),
    getDismissedCount: vi.fn().mockResolvedValue({ count: 0 }),
    clearDismissedMaps: vi.fn().mockResolvedValue(undefined),
    listRemotePresets: vi.fn().mockResolvedValue([]),
    saveRemotePreset: vi.fn().mockResolvedValue({}),
    deleteRemotePreset: vi.fn().mockResolvedValue({ deleted: true }),
  };
}

export function renderWithApp(
  ui: ReactElement,
  { initialPath = "/", strict = false } = {}
) {
  const queryClient = createQueryClient();
  const wrap = (node: ReactElement) => {
    const content = (
      <QueryClientProvider client={queryClient}>
        <MemoryRouter initialEntries={[initialPath]}>{node}</MemoryRouter>
      </QueryClientProvider>
    );
    return strict ? <StrictMode>{content}</StrictMode> : content;
  };
  const result = render(wrap(ui));
  return {
    user: userEvent.setup(),
    queryClient,
    ...result,
    rerender: (nextUi: ReactElement) => result.rerender(wrap(nextUi)),
  };
}

interface SettingsComponentProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

function SettingsHarness({
  component: Component,
  initialSettings,
  onSettingsChange,
}: Readonly<{
  component: ComponentType<SettingsComponentProps>;
  initialSettings: Partial<RecommendationSettings>;
  onSettingsChange: (settings: RecommendationSettings) => void;
}>) {
  const [settings, setSettings] = useState<RecommendationSettings>(() => ({
    ...createDefaultSettings(),
    ...initialSettings,
  }));

  useEffect(() => {
    onSettingsChange(settings);
  }, [settings, onSettingsChange]);

  const updateSetting: UpdateSettingFn = (key, value) => {
    setSettings((current) => ({ ...current, [key]: value }));
  };

  return <Component settings={settings} updateSetting={updateSetting} />;
}

export function renderSettings(
  component: ComponentType<SettingsComponentProps>,
  initialSettings: Partial<RecommendationSettings> = {}
) {
  const latest = {
    settings: { ...createDefaultSettings(), ...initialSettings },
  };
  const { user } = renderWithApp(
    <SettingsHarness
      component={component}
      initialSettings={initialSettings}
      onSettingsChange={(settings) => {
        latest.settings = settings;
      }}
    />
  );
  return { user, latest };
}

export function mockAudioPlayback() {
  vi.spyOn(HTMLMediaElement.prototype, "play").mockImplementation(function (
    this: HTMLMediaElement
  ) {
    this.dispatchEvent(new Event("play"));
    return Promise.resolve();
  });
  vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(function (
    this: HTMLMediaElement
  ) {
    this.dispatchEvent(new Event("pause"));
  });
}
