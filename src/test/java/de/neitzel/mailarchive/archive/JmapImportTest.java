package de.neitzel.mailarchive.archive;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Exercises JMAP import behavior using isolated fixtures. */
class JmapImportTest {

    /** Creates the JmapImportTest fixture. */
    JmapImportTest() {}

    /** Temporary directory allocated by JUnit for this test invocation. */
    @TempDir Path temp;
    /** Raw mail used by JMAP import fixture. */
    static final byte[] RAW_MAIL =
            "Subject: Rechnung\r\n\r\nSuchwort\r\n"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /**
     * Builds the synchronization profile used by the JMAP fixture.
     *
     * @param days retention interval in days
     * @param folders folder names or records in the current scope
     * @return the synchronization profile used by the JMAP fixture
     */
    static ArchiveDatabase.Profile profile(int days, List<String> folders) {
        return new ArchiveDatabase.Profile(
                "JMAP",
                "https://fixture.test/session",
                "me",
                "personal",
                0,
                "Bearer",
                folders,
                days);
    }

    /** Isolated test setup for exercising JMAP import fixture. */
    private static class Fixture extends JmapClient {
        /** Mailbox inventory keyed by server identifier. */
        List<String> boxes = List.of("a", "b");
        /** Whether destroyed applies to the current JMAP import fixture. */
        boolean destroyed;
        /** Whether reject applies to the current JMAP import fixture. */
        boolean reject;
        /** Whether lost state applies to the current JMAP import fixture. */
        boolean lostState;
        /** Message date used for ordering or retention. */
        String date = "2000-01-01T00:00:00Z";
        /** Number of raw payloads requested from the fixture. */
        int downloads;
        /** Number of destroy requests observed by the simulated JMAP server. */
        int destroys;
        /** State captured for subsequent processing. */
        String state = "s1";

        /** Initializes the fixture for JMAP import fixture. */
        Fixture() {
            super(profile(0, List.of()), "secret");
            personal = writable = true;
        }

        /** {@inheritDoc} */
        @Override
        String discover(ArchiveDatabase.Profile p) {
            return "personal";
        }

        /** {@inheritDoc} */
        @Override
        InputStream blob(String blob) {
            downloads++;
            return new ByteArrayInputStream(RAW_MAIL);
        }

        /** {@inheritDoc} */
        @Override
        JsonObject call(String method, Map<String, ?> args) throws IOException {
            Object result =
                    switch (method) {
                        case "Email/query" ->
                                Map.of(
                                        "queryState",
                                        "q",
                                        "position",
                                        0,
                                        "ids",
                                        destroyed ? List.of() : List.of("m"));
                        case "Mailbox/get" ->
                                Map.of("state", "b", "list", List.of(box("a", "A"), box("b", "B")));
                        case "Email/get" ->
                                Map.of(
                                        "state",
                                        state,
                                        "list",
                                        destroyed || ((List<?>) args.get("ids")).isEmpty()
                                                ? List.of()
                                                : List.of(email()));
                        case "Email/changes", "Mailbox/changes" -> {
                            if (lostState
                                    && method.startsWith("Email")
                                    && !"s2".equals(args.get("sinceState"))) {
                                lostState = false;
                                throw new MethodError("cannotCalculateChanges");
                            }
                            boolean mail = method.startsWith("Email");
                            yield Map.of(
                                    "oldState",
                                    args.get("sinceState"),
                                    "newState",
                                    mail ? state : "b",
                                    "hasMoreChanges",
                                    false,
                                    "created",
                                    List.of(),
                                    "updated",
                                    mail && !destroyed ? List.of("m") : List.of(),
                                    "destroyed",
                                    mail && destroyed ? List.of("m") : List.of());
                        }
                        case "Email/set" -> {
                            assertEquals(state, args.get("ifInState"));
                            assertEquals(List.of("m"), args.get("destroy"));
                            destroys++;
                            if (reject) throw new MethodError("stateMismatch");
                            destroyed = true;
                            yield Map.of("destroyed", List.of("m"));
                        }
                        default -> throw new AssertionError(method);
                    };
            return JSON.toJsonTree(result).getAsJsonObject();
        }

        /**
         * Creates a JMAP Email object with the requested mailbox memberships.
         *
         * @return a JMAP Email object with the requested mailbox memberships
         */
        private Map<String, Object> email() {
            var ids = new HashMap<String, Boolean>();
            boxes.forEach(b -> ids.put(b, true));
            return Map.of(
                    "id",
                    "m",
                    "blobId",
                    "blob",
                    "mailboxIds",
                    ids,
                    "size",
                    RAW_MAIL.length,
                    "receivedAt",
                    date);
        }

