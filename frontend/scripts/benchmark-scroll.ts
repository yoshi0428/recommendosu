#!/usr/bin/env node
/// <reference types="node" />
/**
 * Playwright virtualized scrolling benchmark for RecommendOsu (100k–10M rows).
 *
 * Intercepts /api/v1/auth/me, /api/v1/presets, /api/v1/recommend, and
 * /api/v1/recommend/:id/page so the real frontend can be stress-tested at any
 * row count without modifying the backend catalog.
 *
 * Setup (one-time browser binary download; playwright itself is in devDependencies):
 *   npx --prefix frontend playwright install chromium
 *
 * Usage:
 *   npm --prefix frontend run bench:scroll
 *   COUNTS=1000000,10000000 npm --prefix frontend run bench:scroll
 */

import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { chromium, type Browser, type Page } from "playwright";

import type {
  BeatmapStatus,
  Recommendation,
  RecommendationPageResponse,
} from "../src/types/recommendation";

interface BenchmarkWindow extends Window {
  __frames?: number[];
  __stopFrames?: boolean;
  __dismissFrames?: number[];
  __stopDismiss?: boolean;
}

interface Viewport {
  width: number;
  height: number;
}

interface VisibleRowsSnapshot {
  domScrollTop: number;
  maxDomScroll: number;
  renderedCount: number;
  firstInView: string;
  lastInView: string;
}

interface RowLayoutMetrics {
  downloadVisible: boolean;
  downloadBelowCover: boolean;
  maxVerticalOverflowPx: number;
  maxHorizontalOverflowPx: number;
}

interface WheelStats {
  frames: number;
  p50Ms: number;
  p95Ms: number;
  maxFrameMs: number;
}

interface ScenarioResult {
  label: string;
  totalCount: number;
  initMs: number;
  rowLayout: RowLayoutMetrics;
  wheelStats: WheelStats;
  pillTextAt50: string | null;
  scrub50: VisibleRowsSnapshot;
  scrub100: VisibleRowsSnapshot;
  scrollUpFromBottom: VisibleRowsSnapshot;
  backToTop: VisibleRowsSnapshot;
  dismissMaxFrameMs: number;
  heapBeforeDismissMB: number;
  heapAfterDismissMB: number;
  consoleErrors: string[];
}

const FRONTEND_DIR = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  ".."
);
const DEFAULT_BASE_URL = "http://localhost:8080";
const PREVIEW_PORT = 4173;
const COUNTS = (process.env.COUNTS || "100000,1000000,5000000,10000000")
  .split(",")
  .map((s) => Number(s.trim()))
  .filter((n) => Number.isFinite(n) && n > 0);
const SCREENSHOT_DIR = process.env.SCREENSHOT_DIR || "";

const STATUSES: readonly BeatmapStatus[] = [
  "ranked",
  "loved",
  "qualified",
  "pending",
  "wip",
  "graveyard",
];
const MODS: readonly string[] = ["NM", "HD", "HR", "DT", "HDHR", "HDDT"];

const TINY_PNG = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
  "base64"
);

async function isReachable(url: string): Promise<boolean> {
  try {
    const res = await fetch(url, { signal: AbortSignal.timeout(1000) });
    return res.ok;
  } catch {
    return false;
  }
}

