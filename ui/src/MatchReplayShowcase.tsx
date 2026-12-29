import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  PlayerStatusDot,
  SandboxedBoardFrame,
  cachedFetchJson,
  extractInitStateFromRulesheet,
  extractMatchKeyFromUrl,
  gdlStateToXml,
  isRealPlayerName,
  isTiltyardMatch,
  pickInterestingStep,
  renderGameState,
  usePlayerActivityMap,
  type CondensedGameMatch
} from '@ggp/ui';
import type { FullMatchJson, GameRow } from './types';

export interface MatchReplayShowcaseProps {
  game: GameRow;
  xsl: string | null;
  rulesheet: string | null;
  candidateMatches: CondensedGameMatch[];
  activeMatchKey: string | null;
  onSelectMatchKey: (key: string) => void;
  loadingMatches: boolean;
}

const MATCHES_ORIGIN = 'https://matches.ggp.org';
const WWW_ORIGIN = 'https://www.ggp.org';

function formatShortDate(timestamp?: number): string {
  if (!timestamp || !Number.isFinite(timestamp)) return '';
  try {
    return new Intl.DateTimeFormat(undefined, {
      month: 'short',
      day: 'numeric',
      year: 'numeric'
    }).format(new Date(timestamp));
  } catch {
    return '';
  }
}

function sanitizePlayerName(raw: string | undefined): string {
  return (raw ?? '').replace(/\uFFFD+/g, '').replace(/\s+/g, ' ').trim();
}

function formatMatchOptionLabel(match: CondensedGameMatch): string {
  const players = (match.playerNamesFromHost ?? [])
    .map((p) => sanitizePlayerName(p))
    .filter(Boolean);
  const matchup = players.length > 0 ? players.join(' vs ') : 'Unnamed players';
  const date = formatShortDate(match.startTime);
  return date ? `${matchup} · ${date}` : matchup;
}

function isEditableTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  const tag = target.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target.isContentEditable;
}

function formatPlayerName(raw: string | undefined): string {
  return sanitizePlayerName(raw) || 'Anonymous';
}

