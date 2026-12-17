/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class CastMediaCacheTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void oldWorkerCleanupDoesNotRemoveReplacementOrLegacyFiles() throws Exception {
        File root = temp.newFolder();
        File legacy = new File(root, "legacy.mp4");
        Files.write(legacy.toPath(), new byte[]{9});
        CastMediaCache old = CastMediaCache.create(root);
        CastMediaCache replacement = CastMediaCache.create(root);
        File oldFile = new File(old.folder(), "video.mp4");
        File newFile = new File(replacement.folder(), "video.mp4");
        Files.write(oldFile.toPath(), new byte[]{1});
        Files.write(newFile.toPath(), new byte[]{2});
        assertNotEquals(old.folder(), replacement.folder());
        old.close();
        old.close();
        assertFalse(old.folder().exists());
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(newFile.toPath()));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(legacy.toPath()));
        replacement.close();
        assertFalse(replacement.folder().exists());
        assertTrue(legacy.isFile());
    }

    @Test public void partialDownloadIsRemovedOnWorkerFailure() throws Exception {
        File root = temp.newFolder();
        File folder;
        try (CastMediaCache cache = CastMediaCache.create(root)) {
            folder = cache.folder();
            Files.write(new File(folder,"partial.video").toPath(),new byte[]{1,2});
        }
        assertFalse(folder.exists());
    }
}
