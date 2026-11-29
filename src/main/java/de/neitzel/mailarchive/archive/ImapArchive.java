package de.neitzel.mailarchive.archive;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Stores raw IMAP messages and verifies local file identity before a server binding can be reused. */
final class ImapArchive {
    /** Archive session or root being accessed. */
    private final ArchiveFolder archive;
    /** SQLite catalog or index backing the operation. */
    private final Connection database;
    /** Account whose archive or server bindings are being accessed. */
    private final String account;
    /** Local archive directory reserved for the remote account. */
    private final String accountDirectory;
    /** Lookup of files by size maintained by IMAP archive. */
    private Map<Long, List<LocalFile>> filesBySize;

    /**
     * Initializes the IMAP archive with the supplied archive.
     *
     * @param archive validated root containing the archived EML messages
     * @param database SQLite catalog or index backing the operation
     * @param account remote account identifier used to scope synchronization
     * @param accountLabel display name associated with the mail account
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    ImapArchive(ArchiveFolder archive, Connection database, String account, String accountLabel)
            throws SQLException {
        this.archive = archive;
        this.database = database;
        this.account = sha256(account.getBytes(StandardCharsets.UTF_8));
        accountDirectory = name(accountLabel) + "-" + this.account.substring(0, 12);
        try (var sql = database.createStatement()) {
            sql.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS imap_binding (
                        account TEXT NOT NULL, mailbox TEXT NOT NULL, validity INTEGER NOT NULL,
                        uid INTEGER NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, modified TEXT NOT NULL,
                        PRIMARY KEY (account, mailbox, validity, uid)
                    ) WITHOUT ROWID
                    """);
        }
    }

    /** SQLite catalog used to resolve archive identities. */
    private SyncStore catalog;
    /** Lookup of identities maintained by IMAP archive. */
    private final Map<Key, String> identities = new HashMap<>();
    /** Child directories included in the inventory. */
    private final Map<Key, String> directories = new HashMap<>();

    /** Identifier of the currently configured synchronization source. */
    private ArchiveDatabase.Source activeSource;

    /**
     * Selects the catalog-backed synchronization store and source.
     *
     * @param catalog SQLite catalog used to resolve archive identities
     * @param activeSource configured synchronization source whose ownership must remain active
     */
    void catalog(SyncStore catalog, ArchiveDatabase.Source activeSource) {
        this.catalog = catalog;
        this.activeSource = activeSource;
    }

    /**
     * Verifies that synchronization still targets the configured source before changing remote state.
     *
     * @throws IOException if the configured synchronization source changes during the run
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void checkActive() throws IOException, SQLException {
        if(catalog!=null) catalog.index.checkRootForRetention();
        if (catalog != null
                && !activeSource.equals(
                        new ArchiveDatabase(catalog.index.getDatabase())
                                .active(catalog.index.getOwner())))
            throw new IOException("Aktive IMAP-Verbindung wurde geändert.");
    }

    /**
     * Checks whether the last catalog observation recorded this mailbox binding as present.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @return true when the last catalog observation recorded this mailbox binding as present
     */
    boolean previouslyPresent(Key key) {
        return catalog == null
                || catalog.entries(identities.get(key)).stream()
                        .anyMatch(
                                entry ->
                                        entry.present() == 1 && entry.box().equals(bindingId(key)));
    }

    /**
     * Reports whether message identity is backed by the multi-account catalog.
     *
     * @return true when using the multi-account catalog
     */
    boolean catalogMode() {
        return catalog != null;
    }

    /**
     * Combines mailbox name, UIDVALIDITY and UID into a scoped IMAP binding identifier.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @return stable lookup key used by the archive
     */
    private static String bindingId(Key key) {
        return key.validity() + ":" + key.uid() + ":" + key.mailbox();
    }

    /**
     * Associates the mailbox UID with its server object identity and local placement.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param emailId stable server-assigned Email identifier
     * @param separator delimiter between remote mailbox hierarchy components
     * @throws IOException if the message exchange or local file access fails
     */
    void identify(Key key, String emailId, char separator) throws IOException {
        identities.put(key, emailId == null ? "uid:" + bindingId(key) : "email:" + emailId);
        var segments =
                separator == 0
                        ? List.of(key.mailbox())
                        : List.of(
                                key.mailbox().split(Pattern.quote(String.valueOf(separator)), -1));
        directories.put(key, catalog.directory(segments));
    }

    /**
     * Finishes reconciling the observed memberships against the earlier archive inventory.
     *
     * @param wholeAccount whether the inventory covers the entire remote account
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the message exchange or local file access fails
     */
    void complete(boolean wholeAccount) throws SQLException, IOException {
        if (catalog != null)
            catalog.finish(wholeAccount, wholeAccount || scannedEntirePreviousScope());
    }

