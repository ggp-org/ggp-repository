package org.ggp.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.datastore.Datastore;
import io.javalin.Javalin;
import io.javalin.http.Context;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.ggp.cloud.datastore.DatastoreClients;
import org.ggp.cloud.security.RateLimiter;
import org.ggp.cloud.web.SecurityHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Modern Java 21 Javalin 6 server for {@code games.ggp.org} (App Engine Standard Gen 2).
 * Serves both plain HTTP and HTTPS ({@code secure: optional}) for unmodified ggp-base compatibility.
 */
public final class RepositoryServer {
    private static final Logger LOG = LoggerFactory.getLogger(RepositoryServer.class);
    private static final String UI_CSP = String.join("; ",
        "default-src 'self'",
        "script-src 'self' https://apis.google.com",
        "style-src 'self' 'unsafe-inline'",
        "img-src 'self' https: data:",
        "connect-src 'self' https://www.ggp.org https://database.ggp.org https://games.ggp.org https://matches.ggp.org https://tiltyard.ggp.org https://ggp-apollo-hrd.firebaseapp.com https://apis.google.com https://identitytoolkit.googleapis.com https://securetoken.googleapis.com https://www.googleapis.com",
        "frame-src 'self' blob: https://*.firebaseapp.com https://accounts.google.com https://apis.google.com",
        "object-src 'none'",
        "base-uri 'none'",
        "frame-ancestors 'none'"
    );
    private static final String SANDBOX_CSP = String.join("; ",
        "default-src 'none'",
        "img-src https: data:",
        "style-src 'unsafe-inline'",
        "script-src 'self' https://games.ggp.org 'unsafe-eval'",
        "frame-ancestors 'self'"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VALID_REPOS = Set.of("base", "dresden", "stanford");
    private static final String DEFAULT_STATS_URL = "https://database.ggp.org/statistics/all/overall";

    private final RepositoryConfig config;
    private final RepositoryConfig.RepoRootHandle repoRootHandle;
    private final BaseGameStore baseStore;
    private final DatastoreGameStore dresdenStore;
    private final DatastoreGameStore stanfordStore;
    private final GameSimilarityIndex similarityIndex;
    private final GameCatalogService catalogService;
    private final RateLimiter rateLimiter;
    private final Javalin app;

    public RepositoryServer(RepositoryConfig config, Datastore datastore) {
        this.config = config;
        try {
            this.repoRootHandle = RepositoryConfig.openRepoRoot(config.repoRootDir());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Failed to open repository root " + config.repoRootDir(), e);
        }
        this.baseStore = new BaseGameStore(this.repoRootHandle.rootPath(), config.repoBaseUrl());
        this.dresdenStore = new DatastoreGameStore(datastore, "CachedDresdenGame");
        this.stanfordStore = new DatastoreGameStore(datastore, "CachedStanfordGame");
        this.similarityIndex = new GameSimilarityIndex(baseStore, dresdenStore, stanfordStore);
        String statsUrl = datastore != null ? DEFAULT_STATS_URL : "";
        this.catalogService = new GameCatalogService(baseStore, dresdenStore, stanfordStore, similarityIndex, statsUrl);
        if (datastore != null) {
            this.dresdenStore.warmAsync();
            this.stanfordStore.warmAsync();
        }
        this.similarityIndex.warmAsync();
        this.catalogService.warmAsync();
        this.rateLimiter = new RateLimiter(2400, Duration.ofMinutes(1));
        this.app = createApp();
    }

    private Javalin createApp() {
        Javalin javalin = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            cfg.http.maxRequestSize = 64 * 1024L;
        });

        javalin.options("/*", ctx -> {
            applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
            ctx.status(204);
        });

        javalin.get("/health", ctx -> {
            applyHeaders(ctx, SecurityHeaders.apiDefaults());
            ctx.contentType("application/json; charset=utf-8");
            ctx.result("{\"status\":\"ok\",\"service\":\"ggp-repository\"}");
        });

        javalin.get("/robots.txt", ctx -> {
            applyHeaders(ctx, SecurityHeaders.apiDefaults());
            Optional<BaseGameStore.ResourceResponse> robots = baseStore.readRobotsTxt();
            if (robots.isPresent()) {
                ctx.contentType(robots.get().contentType());
                ctx.result(robots.get().bytes());
            } else {
                ctx.status(404);
            }
        });

