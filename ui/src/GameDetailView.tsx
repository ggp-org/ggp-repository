import { useEffect, useMemo, useState } from 'react';
import {
  DataTable,
  InfoTooltip,
  MetricCard,
  PlayerStatusDot,
  StatusBadge,
  aggregatePlayerLeaderboard,
  aggregateRoleStats,
  cachedFetchJson,
  extractMatchKeyFromUrl,
  fetchGameStatistics,
  fetchRecentGameMatches,
  getMatchLifecycleStatus,
  isRealPlayerName,
  isTiltyardMatch,
  selectFeaturedMatches,
  usePlayerActivityMap,
  type CondensedGameMatch,
  type DataTableColumn,
  type GamePlayerStatRow,
  type GameStatisticsJson,
  type OverallRatingsMap,
  type StatusTone
} from '@ggp/ui';
import { MatchReplayShowcase } from './MatchReplayShowcase';
import type { GameRow, RepoId, SimilarGameItem } from './types';

const DATABASE_URL = 'https://database.ggp.org';
const WWW_ORIGIN = 'https://www.ggp.org';
const TILTYARD_ORIGIN = 'https://tiltyard.ggp.org';
const ALL_HOSTS = 'all';
const OVERALL_RATINGS_URL = `${DATABASE_URL}/statistics/all/overall`;

export interface GameDetailViewProps {
  game: GameRow;
  description: string | null;
  rulesheet: string | null;
  xsl: string | null;
  initialSimilar?: SimilarGameItem[] | null;
  onBack: () => void;
  onSelectGame: (repo: RepoId, key: string) => void;
}

function formatDate(timestamp?: number): string {
  if (!timestamp || !Number.isFinite(timestamp)) return '—';
  try {
    return new Intl.DateTimeFormat(undefined, {
      month: 'short',
      day: 'numeric',
      year: 'numeric'
    }).format(new Date(timestamp));
  } catch {
    return '—';
  }
}

function formatShortDate(timestamp?: number): string {
  if (!timestamp || !Number.isFinite(timestamp)) return '—';
  try {
    const date = new Date(timestamp);
    const sameYear = date.getFullYear() === new Date().getFullYear();
    return new Intl.DateTimeFormat(
      undefined,
      sameYear
        ? { month: 'short', day: 'numeric' }
        : { month: 'numeric', day: 'numeric', year: '2-digit' }
    ).format(date);
  } catch {
    return '—';
  }
}

function formatSigned(value: number | null): string {
  if (value === null || !Number.isFinite(value)) return '—';
  const prefix = value > 0 ? '+' : '';
  return `${prefix}${value.toFixed(2)}`;
}

function matchStatusInfo(m: CondensedGameMatch): { label: string; tone: StatusTone } {
  const status = getMatchLifecycleStatus(m);
  if (status === 'aborted') return { label: 'aborted', tone: 'danger' };
  if (status === 'completed') return { label: 'completed', tone: 'success' };
  if (status === 'abandoned') return { label: 'abandoned', tone: 'neutral' };
  return { label: 'in progress', tone: 'info' };
}