    // A restricted folder set cannot prove the disappearance of old out-of-scope bindings.
    /** Remote mailboxes covered by the current scan. */
    private final java.util.Set<String> scannedMailboxes = new java.util.HashSet<>();

    /**
     * Remembers that the selected mailbox was included in this inventory.
     *
     * @param mailbox remote mailbox name or identifier
     */
    void scanned(String mailbox) {
        scannedMailboxes.add(mailbox);
    }

    /**
     * Checks that every previously present binding belongs to a mailbox covered by this scan.
     *
     * @return true when the scan covered every previously present mailbox
     */
    private boolean scannedEntirePreviousScope() {
        return catalog.knownEntries().stream()
                .filter(e -> e.present() == 1)
                .allMatch(e -> scannedMailboxes.contains(e.box().split(":", 3)[2]));
    }

    /**
     * Records the disappearance of a UID using the completeness of the mailbox inventory.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param wholeAccount whether the inventory covers the entire remote account
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void removed(Key key, boolean wholeAccount) throws SQLException {
        if (catalog != null)
            catalog.removedBinding(identities.get(key), bindingId(key), wholeAccount);
    }

    /**
     * Remote message identity scoped to a mailbox, its UIDVALIDITY and a UID.
     *
     * @param mailbox remote mailbox name or identifier
     * @param validity UIDVALIDITY of the remote mailbox
     * @param uid IMAP UID within its mailbox and UIDVALIDITY
     */
    record Key(String mailbox, long validity, long uid) {}

    /**
     * Archived message path and the observed stamp used when matching local copies.
     *
     * @param path location of the file or archive entry
     * @param stamp file size and modification time used for change detection
     */
    private record LocalFile(String path, ArchiveFolder.Stamp stamp) {}

    /**
     * Acquires exclusive import access or reports a conflicting importer.
     *
     * @param channel open file channel used to acquire the operation lock
     * @return lock
     * @throws IOException if another importer holds the archive lock or the lock cannot be acquired
     */
    static FileLock lock(FileChannel channel) throws IOException {
        try {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
        } catch (OverlappingFileLockException busy) {
            throw new IOException("Für dieses Archiv läuft bereits ein IMAP-Abruf.", busy);
        }
        throw new IOException("Für dieses Archiv läuft bereits ein IMAP-Abruf.");
    }

    /**
     * Checks whether the specified server binding already has a reusable archive copy.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @return true when the specified server binding already has a reusable archive copy
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    boolean contains(Key key) throws SQLException {
        if (catalog != null) return catalog.reuse(identities.get(key),bindingId(key),directories.get(key));
        return binding(key) != null;
    }

    /**
     * Looks up the path and stamp stored for this IMAP UID.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @return archived path and observed file stamp for this UID, if known
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private LocalFile binding(Key key) throws SQLException {
        try (var sql =
                database.prepareStatement(
                        """
                        SELECT path, size, modified FROM imap_binding
                        WHERE account=? AND mailbox=? AND validity=? AND uid=?
                        """)) {
            sql.setString(1, account);
            sql.setString(2, key.mailbox());
            sql.setLong(3, key.validity());
            sql.setLong(4, key.uid());
            try (var row = sql.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                try {
                    String path = row.getString(1);
                    var stamp = ArchiveFolder.Stamp.read(archive.message(path));
                    return stamp.size() == row.getLong(2) && stamp.modified().toString().equals(row.getString(3))
                            ? new LocalFile(path, stamp) : null;
                } catch (IOException missingOrMoved) {
                    return null;
                }
            }
        }
    }

    /**
     * Byte length and SHA-256 digest that identify an archived message payload.
     *
     * @param bytes raw message or resource bytes
     * @param sha256 SHA-256 digest of the archived bytes
     */
    record Fingerprint(long bytes, String sha256) {}

