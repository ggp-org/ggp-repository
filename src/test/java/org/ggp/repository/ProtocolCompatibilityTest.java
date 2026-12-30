package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.game.RemoteGameRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Contract & replay tests verifying backwards compatibility of the games.ggp.org read API
 * with unmodified ggp-base clients and enforcing read-only immutability of published GDL.
 */
class ProtocolCompatibilityTest {
    private static RepositoryServer server;
    private static int port;
    private static String baseUrl;
    private static Path repoRoot;
    private static HttpClient client;

    @BeforeAll
    static void startServer() {
        repoRoot = Path.of("war/root").toAbsolutePath().normalize();
        RepositoryConfig cfg = new RepositoryConfig(
            0,
            repoRoot,
            Path.of("ui/dist").toAbsolutePath().normalize(),
            "https://games.ggp.org/base",
            false
        );
        server = new RepositoryServer(cfg, null);
        Javalin app = server.start(0);
        port = app.port();
        baseUrl = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void unmodifiedGgpBaseRemoteGameRepositoryLoadsCatalogAndGamesOverPlainHttp() throws Exception {
        RemoteGameRepository repo = new RemoteGameRepository("http://127.0.0.1:" + port + "/base");

        Set<String> keys = repo.getGameKeys();
        assertTrue(keys.contains("ticTacToe"), "Catalog must include ticTacToe");
        assertTrue(keys.contains("chess_200"), "Catalog must include versioned game chess_200");
        assertTrue(keys.contains("connectFour"), "Catalog must include connectFour");
        assertTrue(keys.size() >= 250, "Expected full base repository catalog, got " + keys.size());

        Game ttt = repo.getGame("ticTacToe");
        assertNotNull(ttt, "ggp-base RemoteGameRepository must load ticTacToe");
        assertEquals("Tic-Tac-Toe", ttt.getName());
        assertNotNull(ttt.getRules());
        assertTrue(ttt.getRules().size() > 10);
        assertNotNull(ttt.getStylesheet());
        assertTrue(ttt.getStylesheet().contains("<!ENTITY ROOT \"http://games.ggp.org/base\">"),
            "Plain HTTP request from older ggp-base must get http:// &ROOT; entity");
        assertNotNull(ttt.getDescription());
        assertFalseOrNonEmpty(ttt.getDescription());

        // Single-game URL load (as invoked by ggp-base Match(json, null, null))
        Game v0Chess = RemoteGameRepository.loadSingleGame(baseUrl + "/base/games/chess_200/v0/");
        Game v1Chess = RemoteGameRepository.loadSingleGame(baseUrl + "/base/games/chess_200/v1/");
        assertNotNull(v0Chess);
        assertNotNull(v1Chess);
        assertNotEquals(
            v0Chess.getRulesheet(),
            v1Chess.getRulesheet(),
            "Published v0 and v1 GDL versions must remain distinct and independently addressable"
        );
    }

    @Test
    void servesPublishedKifRulesheetsVerbatimAndExposesZeroMutatingRoutes() throws Exception {
        byte[] diskV0 = Files.readAllBytes(repoRoot.resolve("games/ticTacToe/ticTacToe.kif"));
        HttpResponse<byte[]> servedV0 = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/v0/ticTacToe.kif")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray()
        );
        assertEquals(200, servedV0.statusCode());
        assertArrayEquals(diskV0, servedV0.body(), "Published .kif bytes must be served verbatim");
        assertNull(
            servedV0.headers().firstValue("Strict-Transport-Security").orElse(null),
            "Must never emit HSTS on games.ggp.org"
        );

        byte[] diskChessV0 = Files.readAllBytes(repoRoot.resolve("games/chess_200/chess_200.kif"));
        byte[] diskChessV1 = Files.readAllBytes(repoRoot.resolve("games/chess_200/v1/chess_200.kif"));
        assertArrayEquals(
            diskChessV0,
            client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/chess_200/v0/chess_200.kif")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            ).body()
        );
        assertArrayEquals(
            diskChessV1,
            client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/chess_200/v1/chess_200.kif")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            ).body()
        );

        // Runtime immutability guard: mutating HTTP methods must never succeed.
        for (String method : new String[] { "POST", "PUT", "PATCH", "DELETE" }) {
            HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/v0/ticTacToe.kif"))
                    .method(method, HttpRequest.BodyPublishers.ofString("(role hacked)"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertTrue(
                resp.statusCode() == 404 || resp.statusCode() == 405,
                "Expected 404/405 for " + method + ", got " + resp.statusCode()
            );
        }
    }

    @Test
    void matchesRequestSchemeInStylesheetRootAndSupportsNoTrailingSlashAndColdSyncBurst() throws Exception {
        // Plain HTTP -> http://games.ggp.org/base
        HttpResponse<String> httpXsl = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/v0/ticTacToe.xsl")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, httpXsl.statusCode());
        assertTrue(httpXsl.body().contains("<!ENTITY ROOT \"http://games.ggp.org/base\">"));

        // HTTPS via proxy -> https://games.ggp.org/base
        HttpResponse<String> httpsXsl = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/v0/ticTacToe.xsl"))
                .header("X-Forwarded-Proto", "https")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, httpsXsl.statusCode());
        assertTrue(httpsXsl.body().contains("<!ENTITY ROOT \"https://games.ggp.org/base\">"));

        // No-trailing-slash /base/games works alongside /base/games/
        HttpResponse<String> noSlash = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/base/games")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, noSlash.statusCode());
        assertTrue(noSlash.body().contains("\"ticTacToe\""));

        // Simulate a cold ggp-base CloudGameRepository burst (>360 requests from a single IP)
        for (int i = 0; i < 400; i++) {
            HttpResponse<String> burst = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/base/games/ticTacToe/v0/")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, burst.statusCode(), "Cold sync burst throttled at request " + i);
        }
    }

    private static void assertFalseOrNonEmpty(String s) {
        assertTrue(!s.isBlank(), "Expected non-blank game description");
    }
}
