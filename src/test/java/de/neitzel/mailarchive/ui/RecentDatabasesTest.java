package de.neitzel.mailarchive.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecentDatabasesTest {
    @TempDir Path temp;

    @Test void remembersSuccessfulOpensAcrossSessionsAndDeduplicatesAliases() throws IOException {
        var config = temp.resolve("settings/config.json");
        var history = new RecentDatabases(config);
        assertTrue(history.paths().isEmpty());
        for (int i = 0; i < 12; i++) history.remember(Files.createFile(temp.resolve(i + ".sqlite")));
        var alias = Files.createSymbolicLink(temp.resolve("alias"), temp.resolve("3.sqlite"));
        history.remember(alias);
        var reopened = new RecentDatabases(config).paths();
        assertEquals(10, reopened.size());
        assertEquals(temp.resolve("3.sqlite").toRealPath(), reopened.getFirst());
        assertEquals(temp.resolve("11.sqlite").toRealPath(), reopened.get(1));
        Files.delete(alias.toRealPath());
        assertFalse(Files.isRegularFile(new RecentDatabases(config).paths().getFirst()));
    }

    @Test void leavesInvalidSettingsIntact() throws IOException {
        var config = Files.writeString(temp.resolve("config.json"), "{broken");
        var history = new RecentDatabases(config);
        var db = Files.createFile(temp.resolve("archive.sqlite"));
        assertThrows(IOException.class, () -> history.remember(db));
        assertEquals("{broken", Files.readString(config));
    }
}
