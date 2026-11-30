package de.neitzel.mailarchive.archive;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises archive index behavior using isolated fixtures. */
class ArchiveIndexTest {

    /** Creates the ArchiveIndexTest fixture. */
    ArchiveIndexTest() {}

    /** Temporary directory allocated by JUnit for this test invocation. */
    @TempDir
    Path temporary;

    /**
     * Verifies that the archive index opens go layout and searches across subfolders with stable paging.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void opensGoLayoutAndSearchesAcrossSubfoldersWithStablePaging() throws Exception {
        Path account = Files.createDirectory(temporary.resolve("account"));
        Files.writeString(account.resolve("config.yml"), "schema_version: 1\n");
        Path archive = Files.createDirectory(account.resolve("eml"));
        Path root = message(archive, "root.eml", "Rechnung", "Anna", "April Zahlung");
        message(archive, "INBOX/second.EML", "Angebot", "Karl", "April Zahlung");
        message(archive, "INBOX/Rechnungen/third.eml", "Rechnung", "Anna", "Mai Zahlung");
        message(archive, "INBOX-privat/fourth.eml", "Rechnung", "Anna", "Juni Zahlung");
        message(account, "html/other.eml", "Falscher Ordner", "Anna", "April Zahlung");
        byte[] original = Files.readAllBytes(root);

        ArchiveFolder folder = ArchiveFolder.open(account);
        assertEquals(archive.toRealPath(), folder.root());
        var index = ArchiveIndex.open(folder, temporary.resolve("cache"), new MessageReader());
        var scan = index.scan(false, ignored -> {});
        assertEquals(4, scan.messages());
        assertEquals(List.of("INBOX", "INBOX-privat", "INBOX/Rechnungen"), scan.folders());
        assertEquals(0, scan.unreadable());

        var criteria = new ArchiveIndex.Criteria("INBOX", "sender:anna AND subject:rech*", true);
        var scoped = index.search(criteria, List.of(), 0, 50);
        assertEquals(1, scoped.total());
        assertEquals("INBOX/Rechnungen/third.eml", scoped.hits().getFirst().path());
        assertTrue(scoped.hits().getFirst().snippet().contains("Rechnung")
                || scoped.hits().getFirst().snippet().contains("Anna"));
        assertEquals(2, find(index, "April Zahlung").total());
        assertEquals(4, find(index, "cc-suche").total());
        assertThrows(IllegalArgumentException.class, () -> index.search(
                new ArchiveIndex.Criteria("", "subject:(", true), List.of(), 0, 50));

        var order = List.of(new ArchiveIndex.Order(ArchiveIndex.SortField.SUBJECT, true));
        var all = new ArchiveIndex.Criteria("", "", false);
        var firstPage = index.search(all, order, 0, 2);
        var secondPage = index.search(all, order, 2, 2);
        assertEquals(4, firstPage.total());
        assertEquals(List.of("INBOX/second.EML", "INBOX-privat/fourth.eml", "INBOX/Rechnungen/third.eml",
                        "root.eml"),
                java.util.stream.Stream.concat(firstPage.hits().stream(), secondPage.hits().stream())
                        .map(ArchiveIndex.Hit::path).toList());
        assertArrayEquals(original, Files.readAllBytes(root));
        assertFalse(Files.exists(archive.resolve("database.search.db")));
    }

    /**
     * Verifies that the archive index rescans new changed removed files and rebuilds same stamp changes.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void rescansNewChangedRemovedFilesAndRebuildsSameStampChanges() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("eml"));
        Path changed = message(root, "changed.eml", "Same", "Anna", "first");
        Path removed = message(root, "removed.eml", "Other", "Bob", "removed");
        var index = ArchiveIndex.open(ArchiveFolder.open(root), temporary.resolve("cache"), new MessageReader());
        index.scan(false, ignored -> {});
        assertEquals(1, find(index, "first").total());
        assertEquals(1, find(index, "removed").total());

        Files.delete(removed);
        message(root, "changed.eml", "Same", "Anna", "second");
        Files.setLastModifiedTime(changed, FileTime.from(Instant.parse("2026-12-01T15:00:00Z")));
        message(root, "new.eml", "New", "Fred", "added");
        index.scan(false, ignored -> {});
        assertEquals(0, find(index, "first").total());
        assertEquals(0, find(index, "removed").total());
        assertEquals(1, find(index, "second").total());
        assertEquals(1, find(index, "added").total());

        FileTime savedTime = Files.getLastModifiedTime(changed);
        message(root, "changed.eml", "Same", "Anna", "thirdy");
        Files.setLastModifiedTime(changed, savedTime);
        assertEquals(savedTime, Files.getLastModifiedTime(changed));
        index.scan(false, ignored -> {});
        assertEquals(1, find(index, "second").total());
        index.scan(true, ignored -> {});
        assertEquals(1, find(index, "thirdy").total());
        assertEquals(0, find(index, "second").total());
        assertEquals(1, find(ArchiveIndex.open(index.getArchive(), temporary.resolve("cache"), new MessageReader()),
                "thirdy").total());
    }

    /**
     * Verifies that cancelled scan keeps previous index and does not follow links.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void cancelledScanKeepsPreviousIndexAndDoesNotFollowLinks() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("eml"));
        message(root, "baseline.eml", "Existing", "Anna", "before");
        var archive = ArchiveFolder.open(root);
        var index = ArchiveIndex.open(archive, temporary.resolve("cache"), new MessageReader());
        index.scan(false, ignored -> {});

        Path outside = message(temporary, "outside.eml", "Private", "Anna", "secret");
        Files.createSymbolicLink(root.resolve("alias.eml"), outside);
        message(root, "new.eml", "New", "Anna", "after");
        assertThrows(InterruptedIOException.class,
                () -> index.scan(false, ignored -> Thread.currentThread().interrupt()));
        Thread.interrupted();
        assertEquals(1, find(index, "before").total());
        assertEquals(0, find(index, "after").total());

        assertEquals(2, index.scan(false, ignored -> {}).messages());
        assertEquals(0, find(index, "secret").total());
        assertThrows(java.io.IOException.class, () -> archive.message("alias.eml"));
        assertThrows(java.io.IOException.class, () -> archive.message("../outside.eml"));
        assertThrows(java.io.IOException.class, () -> archive.checkExportTarget(root.resolve("new.eml")));
    }

    /**
     * Verifies that the archive index migrates existing index and preserves IMAP bindings on rebuild.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void migratesExistingIndexAndPreservesImapBindingsOnRebuild() throws Exception {
        var archive = ArchiveFolder.open(Files.createDirectory(temporary.resolve("eml")));
        Path cache = temporary.resolve("indexes");
        var original = ArchiveIndex.open(archive, cache, new MessageReader());
        message(archive.root(), "existing.eml", "Original", "Anna", "vorhanden");
        original.scan(false, ignored -> {});
        try (var connection = original.connect(true); var sql = connection.createStatement()) {
            new ImapArchive(archive, connection, "test", "test");
            sql.executeUpdate("INSERT INTO imap_binding VALUES ('test','INBOX',1,2,'existing.eml',42,'stamp')");
            sql.executeUpdate("DROP TABLE folder");
        }
        var migrated = ArchiveIndex.open(archive, cache, new MessageReader());
        assertTrue(migrated.catalogFolders().isEmpty());
        assertEquals(1, find(migrated, "vorhanden").total());
        Files.createDirectories(archive.root().resolve("Leer/Unterordner"));
        migrated.scan(true, ignored -> {});
        assertEquals(List.of("Leer", "Leer/Unterordner"), migrated.catalogFolders().orElseThrow());
        try (var connection = migrated.connect(false); var sql = connection.createStatement();
             var result = sql.executeQuery("SELECT path FROM imap_binding WHERE uid=2")) {
            assertTrue(result.next());
            assertEquals("existing.eml", result.getString(1));
        }
    }

    /**
     * Verifies that the archive index publishes folders and search together and recognizes completed empty archive.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void publishesFoldersAndSearchTogetherAndRecognizesCompletedEmptyArchive() throws Exception {
        var root = Files.createDirectory(temporary.resolve("eml"));
        var archive = ArchiveFolder.open(root);
        var cache = temporary.resolve("indexes");
        var index = ArchiveIndex.open(archive, cache, new MessageReader());
        index.scan(false, ignored -> {});
        var reopened = ArchiveIndex.open(archive, cache, new MessageReader());
        assertEquals(List.of(), reopened.catalogFolders().orElseThrow());
        message(root, "Alt/mail.eml", "Original", "Anna", "Suchwort");
        index.scan(false, ignored -> {});
        Files.move(root.resolve("Alt"), root.resolve("Neu"));
        assertThrows(InterruptedIOException.class, () -> index.scan(false, ignored -> {
            assertDoesNotThrow(() -> {
                assertEquals(List.of("Alt"), reopened.catalogFolders().orElseThrow());
                assertEquals("Alt/mail.eml", find(reopened, "Suchwort").hits().getFirst().path());
            });
            Thread.currentThread().interrupt();
        }));
        Thread.interrupted();
        assertEquals(List.of("Alt"), reopened.catalogFolders().orElseThrow());
        index.scan(false, ignored -> {});
        assertEquals(List.of("Neu"), reopened.catalogFolders().orElseThrow());
        assertEquals("Neu/mail.eml", find(reopened, "Suchwort").hits().getFirst().path());
    }

    /**
     * Searches the fixture index and returns its matching message rows.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param input source text, stream or form data to consume
     * @return matching messages with their total count
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    private static ArchiveIndex.Results find(ArchiveIndex index, String input) throws Exception {
        return index.search(new ArchiveIndex.Criteria("", input, false), List.of(), 0, 50);
    }

    /**
     * Prepares the message used to exercise archive index fixture.
     *
     * @param root directory that bounds the archive or fixture filesystem operation
     * @param path location of the file or archive entry
     * @param subject subject extracted from the message headers
     * @param sender sender extracted from the archived message
     * @param text text to parse, index or display
     * @return prepared fixture message used to check indexing behavior
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    private static Path message(Path root, String path, String subject, String sender, String text) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, """
                From: %s <%s@example.test>
                To: Bob <bob@example.test>
                Cc: cc-suche@example.test
                Subject: %s
                Date: Thu, 19 Nov 2026 12:00:00 +0100
                Content-Type: text/plain; charset=UTF-8

                %s
                """.formatted(sender, sender, subject, text));
    }
}