    /**
     * Computes the byte count and content digest used to verify the archived copy.
     *
     * @param input source text, stream or form data to consume
     * @return byte length and SHA-256 digest
     * @throws IOException if the message exchange or local file access fails
     */
    static Fingerprint fingerprint(InputStream input) throws IOException {
        var digest = newDigest();
        long size = copy(new DigestInputStream(input, digest), OutputStream.nullOutputStream());
        return new Fingerprint(size, HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * Compares the archived message against its recorded fingerprint.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param expected expected state or content used for verification
     * @return true if the observed contents still match the stored reference
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the message exchange or local file access fails
     */
    boolean verifies(Key key, Fingerprint expected) throws SQLException, IOException {
        if (catalog != null) {
            for (var e : catalog.entries(identities.get(key))) {
                if (e.box().equals(bindingId(key)) && catalog.verifies(e,expected)) return true;
            }
            return false;
        }
        LocalFile local = binding(key);
        if (local == null || local.stamp().size() != expected.bytes()) {
            return false;
        }
        try {
            Path file = archive.message(local.path());
            var before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || !local.stamp().equals(ArchiveFolder.Stamp.from(before))) {
                return false;
            }
            try (var channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                if (!expected.equals(fingerprint(Channels.newInputStream(channel)))) {
                    return false;
                }
                channel.force(true);
                var after = Files.readAttributes(archive.message(local.path()),
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return after.isRegularFile() && java.util.Objects.equals(before.fileKey(), after.fileKey())
                        && local.stamp().equals(ArchiveFolder.Stamp.from(after));
            }
        } catch (NoSuchFileException disappeared) {
            return false;
        }
    }

    /**
     * Stores the received message and distinguishes a new payload from reuse of an identical local copy.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param separator delimiter between remote mailbox hierarchy components
     * @param expectedSize expected number of payload bytes, as reported by the server
     * @param input source text, stream or form data to consume
     * @return true for a newly stored message, false when an existing verified file was reused
     * @throws IOException if reading, verifying the expected byte count or storing the payload fails
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    boolean receive(Key key, char separator, long expectedSize, InputStream input)
            throws IOException, SQLException {
        if (catalog != null) {
            try (var payload = catalog.download(input,expectedSize)) {
                catalog.place(identities.get(key),bindingId(key),directories.get(key),payload.file(),payload.fingerprint());
            }
            return true;
        }
        Path directory = mailboxDirectory(key.mailbox(), separator);
        // A completed EML can survive a crash before the UID binding. Its hash still makes it reusable.
        Path temporary = Files.createTempFile(directory, ".imap-", ".part");
        try {
            var digest = newDigest();
            long size;
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                var stream = new DigestInputStream(input, digest);
                size = copy(stream, Channels.newOutputStream(output));
                if (expectedSize >= 0 && expectedSize != size) {
                    throw new IOException("Unvollständige IMAP-Nachricht (UID " + key.uid() + ").");
                }
                output.force(true);
            }
            checkInterrupted();
            String hash = HexFormat.of().formatHex(digest.digest());
            LocalFile existing = match(size, hash);
            if (existing != null) {
                bind(key, existing);
                return false;
            }
            Path finalFile = availableName(directory, hash);
            try {
                // A hard link publishes all bytes at once and cannot replace an existing file.
                Files.createLink(finalFile, temporary);
            } catch (FileAlreadyExistsException collision) {
                throw collision;
            } catch (UnsupportedOperationException | FileSystemException unsupportedLink) {
                // Temporary and destination are siblings on the same filesystem.
                Files.move(temporary, finalFile);
            }
            var saved = new LocalFile(archive.key(finalFile), ArchiveFolder.Stamp.read(finalFile));
            filesBySize.computeIfAbsent(size, ignored -> new ArrayList<>()).add(saved);
            bind(key, saved);
            return true;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Records a verified local copy for the remote mailbox binding.
     *
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param file existing local file and its last observed stamp
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private void bind(Key key, LocalFile file) throws SQLException {
        try (var sql =
                database.prepareStatement(
                        """
                        INSERT INTO imap_binding(account, mailbox, validity, uid, path, size, modified)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(account, mailbox, validity, uid) DO UPDATE SET
                            path=excluded.path, size=excluded.size, modified=excluded.modified
                        """)) {
            sql.setString(1, account);
            sql.setString(2, key.mailbox());
            sql.setLong(3, key.validity());
            sql.setLong(4, key.uid());
            sql.setString(5, file.path());
            sql.setLong(6, file.stamp().size());
            sql.setString(7, file.stamp().modified().toString());
            sql.executeUpdate();
        }
    }

    /**
     * Finds an existing archive file of matching size and digest.
     *
     * @param size byte size used for file verification
     * @param hash stored content digest
     * @return file accessed by the operation
     * @throws IOException if the message exchange or local file access fails
     */
    private LocalFile match(long size, String hash) throws IOException {
        if (filesBySize == null) {
            filesBySize = readLocalFiles();
        }
        for (var candidate : filesBySize.getOrDefault(size, List.of())) {
            var file = verified(candidate.path(), size, hash);
            if (file != null) {
                return file;
            }
        }
        return null;
    }

    /**
     * Resolves the archived path and verifies its current bytes against the expected copy.
     *
     * @param path location of the file or archive entry
     * @param size byte size used for file verification
     * @param expected expected state or content used for verification
     * @return true when the local file still has the recorded length and digest
     * @throws IOException if the message exchange or local file access fails
     */
    private LocalFile verified(String path, long size, String expected) throws IOException {
        final Path file;
        try {
            file = archive.message(path);
        } catch (IOException missingOrMoved) {
            return null;
        }
        try {
            var before = ArchiveFolder.Stamp.read(file);
            if (before.size() != size) {
                return null;
            }
            var digest = newDigest();
            try (var input = new DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), digest)) {
                copy(input, OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest()).equals(expected)
                    && before.equals(ArchiveFolder.Stamp.read(file)) ? new LocalFile(path, before) : null;
        } catch (NoSuchFileException removed) {
            return null;
        }
    }

    /**
     * Reads the stored paths and file stamps used to locate already archived messages.
     *
     * @return files affected by the current selection or scan
     * @throws IOException if the message exchange or local file access fails
     */
    private Map<Long, List<LocalFile>> readLocalFiles() throws IOException {
        var files = new HashMap<Long, List<LocalFile>>();
        Files.walkFileTree(archive.root(), new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                checkInterrupted();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkInterrupted();
                if (attrs.isRegularFile() && ArchiveFolder.isMessage(file)) {
                    files.computeIfAbsent(attrs.size(), ignored -> new ArrayList<>())
                            .add(new LocalFile(archive.key(file), ArchiveFolder.Stamp.from(attrs)));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    /**
     * Resolves the local destination directory for the selected remote mailbox.
     *
     * @param mailbox remote mailbox name or identifier
     * @param separator delimiter between remote mailbox hierarchy components
     * @return local directory for the mailbox beneath the account’s IMAP storage directory
     * @throws IOException if the message exchange or local file access fails
     */
    private Path mailboxDirectory(String mailbox, char separator) throws IOException {
        Path parent = directory(directory(archive.root(), "IMAP"), accountDirectory);
        String[] segments = separator == '\0' ? new String[] {mailbox}
                : mailbox.split(Pattern.quote(String.valueOf(separator)), -1);
        for (String segment : segments) {
            String suffix = sha256(segment.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
            parent = directory(parent, name(segment) + "-" + suffix);
        }
        return parent;
    }

    /**
     * Creates or validates a child directory before storing remote mail.
     *
     * @param parent existing directory under which the child is to be created or validated
     * @param name filename of the child directory
     * @return location of the file or archive entry
     * @throws IOException if the destination cannot be created or does not resolve to the expected local directory
     */
    static Path directory(Path parent, String name) throws IOException {
        Path path = parent.resolve(name);
        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException alreadyPresent) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(
                        "IMAP-Zielordner ist kein lokales Verzeichnis: " + path, alreadyPresent);
            }
        }
        if (!path.toRealPath().equals(path)) {
            throw new IOException("IMAP-Zielordner verweist auf einen anderen Pfad: " + path);
        }
        return path;
    }

    /**
     * Finds a collision-free filename while preserving the originally requested extension.
     *
     * @param directory filesystem directory on which the operation acts
     * @param hash stored content digest
     * @return location of the file or archive entry
     */
    private static Path availableName(Path directory, String hash) {
        Path path = directory.resolve(hash + ".eml");
        for (int suffix = 2; Files.exists(path, LinkOption.NOFOLLOW_LINKS); suffix++) {
            path = directory.resolve(hash + "-" + suffix + ".eml");
        }
        return path;
    }

    /**
     * Converts a server-provided name into a safe local filename component.
     *
     * @param input source text, stream or form data to consume
     * @return a server-provided name into a safe local filename component
     */
    static String name(String input) {
        String safe = input.replaceAll("[^a-zA-Z0-9@._-]+", "_").replaceAll("^[.]+", "");
        return safe.isEmpty() ? "Ordner" : safe.substring(0, Math.min(safe.length(), 48));
    }

    /**
     * Hashes the supplied bytes using SHA-256.
     *
     * @param input source text, stream or form data to consume
     * @return encoded content digest
     */
    static String sha256(byte[] input) {
        return HexFormat.of().formatHex(newDigest().digest(input));
    }

    /**
     * Creates the SHA-256 digest used by the archive fingerprint format.
     *
     * @return the SHA-256 digest used by the archive fingerprint format
     */
    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Copies a message stream while tracking its byte count and digest.
     *
     * @param input source text, stream or form data to consume
     * @param output destination stream or file
     * @return byte size used for file verification
     * @throws IOException if the message exchange or local file access fails
     */
    private static long copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long size = 0;
        for (int read; (read = input.read(buffer)) != -1;) {
            checkInterrupted();
            output.write(buffer, 0, read);
            size += read;
        }
        return size;
    }

    /**
     * Aborts an operation when its worker has been interrupted.
     *
     * @throws InterruptedIOException if interrupted io prevents the operation from completing
     */
    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("IMAP-Abruf abgebrochen.");
        }
    }
}