        // Static UI routes
        javalin.get("/", this::serveUiIndex);
        javalin.get("/index.html", this::serveUiIndex);
        javalin.get("/base", this::serveUiIndex);
        javalin.get("/base/", this::serveUiIndex);
        javalin.get("/dresden", this::serveUiIndex);
        javalin.get("/dresden/", this::serveUiIndex);
        javalin.get("/stanford", this::serveUiIndex);
        javalin.get("/stanford/", this::serveUiIndex);
        javalin.get("/assets/*", this::serveUiAsset);
        javalin.get("/favicon.ico", this::serveUiAsset);
        javalin.get("/favicon.png", this::serveUiAsset);
        javalin.get("/ggp-sandbox.html", this::serveSandboxHtml);
        javalin.get("/ggp-sandbox.js", this::serveUiAsset);

        // Repository APIs (public read-only, rate limited, valid CORS, zero /cache/flush)
        javalin.get("/api/catalog", this::handleCatalog);
        javalin.get("/api/game/{repo}/{gameKey}", this::handleGameBundle);
        javalin.get("/api/similar/{repo}/{gameKey}", this::handleSimilarGames);
        javalin.get("/base/games", ctx -> handleRepoRequest(ctx, "base"));
        javalin.get("/base/games/*", ctx -> handleRepoRequest(ctx, "base"));
        javalin.get("/base/resources/*", ctx -> handleRepoRequest(ctx, "base"));
        javalin.get("/dresden/games", ctx -> handleRepoRequest(ctx, "dresden"));
        javalin.get("/dresden/games/*", ctx -> handleRepoRequest(ctx, "dresden"));
        javalin.get("/stanford/games", ctx -> handleRepoRequest(ctx, "stanford"));
        javalin.get("/stanford/games/*", ctx -> handleRepoRequest(ctx, "stanford"));

        javalin.error(404, ctx -> {
            String path = ctx.path();
            String accept = ctx.header("Accept") == null ? "" : ctx.header("Accept").toLowerCase(Locale.ROOT);
            boolean isDataPath = path.startsWith("/api/")
                || path.startsWith("/base/")
                || path.startsWith("/dresden/")
                || path.startsWith("/stanford/")
                || path.startsWith("/assets/");
            if (!isDataPath && accept.contains("text/html")) {
                applyHeaders(ctx, SecurityHeaders.htmlDefaults(UI_CSP));
                ctx.contentType("text/html; charset=utf-8");
                String encodedPageUrl = URLEncoder.encode(ctx.fullUrl(), StandardCharsets.UTF_8);
                String bugReportHref = "https://github.com/ggp-org/ggp-repository/issues/new?template=bug_report.yml&amp;page_url="
                    + encodedPageUrl.replace("&", "&amp;").replace("\"", "&quot;");
                ctx.result("""
                    <!doctype html>
                    <html lang="en" data-theme="dark">
                    <head>
                      <meta charset="utf-8" />
                      <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                      <meta name="theme-color" content="#0c0d10" />
                      <link rel="icon" type="image/png" href="/favicon.png" />
                      <title>Page Not Found — GGP.org</title>
                      <style>
                        body{margin:0;min-height:100dvh;display:grid;place-items:center;background:#0c0d10;color:#f4f4f6;font-family:ui-sans-serif,system-ui,sans-serif;padding:1.5rem;text-align:center}
                        main{max-width:34rem;background:#141519;border:1px solid #2d3039;border-radius:12px;padding:2rem}
                        h1{margin:0 0 .5rem;font-size:1.75rem}
                        p{color:#9ca0ab;margin:0 0 1.25rem}
                        nav{display:flex;flex-wrap:wrap;justify-content:center;gap:.65rem}
                        a{color:#60a5fa;text-decoration:none;border:1px solid #2d3039;border-radius:6px;padding:.45rem .85rem;font-weight:600}
                        a:hover{background:#1d1f24}
                      </style>
                    </head>
                    <body>
                      <main>
                        <h1>Page Not Found</h1>
                        <p>No game ruleset or page exists at this URL.</p>
                        <nav aria-label="GGP.org links">
                          <a href="https://games.ggp.org/">Game Rulesets</a>
                          <a href="https://www.ggp.org/">Home</a>
                          <a href="https://www.ggp.org/view/tiltyard/matches/">Matches</a>
                          <a href="https://tiltyard.ggp.org/">Tiltyard</a>
                          <a href="%s" target="_blank" rel="noopener noreferrer">File a bug</a>
                        </nav>
                      </main>
                    </body>
                    </html>
                    """.formatted(bugReportHref));
            }
        });

