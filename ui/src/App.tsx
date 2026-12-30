import { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertBanner,
  AppShell,
  DataTable,
  cachedFetchJson,
  peekCachedJson,
  type DataTableColumn,
  type DataTableSortState
} from '@ggp/ui';
import type {
  CatalogResponse,
  GameBundleResponse,
  GameRow,
  RepoFilter,
  RepoId
} from './types';

const GameDetailView = lazy(() =>
  import('./GameDetailView').then((m) => ({ default: m.GameDetailView }))
);

const REPO_IDS: RepoId[] = ['base', 'dresden', 'stanford'];
const PAGE_STEP = 60;
const COLLATOR = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });
const TILTYARD_ORIGIN = 'https://tiltyard.ggp.org';

function parseUrlParams(): { repo: RepoFilter; q: string; gameKey: string } {
  const params = new URLSearchParams(window.location.search);
  const path = window.location.pathname.toLowerCase();
  const repoParam = params.get('repo')?.toLowerCase();
  let repo: RepoFilter = 'all';
  if (repoParam === 'base' || repoParam === 'dresden' || repoParam === 'stanford' || repoParam === 'all') {
    repo = repoParam;
  } else if (path.startsWith('/base')) {
    repo = 'base';
  } else if (path.startsWith('/dresden')) {
    repo = 'dresden';
  } else if (path.startsWith('/stanford')) {
    repo = 'stanford';
  }
  return {
    repo,
    q: params.get('q') ?? '',
    gameKey: params.get('game') ?? ''
  };
}

function buildUrlSearch(repoFilter: RepoFilter, search: string, selected: GameRow | null): string {
  const params = new URLSearchParams();
  if (selected) {
    params.set('repo', selected.repo);
    params.set('game', selected.key);
  } else {
    if (repoFilter !== 'all') params.set('repo', repoFilter);
    if (search.trim()) params.set('q', search.trim());
  }
  const qs = params.toString();
  return qs ? `${window.location.pathname}?${qs}` : window.location.pathname;
}

function repoLabel(repo: RepoFilter): string {
  return repo === 'all' ? 'All Collections' : repo.charAt(0).toUpperCase() + repo.slice(1);
}

function bundleToGameRow(bundle: GameBundleResponse): GameRow {
  return {
    repo: bundle.repo,
    key: bundle.key,
    ...bundle.meta
  };
}