export function MatchReplayShowcase({
  game,
  xsl,
  rulesheet,
  candidateMatches,
  activeMatchKey,
  onSelectMatchKey,
  loadingMatches
}: MatchReplayShowcaseProps) {
  const playerActivity = usePlayerActivityMap();
  const [match, setMatch] = useState<FullMatchJson | null>(null);
  const [loadedKey, setLoadedKey] = useState<string | null>(null);
  const [loadingTranscript, setLoadingTranscript] = useState(false);
  const [fallbackMode, setFallbackMode] = useState(false);
  const [step, setStep] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [outcomeRevealed, setOutcomeRevealed] = useState(false);
  const [boardHtml, setBoardHtml] = useState<string | null>(null);
  const [renderFailed, setRenderFailed] = useState(false);

  // Track failed candidate keys so auto-fallback skips broken/empty transcripts up to first 5
  const failedKeysRef = useRef<Set<string>>(new Set());
  const userSelectedRef = useRef(false);

  useEffect(() => {
    failedKeysRef.current.clear();
    userSelectedRef.current = false;
    setMatch(null);
    setLoadedKey(null);
    setFallbackMode(false);
    setStep(0);
    setPlaying(false);
    setOutcomeRevealed(false);
    setBoardHtml(null);
    setRenderFailed(false);
  }, [game.repo, game.key]);

  // Auto-select first valid candidate when matches load
  useEffect(() => {
    if (loadingMatches) return;
    if (candidateMatches.length === 0) {
      setFallbackMode(true);
      setMatch(null);
      setLoadedKey(null);
      return;
    }
    if (activeMatchKey) return;
    const firstKey = extractMatchKeyFromUrl(candidateMatches[0]?.matchURL);
    if (firstKey) {
      onSelectMatchKey(firstKey);
    } else {
      setFallbackMode(true);
    }
  }, [loadingMatches, candidateMatches, activeMatchKey, onSelectMatchKey]);

  const handleSelectChange = (key: string) => {
    userSelectedRef.current = true;
    setPlaying(false);
    setOutcomeRevealed(false);
    onSelectMatchKey(key);
  };

  // Load selected match transcript with automatic fallthrough across top 5 candidates
  useEffect(() => {
    if (!activeMatchKey) {
      return;
    }
    let cancelled = false;
    setLoadingTranscript(true);
    setPlaying(false);
    setOutcomeRevealed(false);
    setFallbackMode(false);

    const tryLoad = async (key: string): Promise<boolean> => {
      try {
        const data = await cachedFetchJson<FullMatchJson>(
          `${MATCHES_ORIGIN}/matches/${encodeURIComponent(key)}/`,
          { freshTtlMs: 300_000, staleTtlMs: 1_800_000 }
        );
        if (cancelled) return true;
        const states = data?.states ?? [];
        if (states.length === 0) {
          return false;
        }
        setMatch(data);
        setLoadedKey(key);
        setStep(pickInterestingStep(states.length));
        setFallbackMode(false);
        return true;
      } catch {
        return false;
      }
    };

    (async () => {
      const ok = await tryLoad(activeMatchKey);
      if (cancelled) return;
      if (ok) {
        setLoadingTranscript(false);
        return;
      }

      failedKeysRef.current.add(activeMatchKey);

      // Fall through up to first 5 candidate matches when auto-selecting
      if (!userSelectedRef.current) {
        const maxAutoAttempts = Math.min(5, candidateMatches.length);
        for (let i = 0; i < maxAutoAttempts; i++) {
          const nextKey = extractMatchKeyFromUrl(candidateMatches[i]?.matchURL);
          if (!nextKey || failedKeysRef.current.has(nextKey)) continue;
          const nextOk = await tryLoad(nextKey);
          if (cancelled) return;
          if (nextOk) {
            onSelectMatchKey(nextKey);
            setLoadingTranscript(false);
            return;
          }
          failedKeysRef.current.add(nextKey);
        }
      }

      setMatch(null);
      setLoadedKey(null);
      setFallbackMode(true);
      setLoadingTranscript(false);
    })();

    return () => {
      cancelled = true;
    };
  }, [activeMatchKey, candidateMatches, onSelectMatchKey]);

  const states = match?.states ?? [];
  const maxStep = Math.max(0, states.length - 1);

  // Autoplay loop
  useEffect(() => {
    if (!playing || states.length <= 1) return;
    const timer = window.setInterval(() => {
      setStep((prev) => {
        if (prev >= states.length - 1) {
          setPlaying(false);
          return prev;
        }
        return prev + 1;
      });
    }, 900);
    return () => window.clearInterval(timer);
  }, [playing, states.length]);

  const initState = useMemo(() => extractInitStateFromRulesheet(rulesheet ?? ''), [rulesheet]);
  const repoBaseUrl = `https://games.ggp.org/${game.repo}`;

  // Render active state (or init state fallback) via sandboxed XSLT
  useEffect(() => {
    if (!xsl) {
      setBoardHtml(null);
      setRenderFailed(false);
      return;
    }
    const rawState = states.length > 0 ? (states[step] ?? '') : initState;
    const stateXml = rawState ? gdlStateToXml(rawState) : '<state></state>';
    let cancelled = false;
    setRenderFailed(false);
    renderGameState(stateXml, xsl, {
      repoBaseUrl,
      width: 400,
      height: 400
    })
      .then((html) => {
        if (!cancelled) {
          setBoardHtml(html);
          setRenderFailed(false);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setBoardHtml(null);
          setRenderFailed(true);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [xsl, repoBaseUrl, states, step, initState]);

  const goFirst = useCallback(() => {
    setPlaying(false);
    setStep(0);
  }, []);

  const goPrev = useCallback(() => {
    setPlaying(false);
    setStep((s) => Math.max(0, s - 1));
  }, []);

  const goNext = useCallback(() => {
    setPlaying(false);
    setStep((s) => Math.min(maxStep, s + 1));
  }, [maxStep]);

  const goLast = useCallback(() => {
    setPlaying(false);
    setStep(maxStep);
  }, [maxStep]);

  const togglePlay = useCallback(() => {
    if (states.length <= 1) return;
    setPlaying((prev) => {
      if (!prev && step >= maxStep) {
        setStep(0);
      }
      return !prev;
    });
  }, [states.length, step, maxStep]);

  // Keyboard navigation shortcuts (ArrowLeft, ArrowRight, Home, End, P)
  useEffect(() => {
    if (states.length <= 1) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.metaKey || e.ctrlKey || e.altKey || isEditableTarget(e.target)) return;
      if (e.key === 'ArrowLeft') {
        e.preventDefault();
        goPrev();
      } else if (e.key === 'ArrowRight') {
        e.preventDefault();
        goNext();
      } else if (e.key === 'Home') {
        e.preventDefault();
        goFirst();
      } else if (e.key === 'End') {
        e.preventDefault();
        goLast();
      } else if (e.key === 'p' || e.key === 'P') {
        e.preventDefault();
        togglePlay();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [states.length, goPrev, goNext, goFirst, goLast, togglePlay]);

  const roleNames = match?.gameRoleNames?.length ? match.gameRoleNames : (game.roleNames ?? []);
  const playerNames = match?.playerNamesFromHost ?? [];
  const goals = match?.goalValues ?? [];
  const isAtEnd = states.length > 0 && step >= maxStep;
  const showScores = (isAtEnd || outcomeRevealed) && goals.length > 0;
  const activeMoves = step > 0 && match?.moves?.[step - 1] ? match.moves[step - 1] : null;
  const showMatchContent = !fallbackMode && match && states.length > 0;
  const matchDate = formatShortDate(match?.startTime);

  return (
    <section
      className="ggp-card game-replay-card"
      aria-label={`Featured match preview for ${game.gameName ?? game.key}`}
    >
      <div className="game-replay-header">
        <div className="game-replay-eyebrow-row">
          <span className="game-replay-eyebrow">
            {showMatchContent ? 'Featured Match State' : 'Starting Position'}
          </span>
          {showMatchContent && matchDate ? (
            <span className="game-replay-date">{matchDate}</span>
          ) : null}
        </div>

        {showMatchContent ? (
          <div className="game-replay-matchup">
            {playerNames.map((player, idx) => {
              const role = roleNames[idx] ?? `Role ${idx + 1}`;
              const goal = goals[idx];
              const cleanName = formatPlayerName(player);
              const activeCandidate =
                candidateMatches.find((m) => extractMatchKeyFromUrl(m.matchURL) === loadedKey) ?? null;
              const showDots = isTiltyardMatch(activeCandidate ?? match);
              const entry =
                showDots && isRealPlayerName(cleanName) ? playerActivity.getTiltyardEntry(cleanName) : null;
              return (
                <span key={`${role}-${idx}`} className="game-replay-seat">
                  <span className="game-replay-role">{role}:</span>{' '}
                  {entry ? (
                    <PlayerStatusDot status={entry.status} lastActiveAt={entry.lastActiveAt} size="sm" />
                  ) : null}
                  <strong>{cleanName}</strong>
                  {showScores && typeof goal === 'number' ? (
                    <span className="game-replay-goal">{goal}</span>
                  ) : null}
                </span>
              );
            })}
          </div>
        ) : (
          <p className="game-replay-fallback-note">
            {loadingMatches || loadingTranscript
              ? 'Loading a real match…'
              : initState
                ? 'Starting position (no recorded matches yet)'
                : 'Board preview'}
          </p>
        )}

        {showMatchContent && goals.length > 0 && !isAtEnd ? (
          <div className="game-replay-spoiler">
            {outcomeRevealed ? (
              <span className="game-replay-spoiler-note">Final score revealed</span>
            ) : (
              <>
                <span className="game-replay-spoiler-note">Outcome hidden</span>
                <button
                  type="button"
                  className="ggp-btn game-btn-xs"
                  onClick={() => setOutcomeRevealed(true)}
                >
                  Reveal final score
                </button>
              </>
            )}
          </div>
        ) : null}
      </div>

      <div className="game-replay-board-wrap">
        {boardHtml ? (
          <SandboxedBoardFrame
            html={boardHtml}
            title={`${game.gameName ?? game.key} board state`}
          />
        ) : renderFailed ? (
          <div className="game-replay-placeholder">
            <span>Board visual could not be rendered for this state.</span>
          </div>
        ) : (
          <div className="game-replay-placeholder">
            <span>{xsl ? 'Rendering board…' : 'No board stylesheet available'}</span>
          </div>
        )}
      </div>

      {showMatchContent && states.length > 1 ? (
        <div className="game-replay-controls">
          <div className="game-replay-buttons" role="group" aria-label="Replay playback controls">
            <button
              type="button"
              className="ggp-btn game-ctrl-btn"
              onClick={goFirst}
              disabled={step === 0}
              aria-label="First step"
              title="First step (Home)"
            >
              |&lt;
            </button>
            <button
              type="button"
              className="ggp-btn game-ctrl-btn"
              onClick={goPrev}
              disabled={step === 0}
              aria-label="Previous step"
              title="Previous step (←)"
            >
              &lt;
            </button>
            <button
              type="button"
              className="ggp-btn game-ctrl-btn game-ctrl-play"
              onClick={togglePlay}
              aria-label={playing ? 'Pause replay' : 'Play replay'}
              title="Play / Pause (P)"
            >
              {playing ? '⏸' : '▶'}
            </button>
            <button
              type="button"
              className="ggp-btn game-ctrl-btn"
              onClick={goNext}
              disabled={step >= maxStep}
              aria-label="Next step"
              title="Next step (→)"
            >
              &gt;
            </button>
            <button
              type="button"
              className="ggp-btn game-ctrl-btn"
              onClick={goLast}
              disabled={step >= maxStep}
              aria-label="Last step"
              title="Last step (End)"
            >
              &gt;|
            </button>
            <span className="game-step-readout" aria-live="polite">
              Step {step + 1} / {states.length}
            </span>
          </div>

          <input
            type="range"
            className="game-scrubber"
            min={0}
            max={maxStep}
            value={step}
            aria-label="Match step"
            onChange={(e) => {
              setPlaying(false);
              setStep(Number(e.target.value));
            }}
          />

          <div className="game-moves-line">
            {step === 0 ? (
              <span>Initial state</span>
            ) : activeMoves && activeMoves.length > 0 ? (
              <>
                <span className="game-moves-label">Last move:</span>{' '}
                <code>
                  {activeMoves
                    .map((mv, idx) =>
                      roleNames[idx] ? `${roleNames[idx]}: ${mv}` : mv
                    )
                    .join(' · ')}
                </code>
              </>
            ) : (
              <span>Step {step + 1}</span>
            )}
          </div>
        </div>
      ) : null}

      {candidateMatches.length > 0 ? (
        <div className="game-replay-footer">
          <select
            className="repo-select game-match-select"
            aria-label="Select match to replay"
            value={loadedKey ?? activeMatchKey ?? ''}
            onChange={(e) => {
              if (e.target.value) handleSelectChange(e.target.value);
            }}
          >
            {candidateMatches.map((m) => {
              const key = extractMatchKeyFromUrl(m.matchURL);
              if (!key) return null;
              return (
                <option key={key} value={key}>
                  {formatMatchOptionLabel(m)}
                </option>
              );
            })}
          </select>
          {loadedKey ? (
            <a
              className="game-full-match-link"
              href={`${WWW_ORIGIN}/view/all/matches/${encodeURIComponent(loadedKey)}/`}
            >
              Full match →
            </a>
          ) : null}
        </div>
      ) : null}
    </section>
  );
}
