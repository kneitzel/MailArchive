package de.neitzel.mailarchive.archive;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.mail.Session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Exercises IMAP import behavior using isolated fixtures. */
class ImapImportTest {

    /** Creates the ImapImportTest fixture. */
    ImapImportTest() {}

    /** Temporary directory allocated by JUnit for this test invocation. */
    @TempDir
    Path temporary;

    /**
     * Verifies that the IMAP import fetches raw bytes and indexes immediately without refetch or remote writes.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void fetchesRawBytesAndIndexesImmediatelyWithoutRefetchOrRemoteWrites() throws Exception {
        byte[] existing = mail("Altbestand", "Schon abgelegt.", 0);
        byte[] fresh = mail("Neue Hafenrechnung", "Liegeplatz Kaimauer", 4_000);
        Path root = Files.createDirectory(temporary.resolve("eml"));
        Path old = Files.write(root.resolve("original.eml"), existing);
        var index = open(root);

        try (var server = new ImapFixture(existing, fresh)) {
            var options = settings(server);
            var first = run(index, options, cleartextFixtureSession());
            assertNull(first.fetchError(), () -> server.commands.toString());
            assertEquals(1, first.saved());
            assertEquals(1, first.reused());
            assertEquals(2, first.scan().messages());
            var results =
                    index.search(
                            new ArchiveIndex.Criteria("", "Hafenrechnung Kaimauer", false),
                            List.of(),
                            0,
                            50);
            assertEquals(1, results.total());
            Path imported = index.getArchive().message(results.hits().getFirst().path());
            assertArrayEquals(fresh, Files.readAllBytes(imported));
            assertArrayEquals(existing, Files.readAllBytes(old));
            assertEquals(
                    2, server.commands.stream().filter(cmd -> cmd.startsWith("EXAMINE ")).count());
            assertTrue(
                    server.bodyCommands() >= 3, "The fixture must exercise partial BODY delivery");
            long bodyCommands = server.bodyCommands();

            var repeat = run(open(root), options, cleartextFixtureSession());
            assertNull(repeat.fetchError(), () -> server.commands.toString());
            assertEquals(0, repeat.saved());
            assertEquals(2, repeat.reused());
            assertEquals(bodyCommands, server.bodyCommands());

            // UIDs may be reused after the server resets UIDVALIDITY.
            server.validity++;
            byte[] replacement = mail("Neue UID-Epoche", "Markierung Epoche", 0);
            server.inbox = List.of(existing, replacement);
            var reset = run(index, options, cleartextFixtureSession());
            assertNull(reset.fetchError(), () -> server.commands.toString());
            assertEquals(1, reset.saved());
            assertEquals(1, reset.reused());
            assertEquals(3, reset.scan().messages());
            assertEquals(1, index.search(new ArchiveIndex.Criteria("", "Epoche", false),
                    List.of(), 0, 50).total());
            assertArrayEquals(fresh, Files.readAllBytes(imported));
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd ->
                                            cmd.matches(
                                                    "(SELECT|STORE|UID STORE|EXPUNGE|UID"
                                                        + " EXPUNGE|MOVE|UID MOVE|DELETE|APPEND)("
                                                        + " .*|$)")));
        }
    }

    /**
     * Verifies that failed fetch leaves no partial EML and indexes earlier downloads.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void failedFetchLeavesNoPartialEmlAndIndexesEarlierDownloads() throws Exception {
        byte[] first = mail("Schon fertig", "Pünktlich", 0);
        byte[] broken = mail("Braucht Wiederholung", "Später", 0);
        Path root = Files.createDirectory(temporary.resolve("eml"));
        var index = open(root);
        try (var server = new ImapFixture(first, broken)) {
            server.truncated = true;
            var failed = run(index, settings(server), cleartextFixtureSession());
            assertNotNull(failed.fetchError());
            assertEquals(1, failed.saved());
            assertEquals(1, failed.scan().messages());
            assertEquals(1, index.search(new ArchiveIndex.Criteria("", "fertig", false),
                    List.of(), 0, 50).total());
            try (var files = Files.walk(root)) {
                assertTrue(files.noneMatch(path -> path.toString().endsWith(".part")));
            }

            server.truncated = false;
            var retry = run(index, settings(server), cleartextFixtureSession());
            assertNull(retry.fetchError(), () -> server.commands.toString());
            assertEquals(1, retry.saved());
            assertEquals(1, retry.reused());
            assertEquals(2, retry.scan().messages());
        }
    }

    /**
     * Verifies that the IMAP import requires start tls before sending credentials.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void requiresStartTlsBeforeSendingCredentials() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("eml"));
        try (var server = new ImapFixture()) {
            var connection = settings(server);
            var result = new ImapImport().run(open(root), connection, "fixture", ignored -> {});
            assertNotNull(result.fetchError());
            assertTrue(server.commands.stream().noneMatch(command -> command.startsWith("LOGIN")
                    || command.startsWith("AUTHENTICATE")));
        }
        var imaps = ImapImport.properties(ImapImport.Security.TLS);
        assertEquals("true", imaps.getProperty("mail.imap.ssl.enable"));
        assertEquals("true", imaps.getProperty("mail.imap.ssl.checkserveridentity"));
    }

    /**
     * Verifies that the IMAP import retains until previously archived and expunges only proven expired UID.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void retainsUntilPreviouslyArchivedAndExpungesOnlyProvenExpiredUid() throws Exception {
        byte[] old = mail("Frist genau erreicht", "Archiviert", 1);
        byte[] young = mail("Jung nach INTERNALDATE", "Trotz altem Date-Header", 0);
        byte[] undated = mail("Kein Eingangsdatum", "Bleibt", 0);
        Path root = Files.createDirectory(temporary.resolve("eml"));
        var index = open(root);

        try (var server = new ImapFixture(old, young, undated)) {
            server.uidPlus = true;
            server.recent.add(92L);
            server.undated.add(93L);
            server.flagged.add(92L);
            var first = retain(index, server);
            assertNull(first.fetchError(), () -> server.commands.toString());
            assertNull(first.retentionError(), () -> server.commands.toString());
            assertEquals(3, first.saved());
            assertEquals(0, first.deleted());
            assertTrue(server.removed.isEmpty());

            var disabled = run(index, settings(server), cleartextFixtureSession());
            assertNull(disabled.fetchError());
            assertEquals(0, disabled.deleted());
            assertTrue(server.commands.stream().noneMatch(cmd -> cmd.startsWith("SELECT ")));

            var second = retain(index, server);
            assertNull(second.fetchError(), () -> server.commands.toString());
            assertNull(second.retentionError(), () -> server.commands.toString());
            assertEquals(1, second.deleted());
            assertEquals(Set.of(91L), server.removed);
            assertTrue(
                    server.flagged.contains(92L),
                    "An unrelated existing deletion flag must survive");
            assertTrue(server.commands.contains("UID EXPUNGE 91"));
            assertFalse(server.commands.contains("EXPUNGE"));
            assertFalse(server.commands.contains("CLOSE READ-WRITE"));
            assertFalse(
                    server.commands.stream()
                            .anyMatch(command -> command.startsWith("UID STORE 92 ")));
            var hit =
                    index.search(new ArchiveIndex.Criteria("", "Frist", false), List.of(), 0, 50)
                            .hits()
                            .getFirst();
            assertArrayEquals(old, Files.readAllBytes(index.getArchive().message(hit.path())));
            assertEquals(3, second.scan().messages());
        }
    }

    /**
     * Verifies that the IMAP import refuses deletion when archive bytes differ even with original size and mtime.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void refusesDeletionWhenArchiveBytesDifferEvenWithOriginalSizeAndMtime() throws Exception {
        byte[] original = mail("Beschädigte Kopie", "Alt", 0);
        var index = open(Files.createDirectory(temporary.resolve("eml")));
        try (var server = new ImapFixture(original)) {
            server.uidPlus = true;
            assertEquals(1, retain(index, server).saved());
            var hit =
                    index.search(new ArchiveIndex.Criteria("", "", false), List.of(), 0, 50)
                            .hits()
                            .getFirst();
            Path local = index.getArchive().message(hit.path());
            var stamp = Files.getLastModifiedTime(local);
            byte[] damaged = original.clone();
            damaged[damaged.length - 3] ^= 1;
            Files.write(local, damaged);
            Files.setLastModifiedTime(local, stamp);

            var result = retain(index, server);
            assertNull(result.fetchError(), () -> server.commands.toString());
            assertNull(result.retentionError());
            assertEquals(1, result.protectedMessages());
            assertEquals(0, result.deleted());
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd -> cmd.startsWith("UID STORE") || cmd.contains("EXPUNGE")));
            assertArrayEquals(damaged, Files.readAllBytes(local));
        }
    }

    /**
     * Verifies that the IMAP import refuses broad expunge and rechecks UID validity when opening for deletion.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void refusesBroadExpungeAndRechecksUidValidityWhenOpeningForDeletion() throws Exception {
        byte[] original = mail("Alte UID", "Abgelegt", 0);
        var index = open(Files.createDirectory(temporary.resolve("eml")));
        try (var server = new ImapFixture(original)) {
            assertEquals(1, retain(index, server).saved());
            var unsupported = retain(index, server);
            assertNotNull(unsupported.retentionError());
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd -> cmd.startsWith("SELECT ") || cmd.contains("EXPUNGE")));

            server.uidPlus = true;
            server.selectValidity = server.validity + 1;
            var changedEpoch = retain(index, server);
            assertEquals(1, changedEpoch.protectedMessages());
            assertEquals(0, changedEpoch.deleted());
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd -> cmd.startsWith("UID STORE") || cmd.contains("EXPUNGE")));
        }
    }

    /**
     * Verifies that the IMAP import skips deletion after download failure and rolls back its flag after rejected expunge.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void skipsDeletionAfterDownloadFailureAndRollsBackItsFlagAfterRejectedExpunge() throws Exception {
        byte[] original = mail("Alte Mail", "Fertig", 0);
        byte[] incomplete = mail("Neue Mail", "Teilübertragung", 0);
        var index = open(Files.createDirectory(temporary.resolve("eml")));
        try (var server = new ImapFixture(original)) {
            server.uidPlus = true;
            assertEquals(1, retain(index, server).saved());
            server.inbox = List.of(original, incomplete);
            server.truncated = true;
            var partial = retain(index, server);
            assertNotNull(partial.fetchError());
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd -> cmd.startsWith("SELECT ") || cmd.contains("EXPUNGE")));

            server.truncated = false;
            server.rejectExpunge = true;
            var rejected = retain(index, server);
            assertNull(rejected.fetchError(), () -> server.commands.toString());
            assertNotNull(rejected.retentionError());
            assertEquals(0, rejected.deleted());
            assertTrue(server.flagged.isEmpty());
            assertTrue(server.commands.contains("UID STORE 91 -FLAGS.SILENT (\\DELETED)"));
            assertEquals(2, rejected.scan().messages());
        }
    }

    /**
     * Verifies that the IMAP import refuses deletion when verification download is incomplete.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void refusesDeletionWhenVerificationDownloadIsIncomplete() throws Exception {
        var index = open(Files.createDirectory(temporary.resolve("eml")));
        try (var server =
                new ImapFixture(
                        mail("Junger Bestand", "Aktuell", 0), mail("Alter Bestand", "Alt", 0))) {
            server.uidPlus = true;
            server.recent.add(91L);
            assertEquals(2, retain(index, server).saved());
            server.truncated = true;
            var result = retain(index, server);
            assertNull(result.fetchError(), () -> server.commands.toString());
            assertNull(result.retentionError());
            assertEquals(1, result.protectedMessages());
            assertEquals(0, result.deleted());
            assertTrue(
                    server.commands.stream()
                            .noneMatch(
                                    cmd -> cmd.startsWith("UID STORE") || cmd.contains("EXPUNGE")));
        }
    }

    /**
     * Verifies that selected database tracks IMAP presence and keeps original after expiry.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void selectedDatabaseTracksImapPresenceAndKeepsOriginalAfterExpiry() throws Exception {
        var db=ArchiveDatabase.open(temporary.resolve("archive.sqlite"),true);
        var root = Files.createDirectory(temporary.resolve("eml"));
        var folder = Files.createDirectory(root.resolve("INBOX"));
        byte[] original = mail("Rechnung", "Suchwort", 0);
        var old = Files.write(folder.resolve("manual.eml"), original);
        var account = db.register("Privat", root);
        var index = db.index(account, new MessageReader());
        index.scan(false, n -> {});
        try (var server = new ImapFixture(original)) {
            server.uidPlus = true;
            var settings =
                    new ImapImport.Settings(
                            "127.0.0.1",
                            server.port(),
                            ImapImport.Security.STARTTLS,
                            "fixture",
                            List.of(),
                            1);
            db.configure(account.id(), ArchiveDatabase.Profile.imap(settings));
            var first = run(index, settings, cleartextFixtureSession());
            assertNull(first.fetchError(), () -> String.valueOf(first.fetchError()));
            var criteria = new ArchiveIndex.Criteria("", "Suchwort", false);
            var hit = index.search(criteria, List.of(), 0, 20).hits().getFirst();
            assertEquals("INBOX/manual.eml", hit.path());
            assertTrue(hit.status().contains("auf dem Server"));
            var next = run(index, settings, cleartextFixtureSession());
            assertNull(next.fetchError());
            assertNull(next.retentionError());
            assertEquals(1, next.deleted());
            assertTrue(
                    index.search(criteria, List.of(), 0, 20)
                            .hits()
                            .getFirst()
                            .status()
                            .startsWith("Nur lokal"));
            assertArrayEquals(original, Files.readAllBytes(old));
        }
    }

    /**
     * Verifies that follows confirmed IMAP move with object identifier and keeps last copy after server removal.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void followsConfirmedImapMoveWithObjectIdAndKeepsLastCopyAfterServerRemoval() throws Exception {
        var db = ArchiveDatabase.open(temporary.resolve("accounts.sqlite"), true);
        var root = Files.createDirectory(temporary.resolve("eml"));
        var account = db.register("Mail", root);
        var index = db.index(account, new MessageReader());
        var bytes = mail("Urlaub", "Sommer", 0);
        var criteria = new ArchiveIndex.Criteria("", "Sommer", false);
        try (var server = new ImapFixture(bytes)) {
            server.objectId = true;
            var options =
                    new ImapImport.Settings(
                            "127.0.0.1",
                            server.port(),
                            ImapImport.Security.TLS,
                            "fixture",
                            List.of(),
                            0);
            db.configure(account.id(), ArchiveDatabase.Profile.imap(options));
            var first = run(index, options, cleartextFixtureSession());
            assertNull(first.fetchError());
            assertEquals(1, first.scan().messages());
            server.travel = List.of(bytes);
            var copied = run(index, options, cleartextFixtureSession());
            assertNull(copied.fetchError());
            assertEquals(2, copied.scan().messages());
            server.inbox = List.of();
            var moved = run(index, options, cleartextFixtureSession());
            assertNull(moved.fetchError());
            assertEquals(1, moved.scan().messages());
            var hit = index.search(criteria, List.of(), 0, 50).hits().getFirst();
            assertTrue(hit.path().startsWith("INBOX/Travel/"));
            server.travel = List.of();
            var gone = run(index, options, cleartextFixtureSession());
            assertNull(gone.fetchError());
            assertTrue(
                    index.search(criteria, List.of(), 0, 50)
                            .hits()
                            .getFirst()
                            .status()
                            .startsWith("Nur lokal"));
            assertArrayEquals(bytes, Files.readAllBytes(root.resolve(hit.path())));
        }
    }

    /**
     * Runs retention against the simulated IMAP server and archived test messages.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param server loopback server controlling the IMAP responses
     * @return counts and state produced by the completed operation
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    private static ImapImport.Result retain(ArchiveIndex index, ImapFixture server) throws Exception {
        var config = settings(server);
        var options = new ImapImport.Settings(config.host(), config.port(), config.security(), config.user(),
                config.folders(), 30);
        var clock = Clock.fixed(Instant.parse("2026-11-19T12:00:00Z"), ZoneOffset.UTC);
        return new ImapImport(clock)
                .run(index, options, "fixture", cleartextFixtureSession(), ignored -> {});
    }

    /**
     * Opens the test mail root with an isolated index.
     *
     * @param root directory that bounds the archive or fixture filesystem operation
     * @return the test mail root with an isolated index
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    private ArchiveIndex open(Path root) throws Exception {
        return ArchiveIndex.open(
                ArchiveFolder.open(root), temporary.resolve("cache"), new MessageReader());
    }

    /**
     * Creates an IMAP profile pointing at the fixture server.
     *
     * @param server loopback server controlling the IMAP responses
     * @return an IMAP profile pointing at the fixture server
     */
    private static ImapImport.Settings settings(ImapFixture server) {
        return new ImapImport.Settings("127.0.0.1", server.port(), ImapImport.Security.STARTTLS,
                "fixture", List.of("inbox", "INBOX.Travel"));
    }