        javalin.exception(Exception.class, (e, ctx) -> {
            LOG.error("Unhandled error on {}", ctx.path(), e);
            applyHeaders(ctx, SecurityHeaders.apiDefaults());
            ctx.status(500).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Internal server error\"}");
        });

        return javalin;
    }

    private void handleCatalog(Context ctx) {
        applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        if (!checkRateLimit(ctx)) {
            return;
        }
        ctx.header("Cache-Control", "public, max-age=60, s-maxage=60, stale-while-revalidate=300");
        ctx.contentType("application/json; charset=utf-8");
        ctx.result(catalogService.getCatalogJson());
    }

    private void handleGameBundle(Context ctx) throws IOException {
        applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        if (!checkRateLimit(ctx)) {
            return;
        }
        String repo = ctx.pathParam("repo").toLowerCase(Locale.ROOT);
        String gameKey = ctx.pathParam("gameKey");
        if (!VALID_REPOS.contains(repo) || gameKey.isBlank()) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid repository or game key\"}");
            return;
        }
        int similarLimit = 6;
        String limitParam = ctx.queryParam("similarLimit");
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                similarLimit = Math.max(1, Math.min(12, Integer.parseInt(limitParam.trim())));
            } catch (NumberFormatException ignored) {
                similarLimit = 6;
            }
        }
        Optional<byte[]> bundle = catalogService.getGameBundleJson(repo, gameKey, similarLimit);
        if (bundle.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Game not found\"}");
            return;
        }
        ctx.header("Cache-Control", "public, max-age=60, s-maxage=60, stale-while-revalidate=300");
        ctx.contentType("application/json; charset=utf-8");
        ctx.result(bundle.get());
    }

    private void handleSimilarGames(Context ctx) throws IOException {
        applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        if (!checkRateLimit(ctx)) {
            return;
        }
        String repo = ctx.pathParam("repo").toLowerCase(Locale.ROOT);
        String gameKey = ctx.pathParam("gameKey");
        if (!VALID_REPOS.contains(repo) || gameKey.isBlank()) {
            ctx.status(400).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Invalid repository or game key\"}");
            return;
        }
        int limit = 6;
        String limitParam = ctx.queryParam("limit");
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                limit = Math.max(1, Math.min(12, Integer.parseInt(limitParam.trim())));
            } catch (NumberFormatException ignored) {
                limit = 6;
            }
        }
        Optional<List<GameSimilarityIndex.SimilarGame>> similar = similarityIndex.findSimilar(repo, gameKey, limit);
        if (similar.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Game not found\"}");
            return;
        }
        ctx.header("Cache-Control", "public, max-age=60, s-maxage=60, stale-while-revalidate=300");
        ctx.contentType("application/json; charset=utf-8");
        ctx.result(MAPPER.writeValueAsBytes(Map.of("similar", similar.get())));
    }

    private void handleRepoRequest(Context ctx, String repo) throws IOException {
        applyHeaders(ctx, SecurityHeaders.publicCorsHeaders());
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        if (!checkRateLimit(ctx)) {
            return;
        }
        String prefix = "/" + repo;
        String path = ctx.path();
        if (!path.startsWith(prefix)) {
            ctx.status(404).result("Not found");
            return;
        }
        String subPath = path.substring(prefix.length());
        String requestScheme = resolveRequestScheme(ctx);
        Optional<BaseGameStore.ResourceResponse> response = switch (repo) {
            case "base" -> baseStore.get(subPath, requestScheme);
            case "dresden" -> dresdenStore.get(subPath);
            case "stanford" -> stanfordStore.get(subPath);
            default -> Optional.empty();
        };
        if (response.isEmpty()) {
            ctx.status(404).contentType("application/json; charset=utf-8").result("{\"error\":\"Not found\"}");
            return;
        }
        boolean isImmutableGdl = subPath.toLowerCase(Locale.ROOT).endsWith(".kif");
        ctx.header(
            "Cache-Control",
            isImmutableGdl
                ? "public, max-age=600, s-maxage=600, stale-while-revalidate=3600"
                : "public, max-age=60, s-maxage=60, stale-while-revalidate=300"
        );
        ctx.contentType(response.get().contentType());
        ctx.result(response.get().bytes());
    }

    private static String resolveRequestScheme(Context ctx) {
        String forwarded = ctx.header("X-Forwarded-Proto");
        if (forwarded != null && !forwarded.isBlank()) {
            String first = forwarded.split(",")[0].trim().toLowerCase(Locale.ROOT);
            if (first.equals("http") || first.equals("https")) {
                return first;
            }
        }
        String scheme = ctx.scheme();
        if (scheme != null) {
            String lower = scheme.trim().toLowerCase(Locale.ROOT);
            if (lower.equals("http") || lower.equals("https")) {
                return lower;
            }
        }
        return "https";
    }

    private void serveUiIndex(Context ctx) throws IOException {
        applyHeaders(ctx, SecurityHeaders.htmlDefaults(UI_CSP));
        Path index = config.uiDistDir().resolve("index.html").normalize();
        if (!index.startsWith(config.uiDistDir()) || !Files.isRegularFile(index)) {
            ctx.status(404).contentType("text/plain; charset=utf-8").result("UI build not found");
            return;
        }
        ctx.header("Cache-Control", "no-cache");
        ctx.contentType("text/html; charset=utf-8");
        ctx.result(Files.readAllBytes(index));
    }

    private void serveSandboxHtml(Context ctx) throws IOException {
        applyHeaders(ctx, SecurityHeaders.htmlDefaults(SANDBOX_CSP));
        ctx.header("X-Frame-Options", "SAMEORIGIN");
        ctx.header("Cross-Origin-Resource-Policy", "cross-origin");
        Path file = config.uiDistDir().resolve("ggp-sandbox.html").normalize();
        if (!file.startsWith(config.uiDistDir()) || !Files.isRegularFile(file)) {
            ctx.status(404).result("Not found");
            return;
        }
        ctx.header("Cache-Control", "no-cache");
        ctx.contentType("text/html; charset=utf-8");
        ctx.result(Files.readAllBytes(file));
    }

    private void serveUiAsset(Context ctx) throws IOException {
        String rel = ctx.path().substring(1); // strip leading "/"
        if (rel.contains("..") || rel.contains("\\") || rel.contains("\0")) {
            ctx.status(400).result("Bad request");
            return;
        }
        Path target = config.uiDistDir().resolve(rel).normalize();
        if (!target.startsWith(config.uiDistDir()) || !Files.isRegularFile(target)) {
            ctx.status(404).result("Not found");
            return;
        }
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header(
            "Cache-Control",
            rel.startsWith("assets/")
                ? "public, max-age=31536000, immutable"
                : rel.equals("ggp-sandbox.js")
                    ? "no-cache"
                    : "public, max-age=86400"
        );
        ctx.contentType(BaseGameStore.contentTypeFor(target.getFileName().toString().toLowerCase()));
        ctx.result(Files.readAllBytes(target));
    }

    private boolean checkRateLimit(Context ctx) {
        String clientIp = RateLimiter.extractClientIp(ctx.header("X-Forwarded-For"), ctx.ip(), 1);
        RateLimiter.Decision decision = rateLimiter.check(clientIp);
        if (!decision.allowed()) {
            ctx.header("Retry-After", String.valueOf(decision.retryAfterSeconds()));
            ctx.status(429).contentType("application/json; charset=utf-8")
                .result("{\"error\":\"Rate limit exceeded\"}");
            return false;
        }
        return true;
    }

    private static void applyHeaders(Context ctx, Map<String, String> headers) {
        headers.forEach(ctx::header);
    }

    public Javalin start(int port) {
        return app.start(port);
    }

    public void stop() {
        app.stop();
        try {
            repoRootHandle.close();
        } catch (IOException e) {
            LOG.warn("Failed closing repository root handle: {}", e.getMessage());
        }
    }

    public static void main(String[] args) {
        RepositoryConfig config = RepositoryConfig.fromEnv();
        Datastore datastore = null;
        try {
            datastore = DatastoreClients.createDefault();
        } catch (Exception e) {
            LOG.warn("Starting without Cloud Datastore client: {}", e.getMessage());
        }
        RepositoryServer server = new RepositoryServer(config, datastore);
        LOG.info("Starting ggp-repository on port {} (root={}, ui={}, baseUrl={})",
            config.port(), config.repoRootDir(), config.uiDistDir(), config.repoBaseUrl());
        server.start(config.port());
    }
}