export function App() {
  const initial = useMemo(() => parseUrlParams(), []);
  const initialCatalog = useMemo(
    () => peekCachedJson<CatalogResponse>('/api/catalog', 1_800_000),
    []
  );

  const [repoFilter, setRepoFilter] = useState<RepoFilter>(initial.repo);
  const [allGames, setAllGames] = useState<GameRow[]>(() => initialCatalog?.games ?? []);
  const [catalogLoaded, setCatalogLoaded] = useState(Boolean(initialCatalog?.games?.length));
  const [catalogLoading, setCatalogLoading] = useState(false);
  const [catalogError, setCatalogError] = useState<string | null>(null);
  const [urlQuery, setUrlQuery] = useState(initial.q);
  const [roleFilter, setRoleFilter] = useState<'all' | '1' | '2' | '3+'>('all');
  const [onlyVisual, setOnlyVisual] = useState(false);
  const [onlyHumanUi, setOnlyHumanUi] = useState(false);
  const [sortState, setSortState] = useState<DataTableSortState | null>(null);
  const [visibleLimit, setVisibleLimit] = useState(PAGE_STEP);

  const [selected, setSelected] = useState<GameRow | null>(null);
  const [selectedBundle, setSelectedBundle] = useState<GameBundleResponse | null>(null);
  const [loadingGame, setLoadingGame] = useState(Boolean(initial.gameKey));
  const [gameError, setGameError] = useState<string | null>(null);

  const browseDrawerRef = useRef<HTMLDetailsElement | null>(null);
  const catalogFetchRef = useRef<Promise<void> | null>(null);
  const prefetchedRef = useRef<Set<string>>(new Set());
  const activeSelectionRef = useRef<string | null>(initial.gameKey ? `${initial.repo}:${initial.gameKey}` : null);

  const ensureCatalogLoaded = useCallback(() => {
    if (catalogFetchRef.current) return;
    if (!initialCatalog?.games?.length) {
      setCatalogLoading(true);
    }
    setCatalogError(null);
    catalogFetchRef.current = cachedFetchJson<CatalogResponse>('/api/catalog', {
      freshTtlMs: 60_000,
      staleTtlMs: 300_000,
      onUpdate: (fresh) => {
        if (Array.isArray(fresh?.games)) {
          setAllGames(fresh.games);
          setCatalogLoaded(true);
          setCatalogLoading(false);
        }
      }
    })
      .then((data) => {
        if (Array.isArray(data?.games)) {
          setAllGames(data.games);
          setCatalogLoaded(true);
        }
        setCatalogLoading(false);
      })
      .catch((err: unknown) => {
        catalogFetchRef.current = null;
        setCatalogLoading(false);
        if (!initialCatalog?.games?.length) {
          setCatalogError(err instanceof Error ? err.message : 'Unable to load catalog');
        }
      });
  }, [initialCatalog]);

  const loadSingleGameBundle = useCallback(async (repoHint: RepoFilter, key: string) => {
    const cleanKey = key.trim();
    if (!cleanKey) return;
    const reqId = `${repoHint}:${cleanKey}`;
    activeSelectionRef.current = reqId;
    setLoadingGame(true);
    setGameError(null);

    const candidates: RepoId[] =
      repoHint !== 'all'
        ? [repoHint, ...REPO_IDS.filter((r) => r !== repoHint)]
        : ['base', 'dresden', 'stanford'];

    for (const repo of candidates) {
      const url = `/api/game/${encodeURIComponent(repo)}/${encodeURIComponent(cleanKey)}`;
      try {
        const bundle = await cachedFetchJson<GameBundleResponse>(url, {
          freshTtlMs: 60_000,
          staleTtlMs: 300_000,
          onUpdate: (fresh) => {
            if (activeSelectionRef.current === reqId && fresh?.meta) {
              setSelectedBundle(fresh);
              setSelected(bundleToGameRow(fresh));
            }
          }
        });
        if (bundle?.meta) {
          if (activeSelectionRef.current === reqId) {
            setSelectedBundle(bundle);
            setSelected(bundleToGameRow(bundle));
            setLoadingGame(false);
          }
          return;
        }
      } catch {
        // Try next repository candidate
      }
    }

    if (activeSelectionRef.current === reqId) {
      setSelected(null);
      setSelectedBundle(null);
      setLoadingGame(false);
      setGameError(`Could not find game ruleset "${cleanKey}".`);
    }
  }, []);

  const prefetchGameBundle = useCallback((repo: RepoId, key: string) => {
    const id = `${repo}:${key}`;
    if (prefetchedRef.current.has(id)) return;
    prefetchedRef.current.add(id);
    const url = `/api/game/${encodeURIComponent(repo)}/${encodeURIComponent(key)}`;
    void cachedFetchJson<GameBundleResponse>(url, {
      freshTtlMs: 60_000,
      staleTtlMs: 300_000
    }).catch(() => {
      prefetchedRef.current.delete(id);
    });
  }, []);

  // Initial load: direct game URL skips /api/catalog completely for instant TTFB/LCP
  useEffect(() => {
    if (initial.gameKey) {
      void loadSingleGameBundle(initial.repo, initial.gameKey);
    } else {
      ensureCatalogLoaded();
    }
  }, [initial.gameKey, initial.repo, loadSingleGameBundle, ensureCatalogLoaded]);

  // Browser back/forward support
  useEffect(() => {
    const onPopState = () => {
      const next = parseUrlParams();
      setRepoFilter(next.repo);
      setUrlQuery(next.q);
      if (next.gameKey) {
        void loadSingleGameBundle(next.repo, next.gameKey);
      } else {
        activeSelectionRef.current = null;
        setSelected(null);
        setSelectedBundle(null);
        setGameError(null);
        ensureCatalogLoaded();
      }
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, [loadSingleGameBundle, ensureCatalogLoaded]);

  // Keep filter URL shareable while viewing catalog
  useEffect(() => {
    if (selected || loadingGame) return;
    const nextUrl = buildUrlSearch(repoFilter, urlQuery, null);
    if (nextUrl !== `${window.location.pathname}${window.location.search}`) {
      window.history.replaceState({}, '', nextUrl);
    }
  }, [repoFilter, urlQuery, selected, loadingGame]);

  // Update document title, meta description, and canonical link
  useEffect(() => {
    const title = selected
      ? `${selected.gameName ?? selected.key} — GGP.org Game Rulesets`
      : 'Game Rulesets — GGP.org';
    const canonical = selected
      ? `https://games.ggp.org/?repo=${encodeURIComponent(selected.repo)}&game=${encodeURIComponent(selected.key)}`
      : repoFilter !== 'all'
        ? `https://games.ggp.org/?repo=${encodeURIComponent(repoFilter)}`
        : 'https://games.ggp.org/';
    const description = selected
      ? `Explore ${selected.gameName ?? selected.key} (${selected.repo}/${selected.key}): ruleset, board visualization, match statistics, top players, and live play on GGP.org.`
      : 'Browse and search open General Game Playing (GDL) game rulesets across the Base, Dresden, and Stanford collections with board visualizers, statistics, and live play.';

    document.title = title;
    const upsertMeta = (attr: 'name' | 'property', key: string, content: string) => {
      let el = document.head.querySelector<HTMLMetaElement>(`meta[${attr}="${key}"]`);
      if (!el) {
        el = document.createElement('meta');
        el.setAttribute(attr, key);
        document.head.appendChild(el);
      }
      el.setAttribute('content', content);
    };
    upsertMeta('name', 'description', description);
    upsertMeta('property', 'og:title', title);
    upsertMeta('property', 'og:description', description);
    upsertMeta('property', 'og:url', canonical);
    upsertMeta('name', 'twitter:title', title);
    upsertMeta('name', 'twitter:description', description);
    let canonEl = document.head.querySelector<HTMLLinkElement>('link[rel="canonical"]');
    if (!canonEl) {
      canonEl = document.createElement('link');
      canonEl.setAttribute('rel', 'canonical');
      document.head.appendChild(canonEl);
    }
    canonEl.setAttribute('href', canonical);
  }, [selected, repoFilter]);

  // Reset pagination whenever filters or sort change
  useEffect(() => {
    setVisibleLimit(PAGE_STEP);
  }, [repoFilter, urlQuery, roleFilter, onlyVisual, onlyHumanUi, sortState]);

  const openGame = useCallback(
    (repo: RepoId, key: string, knownRow?: GameRow) => {
      if (browseDrawerRef.current) {
        browseDrawerRef.current.open = false;
      }
      const reqId = `${repo}:${key}`;
      activeSelectionRef.current = reqId;
      const cachedBundle = peekCachedJson<GameBundleResponse>(
        `/api/game/${encodeURIComponent(repo)}/${encodeURIComponent(key)}`,
        300_000
      );
      if (cachedBundle?.meta) {
        const row = bundleToGameRow(cachedBundle);
        setSelected(row);
        setSelectedBundle(cachedBundle);
        setLoadingGame(false);
        setGameError(null);
        const nextUrl = buildUrlSearch(row.repo, '', row);
        if (nextUrl !== `${window.location.pathname}${window.location.search}`) {
          window.history.pushState({ repo: row.repo, game: row.key }, '', nextUrl);
        }
        window.scrollTo({ top: 0, behavior: 'smooth' });
        // Background refresh if stale
        void cachedFetchJson<GameBundleResponse>(
          `/api/game/${encodeURIComponent(repo)}/${encodeURIComponent(key)}`,
          {
            freshTtlMs: 60_000,
            staleTtlMs: 300_000,
            onUpdate: (fresh) => {
              if (activeSelectionRef.current === reqId && fresh?.meta) {
                setSelectedBundle(fresh);
                setSelected(bundleToGameRow(fresh));
              }
            }
          }
        ).catch(() => {});
        return;
      }

      if (knownRow) {
        setSelected(knownRow);
        setSelectedBundle(null);
      }
      const targetRow = knownRow ?? ({ repo, key } as GameRow);
      const nextUrl = buildUrlSearch(repo, '', targetRow);
      if (nextUrl !== `${window.location.pathname}${window.location.search}`) {
        window.history.pushState({ repo, game: key }, '', nextUrl);
      }
      window.scrollTo({ top: 0, behavior: 'smooth' });
      void loadSingleGameBundle(repo, key);
    },
    [loadSingleGameBundle]
  );

  const closeGame = useCallback(() => {
    setSelected(null);
    setSelectedBundle(null);
    setGameError(null);
    ensureCatalogLoaded();
    const nextUrl = buildUrlSearch(repoFilter, urlQuery, null);
    if (nextUrl !== `${window.location.pathname}${window.location.search}`) {
      window.history.pushState({}, '', nextUrl);
    }
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }, [repoFilter, urlQuery, ensureCatalogLoaded]);

  const repoScopedGames = useMemo(
    () => (repoFilter === 'all' ? allGames : allGames.filter((g) => g.repo === repoFilter)),
    [allGames, repoFilter]
  );

  const stats = useMemo(() => {
    return {
      total: repoScopedGames.length,
      withVisual: repoScopedGames.filter((g) => Boolean(g.stylesheet)).length,
      withUi: repoScopedGames.filter((g) => Boolean(g.user_interface)).length
    };
  }, [repoScopedGames]);

  const filteredAndSortedGames = useMemo(() => {
    const q = urlQuery.trim().toLowerCase();
    const filtered = repoScopedGames.filter((g) => {
      if (q) {
        const haystack = `${g.key} ${g.gameName ?? ''} ${g.curator ?? ''} ${g.repo} ${(g.roleNames ?? []).join(' ')}`.toLowerCase();
        if (!haystack.includes(q)) return false;
      }
      const n = g.numRoles ?? 0;
      if (roleFilter === '1' && n !== 1) return false;
      if (roleFilter === '2' && n !== 2) return false;
      if (roleFilter === '3+' && n < 3) return false;
      if (onlyVisual && !g.stylesheet) return false;
      if (onlyHumanUi && !g.user_interface) return false;
      return true;
    });

    const sorted = [...filtered];
    if (!sortState) {
      sorted.sort((a, b) => (a.rank ?? 999_999) - (b.rank ?? 999_999));
      return sorted;
    }
    const dir = sortState.direction === 'desc' ? -1 : 1;
    sorted.sort((a, b) => {
      if (sortState.key === 'name') {
        return dir * COLLATOR.compare(a.gameName ?? a.key, b.gameName ?? b.key);
      }
      if (sortState.key === 'roles') {
        const av = a.numRoles ?? null;
        const bv = b.numRoles ?? null;
        if (av === null && bv === null) return 0;
        if (av === null) return 1;
        if (bv === null) return -1;
        return dir * (av - bv) || (a.rank ?? 999_999) - (b.rank ?? 999_999);
      }
      if (sortState.key === 'matches') {
        const av = a.matches ?? null;
        const bv = b.matches ?? null;
        if (av === null && bv === null) return (a.rank ?? 999_999) - (b.rank ?? 999_999);
        if (av === null) return 1;
        if (bv === null) return -1;
        return dir * (av - bv) || (a.rank ?? 999_999) - (b.rank ?? 999_999);
      }
      return (a.rank ?? 999_999) - (b.rank ?? 999_999);
    });
    return sorted;
  }, [repoScopedGames, urlQuery, roleFilter, onlyVisual, onlyHumanUi, sortState]);

  const visibleGames = useMemo(
    () => filteredAndSortedGames.slice(0, visibleLimit),
    [filteredAndSortedGames, visibleLimit]
  );

  const hasVisiblePlayable = useMemo(
    () => visibleGames.some((g) => g.repo === 'base' && Boolean(g.user_interface)),
    [visibleGames]
  );

  const columns = useMemo<DataTableColumn<GameRow>[]>(
    () => [
      {
        key: 'name',
        header: 'Game',
        isRowHeader: true,
        sortValue: (r) => r.gameName ?? r.key,
        render: (r) => (
          <a
            className="repo-game-link"
            href={`/?repo=${encodeURIComponent(r.repo)}&game=${encodeURIComponent(r.key)}`}
            onMouseEnter={() => prefetchGameBundle(r.repo, r.key)}
            onFocus={() => prefetchGameBundle(r.repo, r.key)}
            onClick={(e) => {
              if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
                return;
              }
              e.preventDefault();
              openGame(r.repo, r.key, r);
            }}
          >
            {r.gameName ?? r.key}
          </a>
        )
      },
      {
        key: 'repo',
        header: 'Collection',
        render: (r) => <span className="repo-collection-pill">{r.repo}</span>
      },
      {
        key: 'roles',
        header: 'Roles',
        headerLabel: (
          <>
            <span className="repo-th-desktop">Roles</span>
            <span className="repo-th-mobile" aria-hidden="true">
              P
            </span>
          </>
        ),
        sortType: 'number',
        align: 'end',
        sortValue: (r) => r.numRoles ?? null,
        render: (r) =>
          r.numRoles != null ? (
            <span title={r.roleNames?.join(', ') || undefined}>{r.numRoles}P</span>
          ) : (
            <span className="repo-muted">—</span>
          )
      },
      {
        key: 'matches',
        header: 'Matches',
        sortType: 'number',
        defaultSortDirection: 'desc',
        align: 'end',
        sortValue: (r) => r.matches ?? null,
        render: (r) =>
          r.matches && r.matches > 0 ? (
            <span>{r.matches.toLocaleString()}</span>
          ) : (
            <span className="repo-muted">—</span>
          )
      },
      {
        key: 'links',
        header: 'Links',
        render: (r) => (
          <span className="repo-row-links">
            {r.stylesheet ? <span className="repo-feature-pill">Visual</span> : null}
            <a href={`/${r.repo}/games/${encodeURIComponent(r.key)}/`}>JSON</a>
            {r.rulesheet ? (
              <a href={`/${r.repo}/games/${encodeURIComponent(r.key)}/${r.rulesheet}`}>KIF</a>
            ) : null}
          </span>
        )
      },
      {
        key: 'play',
        header: 'Play',
        align: 'end',
        render: (r) =>
          r.repo === 'base' && r.user_interface ? (
            <a
              className="repo-play-btn"
              href={`${TILTYARD_ORIGIN}/#play&game=${encodeURIComponent(r.key)}&autostart=1`}
              aria-label={`Play ${r.gameName ?? r.key}`}
            >
              <span aria-hidden="true">▶</span> Play
            </a>
          ) : null
      }
    ],
    [openGame, prefetchGameBundle]
  );

  const catalogToolbarAndTable = (
    <>
      <div className="repo-toolbar" role="toolbar" aria-label="Filter game rulesets">
        <div className="repo-toolbar-group" role="group" aria-label="Collection">
          {(['all', 'base', 'dresden', 'stanford'] as RepoFilter[]).map((id) => (
            <button
              key={id}
              type="button"
              className="ggp-btn repo-chip"
              aria-pressed={repoFilter === id}
              onClick={() => setRepoFilter(id)}
            >
              {id === 'all' ? 'All' : id.charAt(0).toUpperCase() + id.slice(1)}
            </button>
          ))}
        </div>

        <span className="repo-toolbar-sep" aria-hidden="true" />

        <div className="repo-toolbar-group" role="group" aria-label="Player count">
          {([
            ['all', 'Any'],
            ['1', '1P'],
            ['2', '2P'],
            ['3+', '3+P']
          ] as const).map(([val, label]) => (
            <button
              key={val}
              type="button"
              className="ggp-btn repo-chip"
              aria-pressed={roleFilter === val}
              onClick={() => setRoleFilter(val)}
            >
              {label}
            </button>
          ))}
        </div>

        <span className="repo-toolbar-sep" aria-hidden="true" />

        <div className="repo-toolbar-group" role="group" aria-label="Features">
          <button
            type="button"
            className="ggp-btn repo-chip"
            aria-pressed={onlyHumanUi}
            onClick={() => setOnlyHumanUi((v) => !v)}
          >
            Playable
          </button>
          <button
            type="button"
            className="ggp-btn repo-chip"
            aria-pressed={onlyVisual}
            onClick={() => setOnlyVisual((v) => !v)}
          >
            Visual
          </button>
        </div>

        {urlQuery.trim() ? (
          <button
            type="button"
            className="ggp-btn repo-chip repo-active-query"
            onClick={() => setUrlQuery('')}
            aria-label={`Clear query filter ${urlQuery}`}
          >
            Filter: &ldquo;{urlQuery.trim()}&rdquo; ×
          </button>
        ) : null}
      </div>

      {catalogError ? (
        <AlertBanner tone="danger">Could not load game catalog: {catalogError}</AlertBanner>
      ) : null}

      {catalogLoading && !catalogLoaded ? (
        <AlertBanner tone="info">Loading game rulesets…</AlertBanner>
      ) : (
        <div
          className="repo-compact-table"
          data-has-playable={hasVisiblePlayable ? 'true' : 'false'}
        >
          <DataTable<GameRow>
            caption={`${repoLabel(repoFilter)} (${filteredAndSortedGames.length} rulesets)`}
            rows={visibleGames}
            rowKey={(r) => `${r.repo}:${r.key}`}
            sortState={sortState}
            onSortChange={(next) => setSortState(next)}
            emptyMessage="No game rulesets match your current filter."
            columns={columns}
          />
          {filteredAndSortedGames.length > visibleLimit ? (
            <div className="repo-pagination-bar">
              <span className="repo-muted">
                Showing {visibleGames.length} of {filteredAndSortedGames.length} rulesets
              </span>
              <div className="repo-toolbar-group">
                <button
                  type="button"
                  className="ggp-btn repo-chip"
                  onClick={() => setVisibleLimit((n) => n + PAGE_STEP)}
                >
                  Show {Math.min(PAGE_STEP, filteredAndSortedGames.length - visibleLimit)} more
                </button>
                <button
                  type="button"
                  className="ggp-btn repo-chip"
                  onClick={() => setVisibleLimit(filteredAndSortedGames.length)}
                >
                  Show all {filteredAndSortedGames.length}
                </button>
              </div>
            </div>
          ) : null}
        </div>
      )}
    </>
  );

  const bugReportFields = useCallback(() => {
    const game = selected
      ? `${selected.repo} / ${selected.key}`
      : repoFilter !== 'all'
        ? repoFilter
        : undefined;
    return { game };
  }, [selected, repoFilter]);

  return (
    <AppShell
      activeSection="games"
      bugReportRepo="ggp-org/ggp-repository"
      bugReportFields={bugReportFields}
    >
      {gameError ? (
        <AlertBanner tone="danger">
          {gameError}{' '}
          <button type="button" className="ggp-btn repo-chip" onClick={closeGame}>
            Browse all games
          </button>
        </AlertBanner>
      ) : null}

      {selected ? (
        <>
          <Suspense fallback={<AlertBanner tone="info">Loading game view…</AlertBanner>}>
            <GameDetailView
              game={selected}
              description={selectedBundle?.descriptionText ?? null}
              rulesheet={selectedBundle?.rulesheetText ?? null}
              xsl={selectedBundle?.stylesheetText ?? null}
              initialSimilar={selectedBundle?.similar ?? null}
              onBack={closeGame}
              onSelectGame={(repo, key) => openGame(repo, key)}
            />
          </Suspense>
          <details
            ref={browseDrawerRef}
            className="ggp-card game-browse-drawer"
            onToggle={(e) => {
              if ((e.currentTarget as HTMLDetailsElement).open) {
                ensureCatalogLoaded();
              }
            }}
          >
            <summary>
              Browse other game rulesets{catalogLoaded ? ` (${allGames.length})` : ''}
            </summary>
            <div className="game-browse-drawer-body">{catalogToolbarAndTable}</div>
          </details>
        </>
      ) : loadingGame ? (
        <AlertBanner tone="info">Loading game ruleset…</AlertBanner>
      ) : (
        <div className="repo-splash">
          <header className="repo-header-bar">
            <h1>Game Rulesets</h1>
            <p className="repo-inline-stats">
              {!catalogLoaded && catalogLoading
                ? 'Loading collections…'
                : `${stats.total.toLocaleString()} rulesets · ${stats.withVisual.toLocaleString()} visual · ${stats.withUi.toLocaleString()} playable`}
            </p>
          </header>
          {catalogToolbarAndTable}
        </div>
      )}
    </AppShell>
  );
}