async function resolveTargetUrl(): Promise<{
  baseUrl: string;
  cleanup: () => void;
}> {
  if (await isReachable(DEFAULT_BASE_URL)) {
    return { baseUrl: DEFAULT_BASE_URL, cleanup: () => {} };
  }

  const distIndex = path.join(FRONTEND_DIR, "dist", "index.html");
  if (!fs.existsSync(distIndex)) {
    throw new Error(
      `${DEFAULT_BASE_URL} is not reachable and frontend/dist is missing. ` +
        `Start the local stack or run "npm --prefix frontend run build" first.`
    );
  }

  const previewUrl = `http://127.0.0.1:${PREVIEW_PORT}`;
  const child = spawn(
    process.platform === "win32" ? "npm.cmd" : "npm",
    [
      "run",
      "preview",
      "--",
      "--host",
      "127.0.0.1",
      "--port",
      String(PREVIEW_PORT),
      "--strictPort",
    ],
    { cwd: FRONTEND_DIR, stdio: "ignore" }
  );
  const cleanup = () => {
    child.kill("SIGTERM");
  };

  for (let i = 0; i < 40; i++) {
    if (await isReachable(previewUrl)) {
      return { baseUrl: previewUrl, cleanup };
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  cleanup();
  throw new Error(`Timed out waiting for Vite preview server at ${previewUrl}`);
}

function makeRow(index: number): Recommendation {
  const n = index + 1;
  return {
    variant_id: 1_000_000_000 + n,
    beatmap_id: 2_000_000 + (index % 1_500_000),
    beatmapset_id: 100_000 + (index % 800_000),
    artist: `Artist ${index % 5000}`,
    title: `Row #${n.toLocaleString("en-US")} Synthetic Beatmap Title`,
    version:
      index % 7 === 0
        ? "Extra Long Difficulty Name For Wrapping Test"
        : "Insane",
    mods: MODS[index % MODS.length],
    status: STATUSES[index % STATUSES.length],
    star_rating: 4.5 + (index % 40) * 0.1,
    bpm: 160 + (index % 80),
    circle_size: 4.0,
    ar: 9.3,
    od: 8.5,
    length_seconds: 120 + (index % 180),
    max_combo: 600 + (index % 1200),
    pp: Math.max(50, 600 - Math.floor(index / 20000)),
    final_score: Math.max(0.01, 0.99 - index * 1e-8),
    content_similarity: 0.88,
    difficulty_score: 0.91,
    mod_preference: 1.0,
    classifier_score: 0.85,
    matched_beatmap_id: 123456,
    matched_score_id: 987654,
    matched_beatmap_title: "FREEDOM DiVE",
    matched_beatmap_artist: "xi",
    matched_difficulty_name: "FOUR DIMENSIONS",
    matched_mods: "NM",
    matched_source: "TOP_PLAY",
  };
}

function makePage(
  totalCount: number,
  offset: number,
  limit: number
): RecommendationPageResponse {
  const end = Math.min(totalCount, offset + limit);
  const recommendations: Recommendation[] = [];
  for (let i = offset; i < end; i++) {
    recommendations.push(makeRow(i));
  }
  return {
    recommendation_id: `sim-${totalCount}`,
    player_id: 10961031,
    total_count: totalCount,
    recommendations,
    player_profile: {
      player_id: 10961031,
      score_count: 2628,
      pp_mean: 350,
      star_rating_mean: 6.1,
      ar_mean: 9.4,
      od_mean: 8.8,
      bpm_mean: 185,
    },
  };
}

async function setupRoutes(page: Page, totalCount: number): Promise<void> {
  await page.route("https://assets.ppy.sh/**", (route) =>
    route.fulfill({ status: 200, contentType: "image/png", body: TINY_PNG })
  );
  await page.route("**/api/v1/auth/me", (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        player_id: 10961031,
        username: "SimPlayer",
        avatar_url: "",
        catalog_synced_at: "2026-12-27T12:00:00Z",
      }),
    })
  );
  await page.route("**/api/v1/presets", (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: "[]" })
  );
  await page.route("**/api/v1/feedback", (route) =>
    route.fulfill({ status: 204, body: "" })
  );
  await page.route("**/api/v1/recommend", (route) => {
    if (route.request().method() === "POST") {
      return route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify(makePage(totalCount, 0, 250)),
      });
    }
    return route.continue();
  });
  await page.route("**/api/v1/recommend/*/page**", (route) => {
    const url = new URL(route.request().url());
    const offset = Number(url.searchParams.get("offset") || 0);
    const limit = Number(url.searchParams.get("limit") || 250);
    return route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify(makePage(totalCount, offset, limit)),
    });
  });
}