    /**
     * Executes the importer against the simulated server with test credentials.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param settings configuration values used for the operation
     * @param session current archive or preview session
     * @return counts and state produced by the completed operation
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    private static ImapImport.Result run(ArchiveIndex index, ImapImport.Settings settings, Session session)
            throws Exception {
        return new ImapImport().run(index, settings, "fixture", session, ignored -> {});
    }

    /**
     * Creates the local-only cleartext session used by the IMAP protocol fixture.
     *
     * @return the local-only cleartext session used by the IMAP protocol fixture
     */
    private static Session cleartextFixtureSession() {
        var properties = new Properties();
        properties.setProperty("mail.imap.timeout", "3000");
        properties.setProperty("mail.imap.connectiontimeout", "3000");
        properties.setProperty("mail.imap.fetchsize", "65536");
        return Session.getInstance(properties);
    }

    /**
     * Prepares the mail used to exercise IMAP import fixture.
     *
     * @param subject subject extracted from the message headers
     * @param body content used to build the message, request or document
     * @param repeats number of fixture repetitions
     * @return decoded or read payload bytes
     */
    private static byte[] mail(String subject, String body, int repeats) {
        return ("From: Anna <anna@example.test>\r\n"
                + "To: Bob <bob@example.test>\r\n"
                + "Subject: " + subject + "\r\n"
                + "Date: Thu, 01 Jan 2004 00:00:00 +0000\r\n"
                + "X-Original: folded\r\n\t header\r\n"
                + "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n"
                + body + "\r\n" + "Unveränderte Testdaten prüfen.\r\n".repeat(repeats))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Isolated test setup for exercising IMAP import fixture. */
    private static final class ImapFixture implements AutoCloseable {
        /** Compiled pattern for matching fetch in IMAP import fixture. */
        private static final Pattern FETCH = Pattern.compile("FETCH (\\d+)(?::(\\d+))? \\((.+)\\)");
        /** Compiled pattern for matching body in IMAP import fixture. */
        private static final Pattern BODY =
                Pattern.compile("BODY\\.PEEK\\[\\](?:<(\\d+)\\.(\\d+)>)?");

        /** Listening socket of the local protocol fixture. */
        private final ServerSocket listener = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        /** Executor for background IMAP import fixture work. */
        private final java.util.concurrent.ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        /** Accepted loopback connections closed during fixture teardown. */
        private final ConcurrentLinkedQueue<Socket> sockets = new ConcurrentLinkedQueue<>();
        /** Recorded commands received by the simulated server. */
        private final ConcurrentLinkedQueue<String> commands = new ConcurrentLinkedQueue<>();
        /** UIDVALIDITY of the remote mailbox. */
        private volatile long validity = 100;
        /** Collection of inbox maintained by IMAP import fixture. */
        private volatile List<byte[]> inbox;
        /** Whether the content exceeded the configured read limit. */
        private volatile boolean truncated;
        /** Whether uid plus applies to the current IMAP import fixture. */
        private volatile boolean uidPlus;
        /** Whether object identifier applies to the current IMAP import fixture. */
        private volatile boolean objectId;
        /** Collection of travel maintained by IMAP import fixture. */
        private volatile List<byte[]> travel=List.of();
        /** UIDVALIDITY returned when the fixture mailbox is selected. */
        private volatile long selectValidity;
        /** Whether reject expunge applies to the current IMAP import fixture. */
        private volatile boolean rejectExpunge;
        /** Recent locations supplied to the menu. */
        private final Set<Long> recent = ConcurrentHashMap.newKeySet();
        /** Collection of undated maintained by IMAP import fixture. */
        private final Set<Long> undated = ConcurrentHashMap.newKeySet();
        /** Collection of flagged maintained by IMAP import fixture. */
        private final Set<Long> flagged = ConcurrentHashMap.newKeySet();
        /** Collection of removed maintained by IMAP import fixture. */
        private final Set<Long> removed = ConcurrentHashMap.newKeySet();

        /**
         * Simulated server message with its UID and original wire bytes.
         *
         * @param uid IMAP UID within its mailbox and UIDVALIDITY
         * @param bytes raw message or resource bytes
         */
        private record RemoteMail(long uid, byte[] bytes) {}

        /**
         * Initializes the IMAP fixture for IMAP import fixture with the supplied messages.
         *
         * @param messages messages in the requested mailbox or result
         * @throws IOException if the fixture cannot read or write its test data
         */
        private ImapFixture(byte[]... messages) throws IOException {
            inbox = List.of(messages);
            threads.submit(() -> {
                while (!listener.isClosed()) {
                    try {
                        Socket socket = listener.accept();
                        sockets.add(socket);
                        threads.submit(() -> serve(socket));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        /**
         * Returns get local port for IMAP import fixture.
         *
         * @return get local port for IMAP import fixture
         */
        private int port() {
            return listener.getLocalPort();
        }

        /**
         * Retrieves the recorded FETCH commands that requested message bodies.
         *
         * @return the recorded FETCH commands that requested message bodies
         */
        private long bodyCommands() {
            return commands.stream().filter(command -> command.contains("BODY.PEEK[]")).count();
        }

        /**
         * Drives the simulated IMAP conversation on the accepted fixture socket.
         *
         * @param socket accepted protocol connection
         */
        private void serve(Socket socket) {
            try (socket; var input = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII))) {
                var output = socket.getOutputStream();
                line(output, "* OK IMAP fixture");
                List<RemoteMail> selected = new ArrayList<>();
                boolean writable = false;
                for (String request; (request = input.readLine()) != null;) {
                    int space = request.indexOf(' ');
                    String tag = request.substring(0, space);
                    String command = request.substring(space + 1).toUpperCase(Locale.ROOT);
                    commands.add(command.startsWith("LOGIN ") ? "LOGIN [fixture]" : command);
                    if (command.equals("CAPABILITY")) {
                        line(
                                output,
                                "* CAPABILITY IMAP4rev1 UNSELECT"
                                        + (uidPlus ? " UIDPLUS" : "")
                                        + (objectId ? " OBJECTID" : ""));
                    } else if (command.startsWith("LIST ")) {
                        line(output, "* LIST (\\HasChildren) \".\" \"INBOX\"");
                        line(output, "* LIST (\\HasNoChildren) \".\" \"INBOX.Travel\"");
                        line(output, "* LIST (\\HasNoChildren) \".\" \"INBOX-other\"");
                    } else if (command.startsWith("EXAMINE ") || command.startsWith("SELECT ")) {
                        writable = command.startsWith("SELECT ");
                        selected.clear();
                        if (command.replace("\"", "").endsWith(" INBOX")) {
                            List<byte[]> snapshot = inbox;
                            for (int i = 0; i < snapshot.size(); i++) {
                                long uid = 91L + i;
                                if (!removed.contains(uid)) {
                                    selected.add(new RemoteMail(uid, snapshot.get(i)));
                                }
                            }
                        }
                        if(command.replace("\"", "").endsWith(" INBOX.TRAVEL")) {
                            for(int i=0;i<travel.size();i++) selected.add(new RemoteMail(201+i,travel.get(i)));
                        }
                        line(output, "* FLAGS (\\Seen \\Deleted)");
                        line(output, "* " + selected.size() + " EXISTS");
                        line(output, "* 0 RECENT");
                        long currentValidity = writable && selectValidity != 0 ? selectValidity : validity;
                        line(output, "* OK [UIDVALIDITY " + currentValidity + "] IDs");
                        line(output, "* OK [UIDNEXT 1000] Next UID");
                        line(output, "* OK [PERMANENTFLAGS (\\Deleted \\Seen)] Permanent flags");
                        line(
                                output,
                                tag
                                        + (writable
                                                ? " OK [READ-WRITE] Selected"
                                                : " OK [READ-ONLY] Examined"));
                        continue;
                    } else if (command.startsWith("UID FETCH 1:* ")) {
                        for(int i=0;i<selected.size();i++) {
                            line(output,"* "+(i+1)+" FETCH (UID "+selected.get(i).uid()+")");
                        }
                    } else if (command.startsWith("UID FETCH ")) {
                        long uid = Long.parseLong(command.split(" ")[2]);
                        int seq = sequence(selected, uid);
                        if (seq != 0) {
                            line(
                                    output,
                                    "* "
                                            + seq
                                            + " FETCH (UID "
                                            + uid
                                            + (command.contains("EMAILID")
                                                    ? " EMAILID (shared-id)"
                                                    : "")
                                            + ")");
                        }
                    } else if (command.startsWith("UID STORE ")) {
                        String[] args = command.split(" ");
                        long uid = Long.parseLong(args[2]);
                        if (args[3].startsWith("+")) {
                            flagged.add(uid);
                        } else {
                            flagged.remove(uid);
                        }
                    } else if (command.startsWith("UID EXPUNGE ")) {
                        if (rejectExpunge) {
                            line(output, tag + " NO Expunge refused");
                            continue;
                        }
                        long uid = Long.parseLong(command.split(" ")[2]);
                        int seq = sequence(selected, uid);
                        if (seq != 0 && flagged.remove(uid)) {
                            selected.remove(seq - 1);
                            removed.add(uid);
                            line(output, "* " + seq + " EXPUNGE");
                        }
                    } else if (command.startsWith("FETCH ")) {
                        if (!fetch(output, command, selected)) {
                            line(output, tag + " BAD unexpected FETCH");
                            continue;
                        }
                    } else if (command.equals("CLOSE") || command.equals("UNSELECT")) {
                        if (command.equals("CLOSE") && writable) {
                            commands.add("CLOSE READ-WRITE");
                            // A real server could remove every flagged message here.
                        }
                        writable = false;
                    } else if (command.equals("LOGOUT")) {
                        line(output, "* BYE Closing");
                        line(output, tag + " OK Done");
                        return;
                    } else if (!command.startsWith("LOGIN ") && !command.equals("NOOP")) {
                        line(output, tag + " BAD unsupported command");
                        continue;
                    }
                    line(output, tag + " OK Done");
                }
            } catch (IOException closed) {
                // Client closed the connection.
            }
        }

        /**
         * Builds the fixture's FETCH response for the requested message and attributes.
         *
         * @param output destination stream or file
         * @param command protocol command received by the local IMAP fixture
         * @param messages messages in the requested mailbox or result
         * @return response to the requested message fetch in the simulated server
         * @throws IOException if the fixture cannot read or write its test data
         */
        private boolean fetch(OutputStream output, String command, List<RemoteMail> messages) throws IOException {
            var request = FETCH.matcher(command);
            if (!request.matches()) {
                return false;
            }
            int first = Integer.parseInt(request.group(1));
            int last = request.group(2) == null ? first : Integer.parseInt(request.group(2));
            String fields = request.group(3);
            for (int seq = first; seq <= last; seq++) {
                RemoteMail mail = messages.get(seq - 1);
                byte[] bytes = mail.bytes();
                var body = BODY.matcher(fields);
                if (body.matches()) {
                    int offset = body.group(1) == null ? 0 : Integer.parseInt(body.group(1));
                    int available = bytes.length - (truncated && seq == 2 ? 1 : 0);
                    int count = Math.max(0, available - offset);
                    if (body.group(2) != null) {
                        count = Math.min(count, Integer.parseInt(body.group(2)));
                    }
                    String section = body.group(1) == null ? "BODY[]" : "BODY[]<" + offset + ">";
                    line(output, "* " + seq + " FETCH (" + section + " {" + count + "}");
                    if (count != 0) {
                        output.write(bytes, offset, count);
                    }
                    line(output, ")");
                } else {
                    var items = new ArrayList<String>();
                    if (fields.contains("EMAILID")) items.add("EMAILID (shared-id)");
                    if (fields.contains("UID")) {
                        items.add("UID " + mail.uid());
                    }
                    if (fields.contains("RFC822.SIZE")) {
                        items.add("RFC822.SIZE " + bytes.length);
                    }
                    if (fields.contains("ENVELOPE")) {
                        items.add("ENVELOPE (NIL NIL NIL NIL NIL NIL NIL NIL NIL NIL)");
                    }
                    if (fields.contains("INTERNALDATE") && !undated.contains(mail.uid())) {
                        String date = recent.contains(mail.uid()) ? "01-Nov-2026" : "20-Oct-2026";
                        items.add("INTERNALDATE \"" + date + " 12:00:00 +0000\"");
                    }
                    if (fields.contains("FLAGS")) {
                        items.add(flagged.contains(mail.uid()) ? "FLAGS (\\Deleted)" : "FLAGS ()");
                    }
                    if (items.isEmpty()) {
                        return false;
                    }
                    line(output, "* " + seq + " FETCH (" + String.join(" ", items) + ")");
                }
            }
            return true;
        }

        /**
         * Finds the one-based sequence position of a simulated message.
         *
         * @param messages messages in the requested mailbox or result
         * @param uid IMAP UID within its mailbox and UIDVALIDITY
         * @return 0
         */
        private static int sequence(List<RemoteMail> messages, long uid) {
            for (int i = 0; i < messages.size(); i++) {
                if (messages.get(i).uid() == uid) {
                    return i + 1;
                }
            }
            return 0;
        }

        /**
         * Writes a protocol response line terminated by CRLF.
         *
         * @param output destination stream or file
         * @param text text to parse, index or display
         * @throws IOException if the fixture cannot read or write its test data
         */
        private static void line(OutputStream output, String text) throws IOException {
            output.write((text + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
        }

        /** {@inheritDoc} */
        @Override
        public void close() throws Exception {
            listener.close();
            for (Socket socket : sockets) {
                socket.close();
            }
            threads.shutdownNow();
            threads.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
