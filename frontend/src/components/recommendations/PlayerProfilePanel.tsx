import { useState } from "react";
import { Button, Modal, ProgressBar } from "react-bootstrap";
import { PersonLinesFill } from "react-bootstrap-icons";

import type { PlayerProfile } from "../../types/recommendation";
import { formatModBadge } from "../../utils/recommendation";
import "../SettingsModal.css";

const SKILL_LABELS: ReadonlyArray<readonly [string, string]> = [
  ["NM1", "Aim"],
  ["NM2", "Streams"],
  ["NM3", "Alt"],
  ["NM4", "Tech"],
  ["NM5", "Speed"],
];

interface StatTile {
  key: string;
  label: string;
  value: string;
  std: string;
}

function buildStatTile(
  key: string,
  label: string,
  mean: number | null | undefined,
  std: number | null | undefined,
  digits: number,
  suffix = ""
): StatTile | null {
  if (mean == null || std == null) return null;
  return {
    key,
    label,
    value: `${mean.toFixed(digits)}${suffix}`,
    std: `± ${std.toFixed(digits)}${suffix}`,
  };
}

export interface PlayerProfileModalProps {
  profile: PlayerProfile | null;
}

/**
 * Header trigger button and clean Bootstrap modal displaying the player's
 * inferred difficulty comfort zone, mod affinity, and NM1-NM5 skill focus.
 */
function PlayerProfileModal({ profile }: Readonly<PlayerProfileModalProps>) {
  const [show, setShow] = useState(false);

  if (!profile || profile.score_count === 0) {
    return null;
  }

  const statTiles = [
    buildStatTile("sr", "Stars", profile.star_rating_mean, profile.star_rating_std, 2, "★"),
    buildStatTile("pp", "PP", profile.pp_mean, profile.pp_std, 0, "pp"),
    buildStatTile("bpm", "BPM", profile.bpm_mean, profile.bpm_std, 0),
    buildStatTile("ar", "AR", profile.ar_mean, profile.ar_std, 1),
    buildStatTile("od", "OD", profile.od_mean, profile.od_std, 1),
  ].filter((tile): tile is StatTile => tile !== null);

  const modEntries = Object.entries(profile.mod_preferences ?? {});
  const skillPrefs = profile.skill_preferences ?? {};
  const hasSkills = Object.keys(skillPrefs).length > 0;

  let topSkillSlot: string | null = null;
  let topSkillLabel: string | null = null;
  let topSkillVal = -1;
  if (hasSkills) {
    for (const [slot, label] of SKILL_LABELS) {
      const v = skillPrefs[slot] ?? 0;
      if (v > topSkillVal) {
        topSkillVal = v;
        topSkillSlot = slot;
        topSkillLabel = label;
      }
    }
  }

  return (
    <>
      <Button
        type="button"
        variant="outline-secondary"
        size="sm"
        className="d-inline-flex align-items-center gap-1 text-nowrap"
        title="View your inferred recommender profile"
        onClick={() => setShow(true)}
      >
        <PersonLinesFill size={14} aria-hidden="true" />
        <span>Profile</span>
      </Button>

      <Modal
        show={show}
        onHide={() => setShow(false)}
        size="lg"
        fullscreen="sm-down"
        centered
      >
        <Modal.Header closeButton className="py-2 px-3">
          <div className="d-flex align-items-center gap-3">
            <img
              src={`https://a.ppy.sh/${profile.player_id}`}
              alt=""
              className="profile-avatar"
              loading="lazy"
            />
            <div>
              <Modal.Title as="h5" className="mb-0">
                Player Profile
              </Modal.Title>
              <div className="small text-body-secondary">
                {profile.score_count} plays analyzed
                {topSkillLabel && (
                  <>
                    {" · "}
                    Primary focus:{" "}
                    <strong className="text-body">{topSkillLabel}</strong>
                  </>
                )}
              </div>
            </div>
          </div>
        </Modal.Header>

        <Modal.Body className="d-flex flex-column gap-3 p-3">
          {statTiles.length > 0 && (
            <section>
              <div className="small fw-semibold text-body-secondary mb-2">
                Comfort Zone
              </div>
              <div className="profile-stat-grid">
                {statTiles.map((tile) => (
                  <div key={tile.key} className="profile-stat-cell">
                    <div className="small text-body-secondary">{tile.label}</div>
                    <div className="fs-5 fw-semibold lh-sm tabular-nums">
                      {tile.value}
                    </div>
                    <div className="small text-body-secondary tabular-nums">
                      {tile.std}
                    </div>
                  </div>
                ))}
              </div>
            </section>
          )}

          {modEntries.length > 0 && (
            <section className="pt-2 border-top">
              <div className="small fw-semibold text-body-secondary mb-2">
                Mod Affinity
              </div>
              <div className="d-flex flex-wrap gap-2">
                {modEntries.map(([mod, share]) => (
                  <div
                    key={mod}
                    className="border rounded px-2 py-1 bg-body-tertiary small d-inline-flex align-items-baseline gap-2"
                  >
                    <strong>{formatModBadge(mod)}</strong>
                    <span className="text-body-secondary tabular-nums">
                      {Math.round(share * 100)}%
                    </span>
                  </div>
                ))}
              </div>
            </section>
          )}

          {hasSkills && (
            <section className="pt-2 border-top">
              <div className="small fw-semibold text-body-secondary mb-2">
                Skill Focus (NM1–NM5)
              </div>
              <div className="d-flex flex-column gap-2">
                {SKILL_LABELS.map(([slot, label]) => {
                  const pct = Math.round((skillPrefs[slot] ?? 0) * 100);
                  const isTop = slot === topSkillSlot;
                  return (
                    <div key={slot} className="profile-skill-row small">
                      <span className="d-flex align-items-center gap-2">
                        <span
                          className={`font-monospace ${
                            isTop ? "fw-semibold text-primary" : "text-body-secondary"
                          }`}
                        >
                          {slot}
                        </span>
                        <span className={isTop ? "fw-semibold text-body" : "text-body-secondary"}>
                          {label}
                        </span>
                      </span>
                      <ProgressBar
                        now={pct}
                        variant={isTop ? "primary" : "secondary"}
                        style={{ height: "7px" }}
                      />
                      <span
                        className={`text-end tabular-nums ${
                          isTop ? "fw-semibold text-body" : "text-body-secondary"
                        }`}
                      >
                        {pct}%
                      </span>
                    </div>
                  );
                })}
              </div>
            </section>
          )}
        </Modal.Body>

        <Modal.Footer className="py-2 px-3">
          <Button variant="secondary" size="sm" onClick={() => setShow(false)}>
            Close
          </Button>
        </Modal.Footer>
      </Modal>
    </>
  );
}

export default PlayerProfileModal;