function readVisibleRows(page: Page): Promise<VisibleRowsSnapshot> {
  return page.evaluate(() => {
    const scroller = document.querySelector<HTMLElement>(".recommendation-scroll");
    if (!scroller) {
      return {
        domScrollTop: 0,
        maxDomScroll: 0,
        renderedCount: 0,
        firstInView: "none",
        lastInView: "none",
      };
    }
    const header = document.querySelector<HTMLElement>(".recommendation-header-table");
    const scrollerRect = scroller.getBoundingClientRect();
    const headerBottom =
      header && getComputedStyle(header).display !== "none"
        ? header.getBoundingClientRect().bottom
        : scrollerRect.top;
    const rows = Array.from(
      document.querySelectorAll<HTMLTableRowElement>(".recommendation-body-table tbody tr")
    );
    const inView = rows
      .filter((r) => {
        const rect = r.getBoundingClientRect();
        return rect.bottom > headerBottom + 2 && rect.top < scrollerRect.bottom - 2;
      })
      .map((r) => /Row #([\d,]+)/.exec(r.textContent ?? "")?.[1] ?? "loading");
    return {
      domScrollTop: Math.round(scroller.scrollTop),
      maxDomScroll: Math.round(scroller.scrollHeight - scroller.clientHeight),
      renderedCount: rows.length,
      firstInView: inView[0] ?? "none",
      lastInView: inView.at(-1) ?? "none",
    };
  });
}

async function runScenario(
  browser: Browser,
  baseUrl: string,
  totalCount: number,
  viewport: Viewport,
  label: string
): Promise<ScenarioResult> {
  const context = await browser.newContext({ viewport });
  const page = await context.newPage();
  const cdp = await context.newCDPSession(page);
  await setupRoutes(page, totalCount);

  const consoleErrors: string[] = [];
  page.on("pageerror", (e) => consoleErrors.push(String(e)));
  page.on("console", (msg) => {
    if (msg.type() === "error") consoleErrors.push(msg.text());
  });

  await page.goto(baseUrl, { waitUntil: "networkidle" });

  const t0 = performance.now();
  await page.getByRole("button", { name: /Get Recommendations/i }).first().click();
  await page.waitForSelector(".recommendation-body-table tbody tr td", {
    timeout: 30000,
  });
  const initMs = +(performance.now() - t0).toFixed(1);

  if (SCREENSHOT_DIR && totalCount === Math.max(...COUNTS)) {
    fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });
    await page.screenshot({
      path: path.join(
        SCREENSHOT_DIR,
        `${label}-${viewport.width}x${viewport.height}.png`
      ),
    });
  }

  // Verify download button placement and check that mobile row content does not overflow.
  const rowLayout: RowLayoutMetrics = await page.evaluate(() => {
    const cover = document.querySelector<HTMLElement>(".recommendation-cover");
    const dl = document.querySelector<HTMLElement>(".recommendation-direct-link");
    const cells = Array.from(
      document.querySelectorAll<HTMLElement>(".recommendation-main-cell")
    ).slice(0, 6);
    let maxVerticalOverflowPx = 0;
    let maxHorizontalOverflowPx = 0;
    for (const cell of cells) {
      const content = cell.querySelector<HTMLElement>(".recommendation-row-content");
      if (!content) continue;
      maxVerticalOverflowPx = Math.max(
        maxVerticalOverflowPx,
        Math.round(content.scrollHeight - cell.clientHeight)
      );
      maxHorizontalOverflowPx = Math.max(
        maxHorizontalOverflowPx,
        Math.round(content.scrollWidth - content.clientWidth)
      );
    }
    if (!cover || !dl) {
      return {
        downloadVisible: false,
        downloadBelowCover: false,
        maxVerticalOverflowPx,
        maxHorizontalOverflowPx,
      };
    }
    const c = cover.getBoundingClientRect();
    const d = dl.getBoundingClientRect();
    return {
      downloadVisible: d.width > 0 && d.height > 0,
      downloadBelowCover: d.top >= c.bottom - 1,
      maxVerticalOverflowPx,
      maxHorizontalOverflowPx,
    };
  });

  // Measure rAF frame pacing across 25 wheel ticks.
  const scrollerBox = await page.locator(".recommendation-scroll").boundingBox();
  if (!scrollerBox) {
    throw new Error("Missing .recommendation-scroll bounding box");
  }
  await page.mouse.move(
    scrollerBox.x + scrollerBox.width / 2,
    scrollerBox.y + scrollerBox.height / 2
  );
  await page.evaluate(() => {
    const win = window as BenchmarkWindow;
    win.__frames = [];
    win.__stopFrames = false;
    let prev = performance.now();
    function tick(now: number) {
      win.__frames?.push(now - prev);
      prev = now;
      if (!win.__stopFrames) requestAnimationFrame(tick);
    }
    requestAnimationFrame(tick);
  });
  for (let i = 0; i < 25; i++) {
    await page.mouse.wheel(0, 600);
    await page.waitForTimeout(20);
  }
  await page.waitForTimeout(100);
  const wheelStats: WheelStats = await page.evaluate(() => {
    const win = window as BenchmarkWindow;
    win.__stopFrames = true;
    const frames = (win.__frames ?? []).slice(1).sort((a, b) => a - b);
    const pick = (q: number) =>
      +(frames[Math.floor(frames.length * q)] ?? 0).toFixed(1);
    return {
      frames: frames.length,
      p50Ms: pick(0.5),
      p95Ms: pick(0.95),
      maxFrameMs: +(frames.at(-1) ?? 0).toFixed(1),
    };
  });

  // Scrub the custom VirtualScrollbar immediately after wheeling (50% and 100%).
  const railBox = await page.locator(".virtual-scrollbar").boundingBox();
  if (!railBox) {
    throw new Error("Missing .virtual-scrollbar bounding box");
  }
  await page.mouse.move(
    railBox.x + railBox.width / 2,
    railBox.y + railBox.height * 0.5
  );
  await page.mouse.down();
  await page.waitForTimeout(150);
  const pillTextAt50 = await page
    .locator(".virtual-scrollbar-pill")
    .textContent()
    .catch(() => null);
  await page.mouse.up();
  await page.waitForTimeout(200);
  const scrub50 = await readVisibleRows(page);

  await page.mouse.click(
    railBox.x + railBox.width / 2,
    railBox.y + railBox.height - 2
  );
  await page.waitForTimeout(250);
  const scrub100 = await readVisibleRows(page);

  // Wheel scroll UP from 100% to verify smooth recentering.
  await page.mouse.move(
    scrollerBox.x + scrollerBox.width / 2,
    scrollerBox.y + scrollerBox.height / 2
  );
  for (let i = 0; i < 6; i++) {
    await page.mouse.wheel(0, -500);
    await page.waitForTimeout(25);
  }
  await page.waitForTimeout(200);
  const scrollUpFromBottom = await readVisibleRows(page);

  // Back to Top.
  await page.getByRole("button", { name: /Back to top/i }).click();
  await page.waitForTimeout(200);
  const backToTop = await readVisibleRows(page);

  // Dismiss 1st row and measure main-thread frame stall + JS heap delta.
  const heapBeforeDismiss = (await cdp.send("Runtime.getHeapUsage")).usedSize;
  await page.evaluate(() => {
    const win = window as BenchmarkWindow;
    win.__dismissFrames = [];
    win.__stopDismiss = false;
    let prev = performance.now();
    function tick(now: number) {
      win.__dismissFrames?.push(now - prev);
      prev = now;
      if (!win.__stopDismiss) requestAnimationFrame(tick);
    }
    requestAnimationFrame(tick);
  });
  await page.locator('button[title*="Not interested"]').first().click();
  await page.waitForTimeout(450);
  const dismissMaxFrameMs: number = await page.evaluate(() => {
    const win = window as BenchmarkWindow;
    win.__stopDismiss = true;
    return +Math.max(0, ...(win.__dismissFrames ?? []).slice(1)).toFixed(1);
  });
  const heapAfterDismiss = (await cdp.send("Runtime.getHeapUsage")).usedSize;

  await context.close();
  return {
    label,
    totalCount,
    initMs,
    rowLayout,
    wheelStats,
    pillTextAt50,
    scrub50,
    scrub100,
    scrollUpFromBottom,
    backToTop,
    dismissMaxFrameMs,
    heapBeforeDismissMB: +(heapBeforeDismiss / 1048576).toFixed(1),
    heapAfterDismissMB: +(heapAfterDismiss / 1048576).toFixed(1),
    consoleErrors,
  };
}

const { baseUrl, cleanup } = await resolveTargetUrl();
const browser = await chromium.launch({ headless: true });
try {
  const results: ScenarioResult[] = [];
  for (const count of COUNTS) {
    results.push(
      await runScenario(
        browser,
        baseUrl,
        count,
        { width: 1440, height: 900 },
        "desktop"
      )
    );
  }
  for (const count of [1_000_000, 10_000_000]) {
    if (COUNTS.includes(count)) {
      results.push(
        await runScenario(
          browser,
          baseUrl,
          count,
          { width: 390, height: 844 },
          "mobile"
        )
      );
    }
  }
  const maxCount = Math.max(...COUNTS);
  results.push(
    await runScenario(
      browser,
      baseUrl,
      maxCount,
      { width: 320, height: 568 },
      "phone-narrow"
    )
  );
  console.log(JSON.stringify(results, null, 2));
} finally {
  await browser.close();
  cleanup();
}
