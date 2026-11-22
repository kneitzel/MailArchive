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

final class ImapArchive {
    private final ArchiveFolder archive;
    private final Connection database;
    private final String account;
    private final String accountDirectory;
    private Map<Long, List<LocalFile>> filesBySize;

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

    private SyncStore catalog;
    private final Map<Key, String> identities = new HashMap<>();
    private final Map<Key, String> directories = new HashMap<>();

    private ArchiveDatabase.Source activeSource;

    void catalog(SyncStore catalog, ArchiveDatabase.Source activeSource) {
        this.catalog = catalog;
        this.activeSource = activeSource;
    }

    void checkActive() throws IOException, SQLException {
        if(catalog!=null) catalog.index.checkRootForRetention();
        if (catalog != null
                && !activeSource.equals(
                        new ArchiveDatabase(catalog.index.getDatabase())
                                .active(catalog.index.getOwner())))
            throw new IOException("Aktive IMAP-Verbindung wurde geändert.");
    }

    boolean previouslyPresent(Key key) {
        return catalog == null
                || catalog.entries(identities.get(key)).stream()
                        .anyMatch(
                                entry ->
                                        entry.present() == 1 && entry.box().equals(bindingId(key)));
    }

    boolean catalogMode() {
        return catalog != null;
    }

    private static String bindingId(Key key) {
        return key.validity() + ":" + key.uid() + ":" + key.mailbox();
    }

    void identify(Key key, String emailId, char separator) throws IOException {
        identities.put(key, emailId == null ? "uid:" + bindingId(key) : "email:" + emailId);
        var segments =
                separator == 0
                        ? List.of(key.mailbox())
                        : List.of(
                                key.mailbox().split(Pattern.quote(String.valueOf(separator)), -1));
        directories.put(key, catalog.directory(segments));
    }

    void complete(boolean wholeAccount) throws SQLException, IOException {
        if (catalog != null)
            catalog.finish(wholeAccount, wholeAccount || scannedEntirePreviousScope());
    }

    // A restricted folder set cannot prove the disappearance of old out-of-scope bindings.
    private final java.util.Set<String> scannedMailboxes = new java.util.HashSet<>();

    void scanned(String mailbox) {
        scannedMailboxes.add(mailbox);
    }

    private boolean scannedEntirePreviousScope() {
        return catalog.knownEntries().stream()
                .filter(e -> e.present() == 1)
                .allMatch(e -> scannedMailboxes.contains(e.box().split(":", 3)[2]));
    }

    void removed(Key key, boolean wholeAccount) throws SQLException {
        if (catalog != null)
            catalog.removedBinding(identities.get(key), bindingId(key), wholeAccount);
    }

    record Key(String mailbox, long validity, long uid) {}

    private record LocalFile(String path, ArchiveFolder.Stamp stamp) {}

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

    boolean contains(Key key) throws SQLException {
        if (catalog != null) return catalog.reuse(identities.get(key),bindingId(key),directories.get(key));
        return binding(key) != null;
    }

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

    record Fingerprint(long bytes, String sha256) {}

    static Fingerprint fingerprint(InputStream input) throws IOException {
        var digest = newDigest();
        long size = copy(new DigestInputStream(input, digest), OutputStream.nullOutputStream());
        return new Fingerprint(size, HexFormat.of().formatHex(digest.digest()));
    }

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

    private static Path availableName(Path directory, String hash) {
        Path path = directory.resolve(hash + ".eml");
        for (int suffix = 2; Files.exists(path, LinkOption.NOFOLLOW_LINKS); suffix++) {
            path = directory.resolve(hash + "-" + suffix + ".eml");
        }
        return path;
    }

    static String name(String input) {
        String safe = input.replaceAll("[^a-zA-Z0-9@._-]+", "_").replaceAll("^[.]+", "");
        return safe.isEmpty() ? "Ordner" : safe.substring(0, Math.min(safe.length(), 48));
    }

    static String sha256(byte[] input) {
        return HexFormat.of().formatHex(newDigest().digest(input));
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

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

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("IMAP-Abruf abgebrochen.");
        }
    }
}
