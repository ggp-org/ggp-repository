package org.ggp.repository;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public record RepositoryConfig(
    int port,
    Path repoRootDir,
    Path uiDistDir,
    String repoBaseUrl,
    boolean enableScrapers
) {
    public record RepoRootHandle(Path rootPath, Closeable closeable) implements Closeable {
        @Override
        public void close() throws IOException {
            if (closeable != null) {
                closeable.close();
            }
        }
    }

    public static RepositoryConfig fromEnv() {
        int port = parseInt(System.getenv("PORT"), 8080);
        String explicitRoot = System.getenv("GGP_REPO_ROOT_DIR");
        Path repoRoot;
        if (explicitRoot != null && !explicitRoot.isBlank()) {
            repoRoot = Path.of(explicitRoot.trim()).toAbsolutePath().normalize();
        } else {
            Path defaultDir = Path.of("war/root").toAbsolutePath().normalize();
            Path defaultZip = Path.of("war-root.zip").toAbsolutePath().normalize();
            repoRoot = !Files.isDirectory(defaultDir) && Files.isRegularFile(defaultZip)
                ? defaultZip
                : defaultDir;
        }
        Path uiDist = Path.of(envOrDefault("GGP_UI_DIST_DIR", "ui/dist")).toAbsolutePath().normalize();
        String baseUrl = envOrDefault("GGP_REPO_BASE_URL", "https://games.ggp.org/base").replaceAll("/+$", "");
        boolean scrapers = Boolean.parseBoolean(envOrDefault("GGP_ENABLE_SCRAPERS", "false"));
        return new RepositoryConfig(port, repoRoot, uiDist, baseUrl, scrapers);
    }

    public static RepoRootHandle openRepoRoot(Path repoRoot) throws IOException {
        if (Files.isRegularFile(repoRoot) && repoRoot.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            FileSystem fs = FileSystems.newFileSystem(repoRoot);
            return new RepoRootHandle(fs.getPath("/"), fs);
        }
        return new RepoRootHandle(repoRoot, null);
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