        /**
         * Creates a JMAP Mailbox object for the simulated hierarchy.
         *
         * @param id identifier used to look up the corresponding record
         * @param name name used to register, select or present the item
         * @return a JMAP Mailbox object for the simulated hierarchy
         */
        private JsonObject box(String id, String name) {
            var result =
                    JSON.toJsonTree(
                                    Map.of(
                                            "id",
                                            id,
                                            "name",
                                            name,
                                            "myRights",
                                            Map.of("mayRemoveItems", true, "mayReadItems", true)))
                            .getAsJsonObject();
            result.add("parentId", JsonNull.INSTANCE);
            return result;
        }
    }

    /**
     * Verifies that mirrors memberships and protects retention until verified.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void mirrorsMembershipsAndProtectsRetentionUntilVerified() throws Exception {
        var database = ArchiveDatabase.open(temp.resolve("archive.sqlite"), true);
        var account = database.register("Mail", Files.createDirectory(temp.resolve("eml")));
        var index = database.index(account, new MessageReader());
        var sync = new JmapImport();
        var source = database.configure(account.id(), profile(0, List.of()));
        var search = new ArchiveIndex.Criteria("", "Suchwort", false);
        try (var client = new Fixture()) {
            var first = sync.run(index, source, client, p -> {});
            assertEquals(1, first.downloaded());
            assertEquals(2, index.search(search, List.of(), 0, 10).total());
            assertEquals(0, sync.run(index, source, client, p -> {}).downloaded());
            assertEquals(1, client.downloads);
            client.boxes = List.of("b");
            client.state = "s2";
            client.lostState = true;
            sync.run(index, source, client, p -> {});
            var hits = index.search(search, List.of(), 0, 10);
            assertEquals(1, hits.total());
            assertTrue(hits.hits().getFirst().path().startsWith("B/"));
            Path path = index.getArchive().message(hits.hits().getFirst().path());
            var saved = Files.getLastModifiedTime(path);
            var tampered = RAW_MAIL.clone();
            tampered[3]++;
            Files.write(path, tampered);
            Files.setLastModifiedTime(path, saved);
            source = database.configure(account.id(), profile(7, List.of()));
            assertEquals(0, sync.run(index, source, client, p -> {}).deleted());
            assertEquals(0, client.destroys);
            Files.write(path, RAW_MAIL);
            Files.setLastModifiedTime(path, saved);
            client.date = Instant.now().toString();
            assertEquals(0, sync.run(index, source, client, p -> {}).deleted());
            client.date = "2000-01-01T00:00:00Z";
            client.reject = true;
            var active = source;
            assertThrows(
                    JmapClient.MethodError.class, () -> sync.run(index, active, client, p -> {}));
            assertTrue(
                    index.search(search, List.of(), 0, 10)
                            .hits()
                            .getFirst()
                            .status()
                            .startsWith("Lokal und"));
            client.reject = false;
            assertEquals(1, sync.run(index, source, client, p -> {}).deleted());
            assertTrue(
                    index.search(search, List.of(), 0, 10)
                            .hits()
                            .getFirst()
                            .status()
                            .startsWith("Nur lokal"));
            assertArrayEquals(RAW_MAIL, Files.readAllBytes(path));
        }
    }

    /**
     * Verifies that respects partial scope and retains all local files after external delete.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void respectsPartialScopeAndRetainsAllLocalFilesAfterExternalDelete() throws Exception {
        var database = ArchiveDatabase.open(temp.resolve("archive.sqlite"), true);
        var account = database.register("Mail", Files.createDirectory(temp.resolve("eml")));
        var index = database.index(account, new MessageReader());
        var sync = new JmapImport();
        var source = database.configure(account.id(), profile(0, List.of()));
        try (var client = new Fixture()) {
            sync.run(index, source, client, p -> {});
            source = database.configure(account.id(), profile(7, List.of("A")));
            sync.run(index, source, client, p -> {});
            assertFalse(client.destroyed);
            client.destroyed = true;
            source = database.configure(account.id(), profile(7, List.of()));
            sync.run(index, source, client, p -> {});
            var hits =
                    index.search(
                            new ArchiveIndex.Criteria("", "Suchwort", false), List.of(), 0, 10);
            assertEquals(2, hits.total());
            assertTrue(hits.hits().stream().allMatch(h -> h.status().startsWith("Nur lokal")));
        }
    }

    /**
     * Verifies that retention starts at the exact received at cutoff.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void retentionStartsAtTheExactReceivedAtCutoff() throws Exception {
        var db = ArchiveDatabase.open(temp.resolve("retention.sqlite"), true);
        var account = db.register("Mail", Files.createDirectory(temp.resolve("eml")));
        var target = db.index(account, new MessageReader());
        var source = db.configure(account.id(), profile(30, List.of()));
        var now = Instant.parse("2026-11-20T08:00:00Z");
        var cutoff = now.minus(java.time.Duration.ofDays(30));
        var sync = new JmapImport(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
        try (var client = new Fixture()) {
            client.date = cutoff.plusSeconds(1).toString();
            sync.run(target, source, client, p -> {});
            assertEquals(0, sync.run(target, source, client, p -> {}).deleted());
            client.date = cutoff.toString();
            assertEquals(1, sync.run(target, source, client, p -> {}).deleted());
        }
    }

    /**
     * Verifies that the JMAP import reopens backup at new root and retains identity and server status.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void reopensBackupAtNewRootAndRetainsIdentityAndServerStatus() throws Exception {
        var database = ArchiveDatabase.open(temp.resolve("original.sqlite"), true);
        var root = Files.createDirectory(temp.resolve("EML"));
        var account = database.register("Archiv", root);
        var index = database.index(account, new MessageReader());
        var source = database.configure(account.id(), profile(0, List.of()));
        try (var client = new Fixture()) {
            new JmapImport().run(index, source, client, p -> {});
            var copied =
                    ArchiveDatabase.open(
                            Files.copy(database.file(), temp.resolve("backup.sqlite")), false);
            var relocated = Files.move(root, temp.resolve("Archivkopie"));
            var current = copied.locate(account.id(), account.name(), relocated);
            assertEquals(source, copied.active(current.id()));
            var restored = copied.index(current, new MessageReader());
            restored.scan(false, n -> {});
            var hit =
                    restored.search(
                                    new ArchiveIndex.Criteria("A", "Suchwort", false),
                                    List.of(),
                                    0,
                                    5)
                            .hits()
                            .getFirst();
            assertEquals("JMAP", hit.origin());
            assertTrue(hit.status().startsWith("Lokal und"));
            assertArrayEquals(
                    RAW_MAIL, Files.readAllBytes(restored.getArchive().message(hit.path())));
            assertEquals(0, new JmapImport().run(restored, source, client, p -> {}).downloaded());
        }
    }

    /**
     * Verifies that resumes after lost delete response and processes all changes pages.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void resumesAfterLostDeleteResponseAndProcessesAllChangesPages() throws Exception {
        var database = ArchiveDatabase.open(temp.resolve("local.sqlite"), true);
        var account = database.register("Archiv", Files.createDirectory(temp.resolve("root")));
        var index = database.index(account, new MessageReader());
        var source = database.configure(account.id(), profile(7, List.of()));
        try (var client =
                new Fixture() {
                    boolean more;

                    @Override
                    JsonObject call(String method, Map<String, ?> args) throws IOException {
                        if (method.equals("Email/set")) {
                            super.call(method, args);
                            throw new IOException("Verbindung nach Löschung unterbrochen");
                        }
                        if (destroyed && method.equals("Email/changes") && !more) {
                            more = true;
                            return JSON.toJsonTree(
                                            Map.of(
                                                    "oldState",
                                                    args.get("sinceState"),
                                                    "newState",
                                                    "middle",
                                                    "created",
                                                    List.of(),
                                                    "updated",
                                                    List.of(),
                                                    "destroyed",
                                                    List.of(),
                                                    "hasMoreChanges",
                                                    true))
                                    .getAsJsonObject();
                        }
                        return super.call(method, args);
                    }
                }) {
            var sync = new JmapImport();
            sync.run(index, source, client, p -> {});
            assertThrows(IOException.class, () -> sync.run(index, source, client, p -> {}));
            assertTrue(client.destroyed);
            sync.run(index, source, client, p -> {});
            assertEquals(1, client.destroys);
            assertTrue(client.more);
            var hits =
                    index.search(new ArchiveIndex.Criteria("", "Suchwort", false), List.of(), 0, 5);
            assertEquals(2, hits.total());
            assertTrue(hits.hits().stream().allMatch(h -> h.status().startsWith("Nur lokal")));
        }
    }

    /**
     * Verifies that isolates equal paths and scans across accounts.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void isolatesEqualPathsAndScansAcrossAccounts() throws Exception {
        var database = ArchiveDatabase.open(temp.resolve("archive.sqlite"), true);
        for (String name : List.of("Privat", "Arbeit")) {
            var root = Files.createDirectory(temp.resolve(name));
            Files.write(root.resolve("gleich.eml"), RAW_MAIL);
            var account = database.register(name, root);
            database.index(account, new MessageReader()).scan(false, n -> {});
            assertThrows(IOException.class, () -> database.register("Überlappend", root));
        }
        var reopened = ArchiveDatabase.open(database.file(), false);
        var index = reopened.index(reopened.accounts().getFirst(), new MessageReader());
        assertEquals(
                1,
                index.search(new ArchiveIndex.Criteria("", "Suchwort", false), List.of(), 0, 10)
                        .total());
        var all =
                index.search(
                        new ArchiveIndex.Criteria("", "Suchwort", false, true), List.of(), 0, 10);
        assertEquals(2, all.total());
        assertNotEquals(all.hits().get(0).key(), all.hits().get(1).key());
    }
}
