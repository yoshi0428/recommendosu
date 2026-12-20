import { Form, Button } from "react-bootstrap";
import { Link } from "react-router-dom";
import { CupHot } from "react-bootstrap-icons";
import ModCheckboxes from "./ModCheckboxes";
import RecommendationSettingsModal from "./recommendations/RecommendationSettingsModal.jsx";
import "./SiteHeader.css";

// The quick filters for min_<name> / max_<name>. srName is the name that
// screen readers read ("Minimum stars").
const QUICK_RANGES = [
  { name: "stars", label: "Stars", srName: "stars", step: "0.1", inputMode: "decimal", width: "60px" },
  { name: "bpm", label: "BPM", srName: "BPM", step: "1", inputMode: "numeric", width: "60px" },
  { name: "pp", label: "PP", srName: "PP", step: "1", inputMode: "numeric", width: "65px" },
];

function RangeInput({ settings, updateSetting, name, label, srName, step, inputMode, width }) {
  const input = (bound, srBound, placeholder) => {
    const key = `${bound}_${name}`;
    const id = `header-${bound}-${name}`;

    return (
      <>
        <Form.Label htmlFor={id} visuallyHidden>
          {srBound} {srName}
        </Form.Label>
        <Form.Control
          id={id}
          type="number"
          size="sm"
          placeholder={placeholder}
          value={settings[key] ?? ""}
          step={step}
          inputMode={inputMode}
          style={{ width }}
          onChange={(e) =>
            updateSetting(key, e.target.value === "" ? null : Number(e.target.value))
          }
        />
      </>
    );
  };

  return (
    <div className="site-header-desktop-only d-flex align-items-center gap-1">
      <span className="fw-semibold">{label}:</span>
      {input("min", "Minimum", "Min")}
      <span>-</span>
      {input("max", "Maximum", "Max")}
    </div>
  );
}

/**
 * Top workspace header containing quick range/mod filters on desktop,
 * compact action/nav row on mobile, run/cancel actions, and settings modal trigger.
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings state.
 * @param {(key: string, value: *) => void} props.updateSetting - Updates a top-level setting.
 * @param {(key: string, name: string, value: number) => void} props.updateNestedSetting - Updates a nested difficulty setting.
 * @param {() => void} props.onRunRecommendations - Starts recommendation generation with current settings.
 * @param {() => void} props.onCancelRecommendations - Cancels an in-flight recommendation request.
 * @param {(name: string) => { ok: boolean }} [props.onSavePreset] - Saves current settings as a named preset.
 * @param {boolean} props.loading - Whether a recommendation run is currently in progress.
 * @param {() => Promise<void>} [props.logout] - Signs out the current user when provided.
 * @returns {import("react").JSX.Element} Application header bar.
 */
function SiteHeader({
  settings,
  updateSetting,
  updateNestedSetting,
  onRunRecommendations,
  onCancelRecommendations,
  onSavePreset,
  loading,
  logout,
}) {
  const handleSubmit = (e) => {
    e.preventDefault();

    if (loading) {
      onCancelRecommendations?.();
    } else {
      onRunRecommendations?.();
    }
  };

  return (
    <header className="site-header border-bottom py-2">
      <div className="container-fluid px-3 px-md-4">
        <div className="site-header-grid row align-items-center g-2">
          <div className="site-header-coffee col-12 col-lg-2 order-last order-lg-first d-flex justify-content-center justify-content-lg-start">
            <a
              href="https://buymeacoffee.com/recommendosu"
              target="_blank"
              rel="noopener noreferrer"
              aria-label="Buy me a coffee!"
              title="Buy me a coffee!"
              className="btn btn-sm text-decoration-none text-nowrap btn-outline-warning d-inline-flex align-items-center justify-content-center gap-1"
            >
              <CupHot aria-hidden="true" />
              <span className="site-header-coffee-label">Buy me a coffee!</span>
            </a>
          </div>

          <div className="site-header-center col-12 col-lg-8">
            <div className="site-header-center-inner d-flex flex-column align-items-center gap-2 text-center w-100">
              <h1 className="mb-0 fs-4 site-header-title">
                osu! Beatmap Recommender
              </h1>

              <Form
                onSubmit={handleSubmit}
                className="site-header-form d-flex align-items-center justify-content-center flex-wrap gap-1 gap-md-2 small text-muted w-100"
              >
                {QUICK_RANGES.map((range) => (
                  <RangeInput
                    key={range.name}
                    settings={settings}
                    updateSetting={updateSetting}
                    {...range}
                  />
                ))}

                <div className="site-header-desktop-only site-header-mods d-flex flex-wrap align-items-center gap-2 ps-md-3">
                  <ModCheckboxes
                    settings={settings}
                    updateSetting={updateSetting}
                    idPrefix="header-mod-"
                    compact
                  />
                </div>

                <div className="site-header-actions d-flex align-items-center gap-2 flex-nowrap">
                  {loading ? (
                    <Button
                      type="button"
                      variant="outline-danger"
                      size="sm"
                      onClick={(e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        onCancelRecommendations?.();
                      }}
                    >
                      Cancel
                    </Button>
                  ) : (
                    <Button type="submit" variant="primary" size="sm">
                      Apply & Run
                    </Button>
                  )}

                  <RecommendationSettingsModal
                    settings={settings}
                    updateSetting={updateSetting}
                    updateNestedSetting={updateNestedSetting}
                    onRunRecommendations={onRunRecommendations}
                    onCancelRecommendations={onCancelRecommendations}
                    onSavePreset={onSavePreset}
                    loading={loading}
                  />
                </div>
              </Form>
            </div>
          </div>

          <div className="site-header-nav col-12 col-lg-2">
            <div className="d-flex align-items-center justify-content-center justify-content-lg-end gap-2">
              <Button
                as={Link}
                to="/about"
                variant="outline-secondary"
                size="sm"
              >
                About
              </Button>

              {logout && (
                <Button variant="outline-danger" size="sm" onClick={logout}>
                  Logout
                </Button>
              )}
            </div>
          </div>
        </div>
      </div>
    </header>
  );
}

export default SiteHeader;
