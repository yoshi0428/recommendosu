import path from "node:path";

import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

const TESTS_DIR = path.resolve(import.meta.dirname, "tests");

/** Return 404 for /.well-known/* in Vite dev server instead of SPA index.html. */
function wellKnown404Plugin() {
  return {
    name: "well-known-404",
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (req.url?.startsWith("/.well-known/")) {
          res.statusCode = 404;
          res.end("Not Found");
          return;
        }
        next();
      });
    },
  };
}

export default defineConfig({
  // Always treat frontend/ as the project root, even when Vitest is started
  // from the repo root (e.g. by the editor's Vitest extension).
  root: import.meta.dirname,
  plugins: [react(), wellKnown404Plugin()],
  server: {
    host: "0.0.0.0",
    port: 5173,
    allowedHosts: [
      "frontend",
      "localhost",
      "recommendosu.com",
    ],
  },
  test: {
    dir: TESTS_DIR,
    include: ["**/*.test.{js,jsx,ts,tsx}"],
    // jsdom is a fake browser (document, window, DOM events) running inside
    // Node, so React components can render without opening a real browser.
    environment: "jsdom",
    // Runs before every test file; adds matchers like toBeChecked().
    setupFiles: [path.join(TESTS_DIR, "setup.ts")],
    coverage: {
      provider: "v8",
      reporter: ["text", "html", "lcov"],
      include: ["src/**/*.{js,jsx,ts,tsx}"],
      exclude: ["src/main.tsx", "src/types/**", "src/**/*.d.ts"],
    },
  },
  resolve: {
    alias: {
      // Lets tests import app code as "@/components/ModOptions".
      "@": path.resolve(import.meta.dirname, "src"),
    },
  },
});
