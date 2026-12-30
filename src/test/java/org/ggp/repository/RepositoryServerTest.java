package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RepositoryServerTest {
    private static RepositoryServer server;
    private static String baseUrl;
    private static HttpClient client;

    @BeforeAll
    static void startServer() {
        RepositoryConfig cfg = new RepositoryConfig(
            0,
            Path.of("war/root").toAbsolutePath().normalize(),
            Path.of("ui/dist").toAbsolutePath().normalize(),
            "https://games.ggp.org/base",
            false
        );
        server = new RepositoryServer(cfg, null);
        Javalin app = server.start(0);
        baseUrl = "http://127.0.0.1:" + app.port();
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void exposesHealthAndValidCorsHeaders() throws Exception {
        HttpResponse<String> health = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("ok"));

        HttpResponse<String> game = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, game.statusCode());
        String contentType = game.headers().firstValue("Content-Type").orElse("").toLowerCase().replace(" ", "");
        assertEquals("application/json;charset=utf-8", contentType);
        assertEquals("86400", game.headers().firstValue("Access-Control-Max-Age").orElse(""));
        assertNull(game.headers().firstValue("Access-Control-Allow-Age").orElse(null));
        assertTrue(game.body().contains("xplayer"));
    }

    @Test
    void removesUnauthenticatedCacheFlushEndpoint() throws Exception {
        HttpResponse<String> flush = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/cache/flush")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, flush.statusCode());
    }

    @Test
    void returnsEmptyArrayForUnconfiguredDatastoreRepos() throws Exception {
        HttpResponse<String> dresden = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/dresden/games/")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, dresden.statusCode());
        assertEquals("[]", dresden.body());
    }

    @Test
    void uiCspAllowsMatchesOrigin() throws Exception {
        HttpResponse<String> index = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        String csp = index.headers().firstValue("Content-Security-Policy").orElse("");
        assertTrue(csp.contains("https://matches.ggp.org"), "Expected matches.ggp.org in UI CSP: " + csp);
        assertTrue(
            csp.contains("script-src 'self' https://apis.google.com"),
            "Expected apis.google.com in script-src: " + csp
        );
        assertTrue(
            csp.contains("https://ggp-apollo-hrd.firebaseapp.com"),
            "Expected Firebase Auth domain in connect-src: " + csp
        );
    }

    @Test
    void similarGamesEndpointReturnsMatchesAnd404ForUnknown() throws Exception {
        HttpResponse<String> ok = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/similar/base/ticTacToeLarge?limit=6")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, ok.statusCode());
        assertEquals("*", ok.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(ok.body().contains("\"similar\""));
        assertTrue(ok.body().contains("\"reasons\""));

        HttpResponse<String> missing = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/similar/base/nonexistentGameXYZ")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, missing.statusCode());
    }

    @Test
    void catalogAndGameBundleEndpointsWork() throws Exception {
        HttpResponse<String> catalog = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/catalog")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, catalog.statusCode());
        assertEquals("*", catalog.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(catalog.body().contains("\"games\""));
        assertTrue(catalog.body().contains("\"withUi\""));

        HttpResponse<String> bundle = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/game/base/ticTacToeLarge")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, bundle.statusCode());
        assertTrue(bundle.body().contains("\"meta\""));
        assertTrue(bundle.body().contains("\"rulesheetText\""));
        assertTrue(bundle.body().contains("\"stylesheetText\""));
        assertTrue(bundle.body().contains("\"similar\""));

        HttpResponse<String> missingBundle = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/game/base/nonexistentGameXYZ")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, missingBundle.statusCode());
    }

    @Test
    void htmlNotFoundIncludesBugReportLink() throws Exception {
        HttpResponse<String> resp = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/does-not-exist-page?foo=bar"))
                .header("Accept", "text/html")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, resp.statusCode());
        assertTrue(resp.body().contains("File a bug"));
        assertTrue(resp.body().contains("https://github.com/ggp-org/ggp-repository/issues/new?template=bug_report.yml&amp;page_url="));
        assertTrue(resp.body().contains("does-not-exist-page"));
    }

    @Test
    void cacheControlMatchesAssetMutability() throws Exception {
        HttpResponse<String> kif = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/hex/v0/hex.kif")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, kif.statusCode());
        String kifCache = kif.headers().firstValue("Cache-Control").orElse("");
        assertTrue(kifCache.contains("max-age=600"), "Expected max-age=600 for .kif: " + kifCache);
        assertTrue(kifCache.contains("stale-while-revalidate=3600"), "Expected stale-while-revalidate=3600 for .kif: " + kifCache);

        HttpResponse<String> xsl = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/hex/v0/hex.xsl")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, xsl.statusCode());
        String xslCache = xsl.headers().firstValue("Cache-Control").orElse("");
        assertTrue(xslCache.contains("max-age=60,"), "Expected max-age=60 for .xsl: " + xslCache);
        assertTrue(xslCache.contains("stale-while-revalidate=300"), "Expected stale-while-revalidate=300 for .xsl: " + xslCache);

        HttpResponse<String> sandboxJs = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/ggp-sandbox.js")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, sandboxJs.statusCode());
        assertEquals("no-cache", sandboxJs.headers().firstValue("Cache-Control").orElse(""));
        assertEquals("noindex, nofollow", sandboxJs.headers().firstValue("X-Robots-Tag").orElse(""));
    }

    @Test
    void seoEndpointsAndPerGameMetadataWork() throws Exception {
        HttpResponse<String> robots = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/robots.txt")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, robots.statusCode());
        assertTrue(robots.body().contains("Disallow: /api/"));
        assertTrue(robots.body().contains("Sitemap: https://games.ggp.org/sitemap.xml"));

        HttpResponse<String> sitemap = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/sitemap.xml")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, sitemap.statusCode());
        assertTrue(sitemap.body().contains("<urlset"));
        assertTrue(sitemap.body().contains("https://games.ggp.org/?repo=base&amp;game=hex"));

        HttpResponse<String> hexPage = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/?repo=base&game=hex")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, hexPage.statusCode());
        assertTrue(hexPage.body().contains("<title>Hex — GGP.org Game Rulesets</title>"));
        assertTrue(hexPage.body().contains("https://games.ggp.org/?repo=base&amp;game=hex"));
        assertTrue(hexPage.body().contains("\"@type\":\"Dataset\""));
        assertTrue(hexPage.body().contains("https://www.ggp.org/images/og-card.jpg"));

        HttpResponse<String> catalog = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/api/catalog")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals("noindex, nofollow", catalog.headers().firstValue("X-Robots-Tag").orElse(""));

        HttpResponse<String> kif = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/hex/v0/hex.kif")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals("noindex, nofollow", kif.headers().firstValue("X-Robots-Tag").orElse(""));
    }
}
