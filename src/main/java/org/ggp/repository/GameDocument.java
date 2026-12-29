package org.ggp.repository;

import java.util.List;

/**
 * Lightweight immutable snapshot of a game's metadata, rulesheet, and description
 * used to build the in-memory similarity index.
 */
public record GameDocument(
    String repo,
    String key,
    String gameName,
    int version,
    int numRoles,
    List<String> roleNames,
    boolean hasStylesheet,
    boolean hasHumanUi,
    String rulesheet,
    String description
) {}
