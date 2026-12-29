package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GameSimilarityIndexTest {
    private static GameSimilarityIndex index;

    @BeforeAll
    static void setUp() {
        BaseGameStore baseStore = new BaseGameStore(
            Path.of("war/root").toAbsolutePath().normalize(),
            "https://games.ggp.org/base"
        );
        index = new GameSimilarityIndex(baseStore, null, null);
    }

    @Test
    void recommendsDiverseTwoPlayerGamesForTicTacToeLarge() {
        Optional<List<GameSimilarityIndex.SimilarGame>> opt = index.findSimilar("base", "ticTacToeLarge", 6);
        assertTrue(opt.isPresent());
        List<GameSimilarityIndex.SimilarGame> similar = opt.get();
        assertEquals(6, similar.size());

        Set<String> keys = new HashSet<>();
        int tttVariants = 0;
        for (GameSimilarityIndex.SimilarGame game : similar) {
            assertTrue(keys.add(game.repo() + ":" + game.key()), "Duplicate recommendation: " + game.key());
            assertEquals(2, game.numRoles(), "Expected 2-player game, got " + game.key() + " (" + game.numRoles() + "P)");
            assertTrue(game.score() > 0 && game.score() <= 100);
            assertFalse(game.reasons().isEmpty(), "Expected reasons for " + game.key());
            if (game.key().toLowerCase().contains("tictactoe")) {
                tttVariants++;
            }
        }
        assertTrue(tttVariants <= 1, "Expected at most 1 Tic-Tac-Toe variant, got " + tttVariants);
    }

    @Test
    void recommendsDiverseMatchesForChess() {
        Optional<List<GameSimilarityIndex.SimilarGame>> opt = index.findSimilar("base", "chess", 6);
        assertTrue(opt.isPresent());
        List<GameSimilarityIndex.SimilarGame> similar = opt.get();
        assertEquals(6, similar.size());
        Set<String> keys = new HashSet<>();
        for (GameSimilarityIndex.SimilarGame game : similar) {
            assertTrue(keys.add(game.key()));
            assertFalse(game.key().equalsIgnoreCase("chess"));
            assertTrue(game.score() > 0 && game.score() <= 100);
        }
    }

    @Test
    void recommendsOnePlayerPuzzlesForEightPuzzle() {
        Optional<List<GameSimilarityIndex.SimilarGame>> opt = index.findSimilar("base", "eightPuzzle", 6);
        assertTrue(opt.isPresent());
        List<GameSimilarityIndex.SimilarGame> similar = opt.get();
        assertEquals(6, similar.size());
        for (GameSimilarityIndex.SimilarGame game : similar) {
            assertEquals(1, game.numRoles(), "Expected 1-player game, got " + game.key());
        }
    }

    @Test
    void returnsEmptyForUnknownGame() {
        assertTrue(index.findSimilar("base", "nonexistentGameXYZ", 6).isEmpty());
    }
}
