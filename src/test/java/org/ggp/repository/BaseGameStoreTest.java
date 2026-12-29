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
}
