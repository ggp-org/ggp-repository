package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GameCatalogServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static GameCatalogService service;

    @BeforeAll
    static void setUp() {
        BaseGameStore baseStore = new BaseGameStore(
            Path.of("war/root").toAbsolutePath().normalize(),
            "https://games.ggp.org/base"
        );
        GameSimilarityIndex simIndex = new GameSimilarityIndex(baseStore, null, null);
        service = new GameCatalogService(baseStore, null, null, simIndex, "");
    }

    @Test
    void buildsRankedCatalogWithDeClumpedFamilies() throws Exception {
        byte[] bytes = service.getCatalogJson();
        JsonNode root = MAPPER.readTree(bytes);
        assertEquals(314, root.path("total").asInt());
        assertTrue(root.path("withVisual").asInt() > 100);
        assertTrue(root.path("withUi").asInt() > 50);

        JsonNode games = root.path("games");
        assertEquals(314, games.size());

        // Top games should have Human UI + Board Visual when stats are absent
        for (int i = 0; i < 10; i++) {
            JsonNode g = games.get(i);
            assertFalse(g.path("user_interface").asText("").isBlank(), "Expected playable UI in top 10: " + g.path("key").asText());
            assertFalse(g.path("stylesheet").asText("").isBlank(), "Expected stylesheet in top 10: " + g.path("key").asText());
        }

        // Family de-clumping should prevent many variants of the same family dominating the top 15
        Set<String> seenFamilies = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            JsonNode g = games.get(i);
            String fam = GameSimilarityIndex.computeFamilyStem(g.path("key").asText(), g.path("gameName").asText());
            seenFamilies.add(fam);
        }
        assertTrue(seenFamilies.size() >= 8, "Expected diverse families in top 12, got " + seenFamilies.size());
    }

    @Test
    void buildsSingleRequestGameBundleWithAssetsAndSimilarGames() throws Exception {
        Optional<byte[]> opt = service.getGameBundleJson("base", "ticTacToeLarge", 6);
        assertTrue(opt.isPresent());
        JsonNode bundle = MAPPER.readTree(opt.get());
        assertEquals("base", bundle.path("repo").asText());
        assertEquals("ticTacToeLarge", bundle.path("key").asText());
        assertEquals(2, bundle.path("meta").path("numRoles").asInt());
        assertFalse(bundle.path("rulesheetText").asText("").isBlank());
        assertFalse(bundle.path("stylesheetText").asText("").isBlank());
        assertEquals(6, bundle.path("similar").size());
        assertTrue(service.getGameBundleJson("base", "nonexistentGameXYZ", 6).isEmpty());
    }
}