export function GameDetailView({
  game,
  description,
  rulesheet,
  xsl,
  initialSimilar,
  onBack,
  onSelectGame
}: GameDetailViewProps) {
  const playerActivity = usePlayerActivityMap();
  const [stats, setStats] = useState<GameStatisticsJson | null>(null);
  const [recentMatches, setRecentMatches] = useState<CondensedGameMatch[]>([]);
  const [overallRatings, setOverallRatings] = useState<OverallRatingsMap | null>(null);
  const [similarGames, setSimilarGames] = useState<SimilarGameItem[]>(() => initialSimilar ?? []);
  const [loadingSimilar, setLoadingSimilar] = useState(initialSimilar == null);
  const [loadingStats, setLoadingStats] = useState(true);
  const [loadingMatches, setLoadingMatches] = useState(true);
  const [activeMatchKey, setActiveMatchKey] = useState<string | null>(null);
  const [minMatches, setMinMatches] = useState<1 | 5 | 20>(1);
  const [playerQuery, setPlayerQuery] = useState('');
  const [showAllPlayers, setShowAllPlayers] = useState(false);
  const [copiedRules, setCopiedRules] = useState(false);

  const version = game.version ?? 0;
  const displayName = game.gameName ?? game.key;
  const assetBase = `/${game.repo}/games/${encodeURIComponent(game.key)}`;

  useEffect(() => {
    let cancelled = false;
    setStats(null);
    setRecentMatches([]);
    setActiveMatchKey(null);
    setLoadingStats(true);
    setLoadingMatches(true);
    setPlayerQuery('');
    setShowAllPlayers(false);
    setCopiedRules(false);

    if (initialSimilar != null) {
      setSimilarGames(initialSimilar);
      setLoadingSimilar(false);
    } else {
      setSimilarGames([]);
      setLoadingSimilar(true);
      cachedFetchJson<{ similar?: SimilarGameItem[] }>(
        `/api/similar/${encodeURIComponent(game.repo)}/${encodeURIComponent(game.key)}?limit=6`,
        { freshTtlMs: 300_000, staleTtlMs: 1_800_000 }
      )
        .then((data) => {
          if (!cancelled) {
            setSimilarGames(Array.isArray(data?.similar) ? data.similar : []);
            setLoadingSimilar(false);
          }
        })
        .catch(() => {
          if (!cancelled) {
            setSimilarGames([]);
            setLoadingSimilar(false);
          }
        });
    }

    fetchGameStatistics(DATABASE_URL, ALL_HOSTS, game.repo, game.key, version)
      .then((data) => {
        if (!cancelled) {
          setStats(data);
          setLoadingStats(false);
        }
      })
      .catch(() => {
        if (!cancelled) setLoadingStats(false);
      });

    fetchRecentGameMatches(DATABASE_URL, ALL_HOSTS, game.repo, game.key, version)
      .then((list) => {
        if (!cancelled) {
          setRecentMatches(list);
          setLoadingMatches(false);
        }
      })
      .catch(() => {
        if (!cancelled) setLoadingMatches(false);
      });

    // Defer large global Elo map so it never contends with critical per-game stats & board rendering
    const ratingsTimer = window.setTimeout(() => {
      if (cancelled) return;
      cachedFetchJson<OverallRatingsMap>(OVERALL_RATINGS_URL, {
        freshTtlMs: 300_000,
        staleTtlMs: 1_800_000
      })
        .then((data) => {
          if (!cancelled) setOverallRatings(data);
        })
        .catch(() => {
          // Ratings enrichment is optional
        });
    }, 120);

    return () => {
      cancelled = true;
      window.clearTimeout(ratingsTimer);
    };
  }, [game.repo, game.key, version, initialSimilar]);

  const roleStats = useMemo(
    () => aggregateRoleStats(stats, game.roleNames),
    [stats, game.roleNames]
  );

  const leaderboard = useMemo(
    () => aggregatePlayerLeaderboard(stats, overallRatings),
    [stats, overallRatings]
  );

  // Pick smart default min-matches threshold whenever a game's leaderboard loads
  useEffect(() => {
    if (leaderboard.length === 0) return;
    const withFive = leaderboard.filter((r) => r.totalMatches >= 5).length;
    setMinMatches(withFive >= 5 ? 5 : 1);
  }, [game.repo, game.key, leaderboard.length]);

  const filteredLeaderboard = useMemo(() => {
    const q = playerQuery.trim().toLowerCase();
    return leaderboard.filter((row) => {
      if (row.totalMatches < minMatches) return false;
      if (q && !row.playerName.toLowerCase().includes(q)) return false;
      return true;
    });
  }, [leaderboard, minMatches, playerQuery]);

  const visibleLeaderboard = useMemo(
    () => (showAllPlayers ? filteredLeaderboard : filteredLeaderboard.slice(0, 20)),
    [filteredLeaderboard, showAllPlayers]
  );

  const featuredCandidates = useMemo(
    () => selectFeaturedMatches(recentMatches, overallRatings?.eloRank, 12),
    [recentMatches, overallRatings?.eloRank]
  );

  const recordedMatchesCount =
    Array.isArray(stats?.averageMoves) && Number.isFinite(stats.averageMoves[1])
      ? Math.round(stats.averageMoves[1])
      : null;
  const avgMoves =
    Array.isArray(stats?.averageMoves) &&
    Number.isFinite(stats.averageMoves[0]) &&
    (recordedMatchesCount ?? 0) > 0
      ? stats.averageMoves[0]
      : null;
  const meanSkillCorrelation = useMemo(() => {
    const vals = roleStats
      .map((r) => r.skillCorrelation)
      .filter((v): v is number => v !== null && Number.isFinite(v));
    if (vals.length === 0) return null;
    return vals.reduce((a, b) => a + b, 0) / vals.length;
  }, [roleStats]);

  const playerColumns = useMemo<DataTableColumn<GamePlayerStatRow>[]>(() => {
    const cols: DataTableColumn<GamePlayerStatRow>[] = [
      {
        key: 'player',
        header: 'Player',
        isRowHeader: true,
        sortValue: (r) => r.playerName,
        render: (r) => {
          const entry = isRealPlayerName(r.playerName) ? playerActivity.getTiltyardEntry(r.playerName) : null;
          return (
            <a
              className="ggp-player-inline"
              href={`${WWW_ORIGIN}/view/all/players/${encodeURIComponent(r.playerName)}/`}
            >
              {entry ? (
                <PlayerStatusDot status={entry.status} lastActiveAt={entry.lastActiveAt} size="sm" />
              ) : null}
              <span>{r.playerName}</span>
            </a>
          );
        }
      },
      {
        key: 'avgScore',
        header: 'Avg Score',
        sortType: 'number',
        defaultSortDirection: 'desc',
        align: 'end',
        sortValue: (r) => r.avgScore,
        render: (r) => r.avgScore.toFixed(1)
      },
      {
        key: 'matches',
        header: 'Matches',
        sortType: 'number',
        defaultSortDirection: 'desc',
        align: 'end',
        sortValue: (r) => r.totalMatches,
        render: (r) => r.totalMatches.toLocaleString()
      }
    ];

    if (roleStats.length >= 2 && roleStats.length <= 4) {
      roleStats.forEach((rs, idx) => {
        cols.push({
          key: `role-${idx}`,
          header: rs.roleName,
          sortType: 'number',
          defaultSortDirection: 'desc',
          align: 'end',
          sortValue: (r) => r.roleScores[idx] ?? null,
          render: (r) => {
            const val = r.roleScores[idx];
            return typeof val === 'number' && Number.isFinite(val) ? val.toFixed(1) : '—';
          }
        });
      });
    }

    cols.push({
      key: 'elo',
      header: 'Global Elo',
      sortType: 'number',
      defaultSortDirection: 'desc',
      align: 'end',
      sortValue: (r) => r.elo,
      render: (r) => {
        if (r.elo === null) return '—';
        const rounded = Math.round(r.elo);
        return (Object.is(rounded, -0) ? 0 : rounded).toLocaleString();
      }
    });
    return cols;
  }, [roleStats, playerActivity]);

  const visibleRecentMatches = useMemo(() => recentMatches.slice(0, 15), [recentMatches]);

  const handleCopyRules = async () => {
    if (!rulesheet || typeof navigator === 'undefined' || !navigator.clipboard) return;
    try {
      await navigator.clipboard.writeText(rulesheet);
      setCopiedRules(true);
      window.setTimeout(() => setCopiedRules(false), 1800);
    } catch {
      // Clipboard write may be blocked
    }
  };

  const handleReplayFromTable = (matchKey: string) => {
    setActiveMatchKey(matchKey);
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  return (
    <div className="game-page">
      <div className="game-topbar">
        <button type="button" className="ggp-btn game-back-btn" onClick={onBack}>
          ← All Game Rulesets
        </button>
        <div className="game-topbar-meta">
          <span className="game-breadcrumb">
            <code>{game.repo}</code> · v{version}
          </span>
          <a
            className="game-host-stats-link"
            href={`${WWW_ORIGIN}/view/all/games/${encodeURIComponent(game.repo)}/${encodeURIComponent(game.key)}/v${version}/`}
          >
            Host stats →
          </a>
        </div>
      </div>

      <section
        className={`game-hero-grid${game.stylesheet ? '' : ' game-hero-single'}`}
        aria-label={`Overview for ${displayName}`}
      >
        <div className="game-hero-info">
          <div className="game-title-block">
            <h1>{displayName}</h1>
            <div className="game-key-line">
              <code>{game.key}</code>
              {game.curator ? <span className="game-curator">Curated by {game.curator}</span> : null}
            </div>
          </div>

          <div className="repo-badges" aria-label="Game attributes">
            <span className="repo-collection-pill">{game.repo}</span>
            <StatusBadge tone="info" label={`v${version}`} />
            {game.numRoles != null ? (
              <StatusBadge
                tone="info"
                label={`${game.numRoles} ${game.numRoles === 1 ? 'role' : 'roles'}${game.roleNames?.length ? ` (${game.roleNames.join(', ')})` : ''}`}
              />
            ) : null}
            {game.user_interface ? <StatusBadge tone="success" label="Human UI" /> : null}
            {game.stylesheet ? <StatusBadge tone="success" label="Board Visual" /> : null}
          </div>

          {description ? <p className="game-description">{description}</p> : null}

          {game.repo === 'base' ? (
            <div className="game-play-block">
              {game.user_interface ? (
                <div className="game-play-actions">
                  <a
                    className="ggp-btn game-play-primary"
                    href={`${TILTYARD_ORIGIN}/#play&game=${encodeURIComponent(game.key)}&autostart=1`}
                  >
                    Play Now
                  </a>
                </div>
              ) : (
                <div className="game-play-actions">
                  <a
                    className="ggp-btn game-play-secondary"
                    href={`${TILTYARD_ORIGIN}/#play&game=${encodeURIComponent(game.key)}`}
                  >
                    Play on Tiltyard
                  </a>
                  <span className="game-play-hint">
                    {game.stylesheet
                      ? 'Uses board visual & move picker'
                      : 'Text move-picker mode'}
                  </span>
                </div>
              )}
            </div>
          ) : null}

          <div className="game-quick-stats" aria-label="Quick game statistics">
            <MetricCard
              label="Recorded Matches"
              value={loadingStats ? '…' : recordedMatchesCount !== null ? recordedMatchesCount.toLocaleString() : '0'}
              detail="All hosts"
            />
            <MetricCard
              label="Avg Length"
              value={loadingStats ? '…' : avgMoves !== null ? `${avgMoves.toFixed(1)}` : '—'}
              detail={avgMoves !== null ? 'Moves per match' : 'No data yet'}
            />
            <MetricCard
              label="Players Ranked"
              value={loadingStats ? '…' : leaderboard.length.toLocaleString()}
              detail="With recorded scores"
            />
            <MetricCard
              label="Skill Signal"
              value={loadingStats ? '…' : formatSigned(meanSkillCorrelation)}
              detail="Mean correlation (r)"
              infoLabel="About Skill Signal"
              info={
                <>
                  <p>
                    <strong>Skill Signal (Mean r)</strong> measures how strongly higher-rated
                    players outscore weaker players in this game (from &minus;1.00 to +1.00).
                    Values closer to +1.00 mean the game reliably rewards playing skill; values
                    near 0 indicate mostly luck, draws, or forced play.
                  </p>
                  <p>
                    <strong>How it&apos;s calculated:</strong> For each role, GGP computes the
                    Pearson correlation (r) across players between each player&apos;s weighted
                    average score in that role and their overall Agon skill rating across all
                    games. Skill Signal is the mean of those per-role correlations.
                  </p>
                </>
              }
            />
          </div>
        </div>

        {game.stylesheet ? (
          <MatchReplayShowcase
            game={game}
            xsl={xsl}
            rulesheet={rulesheet}
            candidateMatches={featuredCandidates}
            activeMatchKey={activeMatchKey}
            onSelectMatchKey={setActiveMatchKey}
            loadingMatches={loadingMatches}
          />
        ) : null}
      </section>

      {roleStats.length > 0 ? (
        <section className="ggp-card game-role-panel" aria-label="Role balance and characteristics">
          <div className="game-role-panel-header">
            <h2>Role Balance</h2>
            <InfoTooltip label="About Role Balance">
              <p>
                Shows each role&apos;s weighted average score (0&ndash;100), Agon difficulty, and
                sample count across all hosts.
              </p>
              <p>
                <strong>Skill r:</strong> Pearson correlation (r) across players between each
                player&apos;s weighted average score in that role and their overall Agon skill
                rating across all games.
              </p>
            </InfoTooltip>
          </div>
          <div className="game-role-list">
            {roleStats.map((rs) => {
              const barPct = rs.avgScore !== null ? Math.max(0, Math.min(100, rs.avgScore)) : 0;
              const diffPct =
                rs.agonScaledDifficulty !== null
                  ? `${Math.round(Math.max(0, Math.min(1, rs.agonScaledDifficulty)) * 100)}%`
                  : '—';
              return (
                <div key={rs.roleIndex} className="game-role-row">
                  <span className="game-role-name">{rs.roleName}</span>
                  <div className="game-role-bar-group">
                    <div
                      className="game-role-bar"
                      role="progressbar"
                      aria-label={`${rs.roleName} average score`}
                      aria-valuemin={0}
                      aria-valuemax={100}
                      aria-valuenow={Math.round(barPct)}
                    >
                      <div className="game-role-bar-fill" style={{ width: `${barPct}%` }} />
                    </div>
                    <span className="game-role-score">
                      {rs.avgScore !== null ? rs.avgScore.toFixed(1) : '—'}
                    </span>
                  </div>
                  <div className="game-role-inline-stats">
                    <span>
                      Difficulty <strong>{diffPct}</strong>
                    </span>
                    <span>
                      Skill r <strong>{formatSigned(rs.skillCorrelation)}</strong>
                    </span>
                    <span>
                      Samples <strong>{rs.matchSamples.toLocaleString()}</strong>
                    </span>
                  </div>
                </div>
              );
            })}
          </div>
        </section>
      ) : null}

      <section className="game-section" aria-label="Top players at this game">
        <div className="game-section-header">
          <div>
            <h2>Top Players</h2>
            <span className="game-section-sub">
              Weighted average score across recorded matches ({filteredLeaderboard.length} shown)
            </span>
          </div>
          {leaderboard.length > 0 ? (
            <div className="game-filter-row">
              <div className="repo-chips" role="group" aria-label="Minimum matches filter">
                {([1, 5, 20] as const).map((threshold) => (
                  <button
                    key={threshold}
                    type="button"
                    className="ggp-btn repo-chip"
                    aria-pressed={minMatches === threshold}
                    onClick={() => {
                      setMinMatches(threshold);
                      setShowAllPlayers(false);
                    }}
                  >
                    {threshold === 1 ? 'All (≥1)' : `≥ ${threshold}`}
                  </button>
                ))}
              </div>
              {leaderboard.length > 12 ? (
                <input
                  type="search"
                  className="repo-input game-player-search"
                  placeholder="Filter player…"
                  aria-label="Filter players"
                  value={playerQuery}
                  onChange={(e) => setPlayerQuery(e.target.value)}
                />
              ) : null}
            </div>
          ) : null}
        </div>

        <div className="game-players-table">
          <DataTable<GamePlayerStatRow>
            caption={`Top players in ${displayName}`}
            rows={visibleLeaderboard}
            rowKey={(r) => r.playerName}
            defaultSort={{ key: 'avgScore', direction: 'desc' }}
            emptyMessage={
              loadingStats
                ? 'Loading player statistics…'
                : leaderboard.length === 0
                  ? 'No ranked player statistics recorded for this game yet.'
                  : 'No players match the current filter.'
            }
            columns={playerColumns}
          />
        </div>

        {filteredLeaderboard.length > 20 ? (
          <div className="game-table-more">
            <button
              type="button"
              className="ggp-btn"
              onClick={() => setShowAllPlayers((v) => !v)}
            >
              {showAllPlayers
                ? 'Show top 20 players'
                : `Show all ${filteredLeaderboard.length} players`}
            </button>
          </div>
        ) : null}
      </section>

      <section className="game-section" aria-label="Recent matches">
        <div className="game-section-header">
          <div>
            <h2>Recent Matches</h2>
            <span className="game-section-sub">Latest matches observed across all hosts</span>
          </div>
          <a
            className="game-subtle-link"
            href={`${WWW_ORIGIN}/view/all/games/${game.repo}/${encodeURIComponent(game.key)}/v${version}/`}
          >
            View full host statistics on www.ggp.org →
          </a>
        </div>

        <div className="game-matches-table">
          <DataTable<CondensedGameMatch>
            caption={`Recent matches of ${displayName}`}
            rows={visibleRecentMatches}
            rowKey={(m) => extractMatchKeyFromUrl(m.matchURL) || m.matchId || `${m.startTime ?? 0}-${(m.playerNamesFromHost ?? []).join('-')}`}
            emptyMessage={
              loadingMatches
                ? 'Loading recent matches…'
                : 'No recent matches recorded for this game yet.'
            }
            columns={[
              {
                key: 'matchup',
                header: 'Matchup',
                isRowHeader: true,
                render: (m) => {
                  const key = extractMatchKeyFromUrl(m.matchURL);
                  const players = m.playerNamesFromHost ?? [];
                  const goals = m.goalValues ?? [];
                  const matchup =
                    players.length === 0 ? (
                      'Unnamed players'
                    ) : (
                      <span className="game-matchup-inline">
                        {players.map((p, idx) => {
                          const label = p?.trim() || 'Anonymous';
                          const g = m.isCompleted && typeof goals[idx] === 'number' ? ` (${goals[idx]})` : '';
                          const showDots = isTiltyardMatch(m);
                          const entry =
                            showDots && isRealPlayerName(label) ? playerActivity.getTiltyardEntry(label) : null;
                          return (
                            <span key={`${idx}-${label}`}>
                              {idx > 0 ? ' vs ' : ''}
                              {entry ? (
                                <PlayerStatusDot status={entry.status} lastActiveAt={entry.lastActiveAt} size="sm" />
                              ) : null}
                              {label}
                              {g}
                            </span>
                          );
                        })}
                      </span>
                    );
                  const lifecycle = getMatchLifecycleStatus(m);
                  const pill =
                    lifecycle === 'aborted'
                      ? { cls: 'is-aborted', label: 'Aborted' }
                      : lifecycle === 'abandoned'
                        ? { cls: 'is-abandoned', label: 'Abandoned' }
                        : lifecycle === 'in_progress'
                          ? { cls: 'is-progress', label: 'Live' }
                          : null;
                  return (
                    <div className="game-match-cell">
                      {key ? (
                        <a
                          className="game-match-link"
                          href={`${WWW_ORIGIN}/view/all/matches/${encodeURIComponent(key)}/`}
                        >
                          {matchup}
                        </a>
                      ) : (
                        <span className="game-match-link">{matchup}</span>
                      )}
                      {pill ? (
                        <span className={`game-match-mobile-pill ${pill.cls}`}>{pill.label}</span>
                      ) : null}
                    </div>
                  );
                }
              },
              {
                key: 'date',
                header: 'Date',
                align: 'end',
                render: (m) => (
                  <>
                    <span className="game-match-date-desktop">{formatDate(m.startTime)}</span>
                    <span className="game-match-date-mobile">{formatShortDate(m.startTime)}</span>
                  </>
                )
              },
              {
                key: 'status',
                header: 'Status',
                render: (m) => {
                  const info = matchStatusInfo(m);
                  return <StatusBadge tone={info.tone} label={info.label} />;
                }
              },
              {
                key: 'actions',
                header: 'Actions',
                render: (m) => {
                  const key = extractMatchKeyFromUrl(m.matchURL);
                  if (!key) return '—';
                  return (
                    <div className="repo-detail-links">
                      {game.stylesheet ? (
                        <button
                          type="button"
                          className="ggp-btn game-btn-xs"
                          onClick={() => handleReplayFromTable(key)}
                        >
                          Replay above
                        </button>
                      ) : null}
                      <a href={`${WWW_ORIGIN}/view/all/matches/${encodeURIComponent(key)}/`}>
                        View match
                      </a>
                    </div>
                  );
                }
              }
            ]}
          />
        </div>
      </section>

      <details className="ggp-card game-disclosure" open={!game.stylesheet}>
        <summary>
          GDL Rulesheet &amp; Raw Assets{game.rulesheet ? ` (${game.rulesheet})` : ''}
        </summary>
        <div className="game-disclosure-body">
          <div className="game-assets-bar">
            <div className="repo-detail-links">
              <a href={`${assetBase}/`}>Metadata JSON</a>
              {game.rulesheet ? (
                <a href={`${assetBase}/${game.rulesheet}`}>Download {game.rulesheet}</a>
              ) : null}
              {game.stylesheet ? (
                <a href={`${assetBase}/${game.stylesheet}`}>Download {game.stylesheet}</a>
              ) : null}
              {game.user_interface ? (
                <a href={`${assetBase}/${game.user_interface}`}>Download {game.user_interface}</a>
              ) : null}
            </div>
            {rulesheet ? (
              <button type="button" className="ggp-btn game-btn-xs" onClick={handleCopyRules}>
                {copiedRules ? 'Copied!' : 'Copy GDL'}
              </button>
            ) : null}
          </div>
          {rulesheet ? (
            <pre className="repo-rules-pre">{rulesheet}</pre>
          ) : (
            <p className="game-section-sub">Rulesheet not loaded.</p>
          )}
        </div>
      </details>

      {(loadingSimilar || similarGames.length > 0) ? (
        <section className="game-section" aria-label="Similar games">
          <div className="game-section-header">
            <div>
              <div className="game-similar-heading">
                <h2>Similar Games</h2>
                <InfoTooltip label="About Similar Games">
                  <p>
                    <strong>Similar Games</strong> compares GDL rule predicates, move structure,
                    role count, structural complexity, and description keywords across the catalog.
                  </p>
                  <p>
                    <strong>Diversity reranking:</strong> After scoring candidates, recommendations
                    are diversified across game families so you discover genuinely distinct related
                    games instead of near-duplicate variants.
                  </p>
                </InfoTooltip>
              </div>
              <span className="game-section-sub">
                Related by GDL rules, roles, and mechanics — diversified across game families
              </span>
            </div>
          </div>

          {loadingSimilar && similarGames.length === 0 ? (
            <p className="game-section-sub">Finding similar games…</p>
          ) : (
            <div className="game-similar-grid">
              {similarGames.map((item) => {
                const href = `/?repo=${encodeURIComponent(item.repo)}&game=${encodeURIComponent(item.key)}`;
                return (
                  <a
                    key={`${item.repo}:${item.key}`}
                    className="ggp-card game-similar-card"
                    href={href}
                    onClick={(e) => {
                      if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
                        return;
                      }
                      e.preventDefault();
                      onSelectGame(item.repo, item.key);
                    }}
                  >
                    <div className="game-similar-top">
                      <span className="game-similar-title">{item.gameName || item.key}</span>
                      {item.numRoles > 0 ? (
                        <span className="game-similar-mobile-meta">{item.numRoles}P</span>
                      ) : null}
                      <span className="game-similar-score">
                        {item.score}%<span className="game-similar-score-suffix"> match</span>
                      </span>
                    </div>
                    <div className="repo-badges">
                      {item.numRoles > 0 ? <StatusBadge tone="info" label={`${item.numRoles}P`} /> : null}
                      {item.hasHumanUi ? <StatusBadge tone="success" label="Human UI" /> : null}
                      {item.hasStylesheet ? <StatusBadge tone="info" label="Visual" /> : null}
                      <span className="repo-collection-pill">{item.repo}</span>
                    </div>
                    {item.reasons.length > 0 ? (
                      <div className="game-similar-reasons">
                        {item.reasons.map((reason) => (
                          <span key={reason} className="game-similar-reason">
                            {reason}
                          </span>
                        ))}
                      </div>
                    ) : null}
                  </a>
                );
              })}
            </div>
          )}
        </section>
      ) : null}
    </div>
  );
}
