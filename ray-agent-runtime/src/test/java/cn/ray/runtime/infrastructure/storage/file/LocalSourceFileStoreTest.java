package cn.ray.runtime.infrastructure.storage.file;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalSourceFileStoreTest {
    @TempDir Path root;

    @Test void aNewStoreInstanceCanReadThePersistedFile() throws Exception {
        String key = new LocalSourceFileStore(root.toString()).save(new ByteArrayInputStream("原文件".getBytes()));
        try (InputStream input = new LocalSourceFileStore(root.toString()).open(key)) {
            assertEquals("原文件", new String(input.readAllBytes()));
        }
    }

    @Test void failedWritesDoNotLeavePartialFiles() throws Exception {
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException { throw new IOException("interrupted upload"); }
        };
        assertThrows(UncheckedIOException.class, () -> new LocalSourceFileStore(root.toString()).save(broken));
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
    }

    @Test void clientPathsCannotEscapeTheStorageRoot() {
        assertThrows(IllegalArgumentException.class,
                () -> new LocalSourceFileStore(root.toString()).open("../outside.txt"));
    }

    @Test void deleteRemovesPersistedFileSafely() {
        LocalSourceFileStore store = new LocalSourceFileStore(root.toString());
        String key = store.save(new ByteArrayInputStream("旧版本文件".getBytes()));
        store.delete(key);
        assertThrows(UncheckedIOException.class, () -> store.open(key));
    }
}
