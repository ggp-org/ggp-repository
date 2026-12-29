package org.ggp.repository;

import java.nio.file.Path;

public record RepositoryConfig(
    int port,
    Path repoRootDir,
    Path uiDistDir,
    String repoBaseUrl,
    boolean enableScrapers
) {
    public static RepositoryConfig fromEnv() {
        int port = parseInt(System.getenv("PORT"), 8080);
        Path repoRoot = Path.of(envOrDefault("GGP_REPO_ROOT_DIR", "war/root")).toAbsolutePath().normalize();
        Path uiDist = Path.of(envOrDefault("GGP_UI_DIST_DIR", "ui/dist")).toAbsolutePath().normalize();
        String baseUrl = envOrDefault("GGP_REPO_BASE_URL", "https://games.ggp.org/base").replaceAll("/+$", "");
        boolean scrapers = Boolean.parseBoolean(envOrDefault("GGP_ENABLE_SCRAPERS", "false"));
        return new RepositoryConfig(port, repoRoot, uiDist, baseUrl, scrapers);
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
