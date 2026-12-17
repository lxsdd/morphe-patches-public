/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** One private cache directory per Cast worker, never shared across generations. */
final class CastMediaCache implements AutoCloseable {
    private final Path directory;

    private CastMediaCache(Path directory) {
        this.directory = directory;
    }

    static CastMediaCache create(File root) throws IOException {
        Path parent = Files.createDirectories(root.toPath());
        return new CastMediaCache(Files.createTempDirectory(parent, "session-"));
    }

    File folder() {
        return directory.toFile();
    }

    @Override
    public void close() throws IOException {
        if (!Files.exists(directory)) return;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) Files.deleteIfExists(path);
        }
        Files.deleteIfExists(directory);
    }
}
