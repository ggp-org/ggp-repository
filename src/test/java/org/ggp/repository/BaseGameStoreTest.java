package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BaseGameStoreTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path ROOT = Path.of("war/root").toAbsolutePath().normalize();

    @Test
    void servesTicTacToeMetadataWithComputedRoles() throws Exception {
        BaseGameStore store = new BaseGameStore(ROOT, "https://games.ggp.org/base");
        Optional<BaseGameStore.ResourceResponse> resp = store.get("/games/ticTacToe/");
        assertTrue(resp.isPresent());
        JsonNode json = MAPPER.readTree(resp.get().bytes());
        assertEquals(2, json.get("numRoles").asInt());
        assertEquals("xplayer", json.get("roleNames").get(0).asText());
        assertEquals("oplayer", json.get("roleNames").get(1).asText());
    }

    @Test
    void rewritesXslRootEntityToHttps() throws Exception {
        BaseGameStore store = new BaseGameStore(ROOT, "https://games.ggp.org/base");
        Optional<BaseGameStore.ResourceResponse> resp = store.get("/games/amazons/amazons.xsl");
        assertTrue(resp.isPresent());
        String xsl = new String(resp.get().bytes(), StandardCharsets.UTF_8);
        assertTrue(xsl.startsWith("<!DOCTYPE stylesheet [<!ENTITY ROOT \"https://games.ggp.org/base\">]>"));
        assertFalse(xsl.contains("http://games.ggp.org"));
    }

    @Test
    void servesBinaryPngWithExactByteLength() throws Exception {
        BaseGameStore store = new BaseGameStore(ROOT, "https://games.ggp.org/base");
        Path file = ROOT.resolve("resources/images/chess/White_Queen.png");
        long expectedSize = Files.size(file);
        Optional<BaseGameStore.ResourceResponse> resp = store.get("/resources/images/chess/White_Queen.png");
        assertTrue(resp.isPresent());
        assertEquals("image/png", resp.get().contentType());
        assertEquals(expectedSize, resp.get().bytes().length);
    }

    @Test
    void blocksPathTraversalAndDisabledGames() throws Exception {
        BaseGameStore store = new BaseGameStore(ROOT, "https://games.ggp.org/base");
        assertTrue(store.get("/resources/../../WEB-INF/web.xml").isEmpty());
        assertTrue(store.get("/../disabled_games/").isEmpty());
        assertTrue(store.get("/disabled_games/").isEmpty());
    }

    @Test
    void expandsBoardInterfaceMacroInJs() throws Exception {
        BaseGameStore store = new BaseGameStore(ROOT, "https://games.ggp.org/base");
        Optional<BaseGameStore.ResourceResponse> resp = store.get("/games/ticTacToe/ticTacToe.js");
        assertTrue(resp.isPresent());
        String js = new String(resp.get().bytes(), StandardCharsets.UTF_8);
        assertFalse(js.contains("[BOARD_INTERFACE_JS]"));
    }

    @Test
    void servesFromWarRootZipFileSystem(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        Path zipPath = tempDir.resolve("war-root.zip");
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zipPath))) {
            java.util.function.BiConsumer<String, Path> addFile = (entryName, source) -> {
                try {
                    out.putNextEntry(new java.util.zip.ZipEntry(entryName));
                    Files.copy(source, out);
                    out.closeEntry();
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            };
            addFile.accept("robots.txt", ROOT.resolve("robots.txt"));
            addFile.accept("resources/scripts/BoardInterface.js", ROOT.resolve("resources/scripts/BoardInterface.js"));
            addFile.accept("games/ticTacToe/METADATA", ROOT.resolve("games/ticTacToe/METADATA"));
            addFile.accept("games/ticTacToe/ticTacToe.kif", ROOT.resolve("games/ticTacToe/ticTacToe.kif"));
            addFile.accept("games/ticTacToe/ticTacToe.js", ROOT.resolve("games/ticTacToe/ticTacToe.js"));
            addFile.accept("games/amazons/METADATA", ROOT.resolve("games/amazons/METADATA"));
            addFile.accept("games/amazons/amazons.xsl", ROOT.resolve("games/amazons/amazons.xsl"));
            Path v1Meta = ROOT.resolve("games/ticTacToe/v1/METADATA");
            if (Files.isRegularFile(v1Meta)) {
                addFile.accept("games/ticTacToe/v1/METADATA", v1Meta);
            } else {
                addFile.accept("games/ticTacToe/v1/METADATA", ROOT.resolve("games/ticTacToe/METADATA"));
            }
        }

        try (RepositoryConfig.RepoRootHandle handle = RepositoryConfig.openRepoRoot(zipPath)) {
            BaseGameStore store = new BaseGameStore(handle.rootPath(), "https://games.ggp.org/base");

            Optional<BaseGameStore.ResourceResponse> listResp = store.get("/games/");
            assertTrue(listResp.isPresent());
            JsonNode keys = MAPPER.readTree(listResp.get().bytes());
            assertEquals("amazons", keys.get(0).asText());
            assertEquals("ticTacToe", keys.get(1).asText());

            Optional<BaseGameStore.ResourceResponse> allMetaResp = store.get("/games/metadata");
            assertTrue(allMetaResp.isPresent());
            JsonNode allMeta = MAPPER.readTree(allMetaResp.get().bytes());
            assertEquals(2, allMeta.get("ticTacToe").get("numRoles").asInt());

            Optional<BaseGameStore.ResourceResponse> v0Meta = store.get("/games/ticTacToe/v0/METADATA");
            assertTrue(v0Meta.isPresent());
            assertEquals(0, MAPPER.readTree(v0Meta.get().bytes()).get("version").asInt());

            Optional<BaseGameStore.ResourceResponse> v1Resp = store.get("/games/ticTacToe/v1/METADATA");
            assertTrue(v1Resp.isPresent());
            assertEquals(1, MAPPER.readTree(v1Resp.get().bytes()).get("version").asInt());

            Optional<BaseGameStore.ResourceResponse> xslResp = store.get("/games/amazons/amazons.xsl");
            assertTrue(xslResp.isPresent());
            String xsl = new String(xslResp.get().bytes(), StandardCharsets.UTF_8);
            assertTrue(xsl.startsWith("<!DOCTYPE stylesheet [<!ENTITY ROOT \"https://games.ggp.org/base\">]>"));

            Optional<BaseGameStore.ResourceResponse> jsResp = store.get("/games/ticTacToe/ticTacToe.js");
            assertTrue(jsResp.isPresent());
            assertFalse(new String(jsResp.get().bytes(), StandardCharsets.UTF_8).contains("[BOARD_INTERFACE_JS]"));

            assertTrue(store.readRobotsTxt().isPresent());
            assertTrue(store.get("/resources/../../WEB-INF/web.xml").isEmpty());
            assertTrue(store.get("/../disabled_games/").isEmpty());
            assertTrue(store.get("/disabled_games/").isEmpty());
        }
    }
}
