package org.ggp.repository;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.statemachine.Role;

/**
 * Enriches game METADATA JSON objects with computed {@code roleNames} and {@code numRoles}
 * derived from the game's GDL rulesheet using unmodified ggp-base.
 */
public final class MetadataCompleter {
    private MetadataCompleter() {}

    public static void completeFromRulesheet(ObjectNode metadata, String rulesheet) {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(rulesheet));
        List<Role> roles = Role.computeRoles(game.getRules());
        ArrayNode roleNames = metadata.putArray("roleNames");
        for (Role role : roles) {
            roleNames.add(role.getName().getValue());
        }
        metadata.put("numRoles", roles.size());
    }
}
