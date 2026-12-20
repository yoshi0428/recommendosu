import { Component, type ReactNode, useEffect } from "react";
import { Button } from "react-bootstrap";

import PageShell from "./PageShell";

// The code sets this flag before the one automatic reload. Thus a page that
// fails to load again shows the message, and does not reload forever.
const RELOAD_FLAG = "page-chunk-reload";

// True if a lazy page failed because its file is gone. This usually occurs
// after a redeploy while the site was open: the old page asks for an old file.
function isChunkLoadError(error: Error | null | undefined): boolean {
  const message = String(error?.message ?? "");
  return (
    error?.name === "ChunkLoadError" ||
    /dynamically imported module|Importing a module script failed|error loading dynamically imported module/i.test(
      message
    ) ||
    // React.lazy() on a module without a default export (for example, an empty file).
    /Element type is invalid|lazy: Expected the result of a dynamic import/i.test(
      message
    )
  );
}

function reloadFlagSet(): boolean {
  try {
    return sessionStorage.getItem(RELOAD_FLAG) === "1";
  } catch {
    return true; // Without storage, never reload automatically, so that it cannot loop.
  }
}

function setReloadFlag(value: boolean): void {
  try {
    if (value) sessionStorage.setItem(RELOAD_FLAG, "1");
    else sessionStorage.removeItem(RELOAD_FLAG);
  } catch {
    // Without storage, there is nothing to do.
  }
}

// This renders next to the page. Its effect runs only after the page loaded
// and rendered. Only after that can a later failure reload again.
function PageLoaded() {
  useEffect(() => setReloadFlag(false), []);
  return null;
}

export interface PageErrorBoundaryProps {
  children: ReactNode;
}

interface PageErrorBoundaryState {
  error: Error | null;
}

/**
 * Error boundary that prevents lazy-loaded or crashing pages from leaving a blank screen.
 * Performs a single automatic reload on stale-deploy chunk load errors, and falls back
 * to a recovery view with reload and home navigation controls for all other errors.
 * Mounted inside `Suspense` keyed by route pathname so navigation resets it automatically.
 */
class PageErrorBoundary extends Component<
  PageErrorBoundaryProps,
  PageErrorBoundaryState
> {
  state: PageErrorBoundaryState = { error: null };

  static getDerivedStateFromError(error: Error): PageErrorBoundaryState {
    return { error };
  }

  componentDidCatch(error: Error): void {
    if (isChunkLoadError(error) && !reloadFlagSet()) {
      setReloadFlag(true);
      window.location.reload();
      return;
    }
    console.error(error);
  }

  render() {
    if (!this.state.error) {
      return (
        <>
          {this.props.children}
          <PageLoaded />
        </>
      );
    }

    return (
      <PageShell containerClassName="text-center">
        <h3 className="mb-3">This page didn&apos;t load</h3>
        <p className="mb-4">
          The site may have just been updated. Reloading usually fixes it.
        </p>
        <div className="d-flex justify-content-center gap-2">
          <Button variant="outline-secondary" href="/">
            Back to Recommendations
          </Button>
          <Button variant="primary" onClick={() => window.location.reload()}>
            Reload
          </Button>
        </div>
      </PageShell>
    );
  }
}

export default PageErrorBoundary;
