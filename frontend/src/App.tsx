import { lazy, Suspense } from "react";
import { Spinner } from "react-bootstrap";
import { Routes, Route, Navigate, useLocation } from "react-router-dom";

import PageErrorBoundary from "./components/PageErrorBoundary";
import PageShell from "./components/PageShell";
import { useAuth } from "./hooks/useAuth";

// Each page is a separate chunk, so a visitor downloads only the page that
// they open. Signed-out visitors and public pages never load RecommendationsPage.
const AuthScreen = lazy(() => import("./components/AuthScreen"));
const RecommendationsPage = lazy(() => import("./pages/RecommendationsPage"));
const About = lazy(() => import("./pages/About"));
const Changelog = lazy(() => import("./pages/Changelog"));
const Terms = lazy(() =>
  import("./pages/LegalPage").then((m) => ({ default: m.Terms }))
);
const Privacy = lazy(() =>
  import("./pages/LegalPage").then((m) => ({ default: m.Privacy }))
);

function LoadingScreen({ label }: Readonly<{ label: string }>) {
  return (
    <PageShell containerClassName="text-center">
      <Spinner animation="border" />

      <div className="mt-3">{label}</div>
    </PageShell>
  );
}

function HomeRoute() {
  const { user, loading, logout } = useAuth();

  if (loading) {
    return <LoadingScreen label="Checking authentication..." />;
  }

  return user ? (
    <RecommendationsPage user={user} logout={logout} />
  ) : (
    <AuthScreen />
  );
}

/**
 * Root application router that code-splits pages and guards each route with
 * an error boundary.
 */
function App() {
  const { pathname } = useLocation();

  return (
    <Suspense fallback={<LoadingScreen label="Loading..." />}>
      {/* Keying by pathname resets the error boundary automatically on navigation. */}
      <PageErrorBoundary key={pathname}>
        <Routes>
          <Route path="/about" element={<About />} />
          <Route path="/changelog" element={<Changelog />} />
          <Route path="/terms" element={<Terms />} />
          <Route path="/privacy" element={<Privacy />} />
          <Route path="/" element={<HomeRoute />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </PageErrorBoundary>
    </Suspense>
  );
}

export default App;
