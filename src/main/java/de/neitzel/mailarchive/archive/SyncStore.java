package de.neitzel.mailarchive.archive;

import static java.nio.file.StandardOpenOption.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Durable file placements shared by both transports. All paths are relative to one account. */
final class SyncStore {
    /** SQL used for status SQL in the archive catalog. */
    static final String STATUS_SQL =
            """
            coalesce((SELECT CASE WHEN max(r.present)=1 THEN 'Lokal und auf dem Server'
              WHEN min(r.present)=0 THEN 'Nur lokal · nicht mehr auf dem Server'
              ELSE 'Im abgeglichenen Bereich nicht mehr gefunden' END
              || ' · ' || datetime(max(r.checked),'unixepoch','localtime')
              FROM remote_file r JOIN accounts a ON a.id=r.owner AND a.active=r.source
              WHERE r.owner=m.owner AND r.hash=m.hash
              HAVING count(*)>0),'Serverstatus unbekannt')
            """;

    /**
     * Creates the SQLite tables that retain server bindings and their local file fingerprints.
     *
     * @param c open database connection
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    static void schema(Connection c) throws SQLException {
        try (var s = c.createStatement()) {
            s.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS remote_file(owner INTEGER NOT NULL,source TEXT NOT NULL,
                    object TEXT NOT NULL,box TEXT NOT NULL,path TEXT NOT NULL,hash TEXT NOT NULL,
                    size INTEGER NOT NULL,modified TEXT NOT NULL,present INTEGER NOT NULL,checked INTEGER NOT NULL,
                    PRIMARY KEY(owner,source,object,box,path))\
                    """);
            s.executeUpdate(
                    "CREATE INDEX IF NOT EXISTS remote_content ON remote_file(owner,hash,source)");
            s.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS placement(owner INTEGER NOT NULL,path TEXT NOT NULL,
                    hash TEXT NOT NULL,origin TEXT NOT NULL, PRIMARY KEY(owner,path))\
                    """);
            s.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS observed_file(owner INTEGER,path TEXT,hash TEXT,first_seen INTEGER,
                    origin TEXT NOT NULL,PRIMARY KEY(owner,path,hash))\
                    """);
            s.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS jmap_state(source TEXT PRIMARY KEY, email TEXT,"
                            + " mailbox TEXT)");
            s.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS jmap_object(source TEXT,kind TEXT,id TEXT,data TEXT"
                            + " NOT NULL,PRIMARY KEY(source,kind,id))");
        }
    }

    /**
     * Persisted association between a remote object, mailbox and verified archive file.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @param path location of the file or archive entry
     * @param hash stored content digest
     * @param size byte size used for file verification
     * @param modified last observed modification timestamp
     * @param present observed server-presence flag
     */
    record Entry(
            String object,
            String box,
            String path,
            String hash,
            long size,
            String modified,
            int present) {}

    /**
     * Mailbox membership observed for a locally stored server object.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @param path location of the file or archive entry
     */
    record Member(String object, String box, String path) {}

    /**
     * Local message copy and digest verified before installing a server binding.
     *
     * @param file file accessed by the operation
     * @param fingerprint content signature used to verify the local copy
     */
    record Payload(Path file, ImapArchive.Fingerprint fingerprint) implements AutoCloseable {
        /** {@inheritDoc} */
        @Override
        public void close() throws IOException {
            Files.deleteIfExists(file);
        }
    }

    /** Search index for the active mail archive. */
    final ArchiveIndex index;
    /** SQLite connection used to update this archive catalog. */
    final Connection db;
    /** Input location, object or synchronization source. */
    final String source;
    /** Mail synchronization protocol to use. */
    private final String protocol;
    /** Previously recorded state or navigation action. */
    private final List<Entry> previous = new ArrayList<>();
    /** Lookup of by object maintained by sync store. */
    private final Map<String, List<Entry>> byObject = new HashMap<>();
    /** Objects encountered during traversal. */
    private final Set<Member> seen = new HashSet<>();

    /**
     * Initializes the sync store with the supplied index.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param db database connection or fixture catalog
     * @param source serialized source identifier or input text
     * @param protocol mail synchronization protocol to use
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    SyncStore(ArchiveIndex index, Connection db, String source, String protocol)
            throws SQLException {
        this.index = index;
        this.db = db;
        this.source = source;
        this.protocol = protocol;
        try (var p =
                db.prepareStatement(
                        "SELECT object,box,path,hash,size,modified,present FROM remote_file WHERE"
                                + " owner=? AND source=?")) {
            p.setLong(1, index.getOwner());
            p.setString(2, source);
            try (var r = p.executeQuery()) {
                while (r.next()) {
                    var e =
                            new Entry(
                                    r.getString(1),
                                    r.getString(2),
                                    r.getString(3),
                                    r.getString(4),
                                    r.getLong(5),
                                    r.getString(6),
                                    r.getInt(7));
                    previous.add(e);
                    byObject.computeIfAbsent(e.object(), unused -> new ArrayList<>()).add(e);
                }
            }
        }
    }

    /**
     * Reads the catalog's previously observed remote bindings for this source.
     *
     * @return the catalog's previously observed remote bindings for this source
     */
    List<Entry> knownEntries() {
        return List.copyOf(previous);
    }

    /**
     * Reads all local placements associated with the remote object.
     *
     * @param object object identifier or JSON object being processed
     * @return all local placements associated with the remote object
     */
    List<Entry> entries(String object) {
        return byObject.getOrDefault(object, List.of());
    }

    /**
     * Checks that the recorded location still identifies a reusable local file.
     *
     * @param e stored remote-object binding
     * @return true if the observed contents still match the stored reference
     */
    boolean valid(Entry e) {
        try {
            var stamp = ArchiveFolder.Stamp.read(index.getArchive().message(e.path()));
            return stamp.size() == e.size() && stamp.modified().toString().equals(e.modified());
        } catch (IOException missing) {
            return false;
        }
    }

    /**
     * Compares the archived message against its recorded fingerprint.
     *
     * @param e stored remote-object binding
     * @param server byte count and digest of the payload received from the server
     * @return true if the observed contents still match the stored reference
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    boolean verifies(Entry e, ImapArchive.Fingerprint server) throws IOException {
        if (!valid(e) || server.bytes() != e.size() || !server.sha256().equals(e.hash()))
            return false;
        var path = index.getArchive().message(e.path());
        var before =
                Files.readAttributes(
                        path,
                        java.nio.file.attribute.BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
        try (var channel = FileChannel.open(path, READ, LinkOption.NOFOLLOW_LINKS)) {
            if (!server.equals(
                    ImapArchive.fingerprint(java.nio.channels.Channels.newInputStream(channel))))
                return false;
            channel.force(true);
            var after =
                    Files.readAttributes(
                            index.getArchive().message(e.path()),
                            java.nio.file.attribute.BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
            return Objects.equals(before.fileKey(), after.fileKey()) && valid(e);
        }
    }

    /**
     * Stores a downloaded message payload with its verified fingerprint.
     *
     * @param raw unmodified bytes or text from the source
     * @param expected expected state or content used for verification
     * @return temporary downloaded file and its verified digest
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    Payload download(InputStream raw, long expected) throws IOException {
        var temp = Files.createTempFile(index.getArchive().root(), ".mailarchive-", ".part");
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            long count;
            try (var stream = new java.security.DigestInputStream(raw, digest);
                    var channel = FileChannel.open(temp, WRITE)) {
                count = stream.transferTo(java.nio.channels.Channels.newOutputStream(channel));
                channel.force(true);
            }
            if (expected < 0 || count != expected)
                throw new IOException("Unvollständige Servernachricht.");
            return new Payload(
                    temp,
                    new ImapArchive.Fingerprint(count, HexFormat.of().formatHex(digest.digest())));
        } catch (Exception problem) {
            Files.deleteIfExists(temp);
            if (problem instanceof IOException io) throw io;
            throw new IOException(problem);
        }
    }

    /**
     * Resolves mailbox path segments under the archive root and validates the resulting local directory.
     *
     * @param segments mailbox or archive path components
     * @return archive-relative directory key for the resolved mailbox hierarchy
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    String directory(List<String> segments) throws IOException {
        Path parent = index.getArchive().root();
        if (!parent.toRealPath().equals(parent))
            throw new IOException("Archivwurzel hat sich geändert.");
        for (String segment : segments) {
            String name = segment;
            if (!segment.matches("[\\p{L}\\p{N}_@-][\\p{L}\\p{N}\\p{M} ._@-]{0,79}")
                    || segment.endsWith(".")
                    || segment.endsWith(" ")
                    || segment.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
                name =
                        ImapArchive.name(segment)
                                + "~"
                                + ImapArchive.sha256(
                                                segment.getBytes(
                                                        java.nio.charset.StandardCharsets.UTF_8))
                                        .substring(0, 12);
            }
            var target = parent.resolve(name);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && !target.toRealPath().getFileName().toString().equals(name)) {
                name =
                        ImapArchive.name(segment)
                                + "~"
                                + ImapArchive.sha256(
                                                segment.getBytes(
                                                        java.nio.charset.StandardCharsets.UTF_8))
                                        .substring(0, 12);
            }
            parent = ImapArchive.directory(parent, name);
        }
        return index.getArchive().key(parent);
    }

    /**
     * Records a mailbox membership encountered in the current scan.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void observeMembership(String object, String box) throws SQLException {
        for (var e : entries(object)) {
            if (e.box().equals(box)) {
                touch(e, 1);
                seen.add(new Member(object, box, e.path()));
            }
        }
    }

    /**
     * Looks for an existing verified file in the required mailbox placement.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @param directory filesystem directory on which the operation acts
     * @return true when an existing matching archive placement was verified and reused
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    boolean reuse(String object, String box, String directory) throws SQLException {
        for (var e : entries(object)) {
            if (e.box().equals(box) && parent(e.path()).equals(directory) && valid(e)) {
                touch(e, 1);
                seen.add(new Member(object, box, e.path()));
                return true;
            }
        }
        return false;
    }

    /**
     * Extracts the parent folder key of a stored slash-separated path.
     *
     * @param path location of the file or archive entry
     * @return the parent folder key of a stored slash-separated path
     */
    private static String parent(String path) {
        int pos = path.lastIndexOf('/');
        return pos < 0 ? "" : path.substring(0, pos);
    }

    /**
     * Places a verified message under the archive root and records the remote binding.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @param directory filesystem directory on which the operation acts
     * @param verifiedFile local copy with a verified content digest
     * @param bytes raw message or resource bytes
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void place(
            String object,
            String box,
            String directory,
            Path verifiedFile,
            ImapArchive.Fingerprint bytes)
            throws IOException, SQLException {
        var archive = index.getArchive();
        var dir = archive.root().resolve(directory);
        if (!dir.toRealPath().equals(dir)) throw new IOException("Zielordner hat sich geändert.");
        Path path = dir.resolve(bytes.sha256() + ".eml");
        // Prefer a verified existing EML already in the required local folder.
        try (var p =
                db.prepareStatement(
                        "SELECT path FROM mail WHERE owner=? AND folder=? AND hash=? ORDER BY"
                                + " path")) {
            p.setLong(1, index.getOwner());
            p.setString(2, directory);
            p.setString(3, bytes.sha256());
            try (var rows = p.executeQuery()) {
                while (rows.next()) {
                    Path candidate = archive.root().resolve(rows.getString(1));
                    if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
                    try (var in = Files.newInputStream(archive.message(rows.getString(1)))) {
                        if (bytes.equals(ImapArchive.fingerprint(in))) {
                            path = candidate;
                            break;
                        }
                    }
                }
            }
        }
        // Recover an already published file, including a publication interrupted before binding.
        for (int suffix = 2; Files.exists(path, LinkOption.NOFOLLOW_LINKS); suffix++) {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                try (var in = Files.newInputStream(archive.message(archive.key(path)))) {
                    if (bytes.equals(ImapArchive.fingerprint(in))) break;
                }
            }
            path = dir.resolve(bytes.sha256() + "-" + suffix + ".eml");
        }
        String key = archive.key(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            // Record ownership before publishing. Only owned paths are candidates for a move.
            try (var p =
                    db.prepareStatement(
                            "INSERT INTO placement VALUES(?,?,?,?) ON CONFLICT(owner,path) DO"
                                    + " UPDATE SET hash=excluded.hash,origin=excluded.origin")) {
                p.setLong(1, index.getOwner());
                p.setString(2, key);
                p.setString(3, bytes.sha256());
                p.setString(4, protocol);
                p.executeUpdate();
            }
            try (var input = Files.newInputStream(verifiedFile);
                    var part = download(input, bytes.bytes())) {
                if (!bytes.equals(part.fingerprint()))
                    throw new IOException("Quelldatei wurde geändert.");
                try {
                    Files.createLink(path, part.file());
                } catch (FileAlreadyExistsException collision) {
                    throw collision;
                } catch (UnsupportedOperationException | FileSystemException unsupportedLink) {
                    Files.move(part.file(), path);
                }
            }
        }
        var stamp = ArchiveFolder.Stamp.read(archive.message(key));
        var e =
                new Entry(
                        object,
                        box,
                        key,
                        bytes.sha256(),
                        bytes.bytes(),
                        stamp.modified().toString(),
                        1);
        try (var p =
                db.prepareStatement(
                        "INSERT OR REPLACE INTO remote_file VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            p.setLong(1, index.getOwner());
            p.setString(2, source);
            p.setString(3, object);
            p.setString(4, box);
            p.setString(5, key);
            p.setString(6, e.hash());
            p.setLong(7, e.size());
            p.setString(8, e.modified());
            p.setInt(9, 1);
            p.setLong(10, Instant.now().getEpochSecond());
            p.executeUpdate();
        }
        seen.add(new Member(object, box, key));
    }

    /**
     * Updates the binding after its mailbox membership disappears from the scan.
     *
     * @param object object identifier or JSON object being processed
     * @param box remote mailbox binding
     * @param wholeAccount whether the inventory covers the entire remote account
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void removedBinding(String object, String box, boolean wholeAccount) throws SQLException {
        for (var e : entries(object)) if (e.box().equals(box)) touch(e, wholeAccount ? 0 : -1);
    }

    /**
     * Marks the object's retained bindings as removed on the server.
     *
     * @param object object identifier or JSON object being processed
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    void deleted(String object) throws SQLException {
        try (var p =
                db.prepareStatement(
                        "UPDATE remote_file SET present=0,checked=? WHERE owner=? AND source=? AND"
                                + " object=?")) {
            p.setLong(1, Instant.now().getEpochSecond());
            p.setLong(2, index.getOwner());
            p.setString(3, source);
            p.setString(4, object);
            p.executeUpdate();
        }
    }

    /**
     * Writes the latest presence state and observation time for one binding.
     *
     * @param e stored remote-object binding
     * @param state state captured for subsequent processing
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private void touch(Entry e, int state) throws SQLException {
        try (var p =
                db.prepareStatement(
                        "UPDATE remote_file SET present=?,checked=? WHERE owner=? AND source=? AND"
                                + " object=? AND box=? AND path=?")) {
            p.setInt(1, state);
            p.setLong(2, Instant.now().getEpochSecond());
            p.setLong(3, index.getOwner());
            p.setString(4, source);
            p.setString(5, e.object());
            p.setString(6, e.box());
            p.setString(7, e.path());
            p.executeUpdate();
        }
    }

    /**
     * Commits the membership reconciliation for the completed scan.
     *
     * @param complete whether observations cover the complete requested scope
     * @param trackMoves whether to follow placements across mailboxes
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    void finish(boolean complete, boolean trackMoves) throws SQLException, IOException {
        var seenObjects = new HashSet<String>();
        for (var member : seen) seenObjects.add(member.object());
        db.setAutoCommit(false);
        try {
            for (var old : previous) {
                if (seen.contains(new Member(old.object(), old.box(), old.path()))) continue;
                if (old.present() != 0) touch(old, complete ? 0 : -1);
                if (trackMoves && old.present() == 1 && seenObjects.contains(old.object())) {
                    removeMovedPlacement(old);
                }
            }
            db.commit();
        } finally {
            db.rollback();
            db.setAutoCommit(true);
        }
    }

    /**
     * Removes the obsolete placement after a mailbox move has been reconciled.
     *
     * @param old previous archive placement being reconciled
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    private void removeMovedPlacement(Entry old) throws SQLException, IOException {
        try (var p =
                db.prepareStatement(
                        """
                        SELECT path,box FROM remote_file WHERE owner=? AND source=? AND object=? AND present=1 AND hash=? AND path<>?
                        AND EXISTS (SELECT 1 FROM placement WHERE owner=? AND path=? AND hash=?)
                        AND NOT EXISTS (SELECT 1 FROM remote_file WHERE owner=? AND path=? AND (present=1 OR source<>? OR object<>?))\
                        """)) {
            p.setLong(1, index.getOwner());
            p.setString(2, source);
            p.setString(3, old.object());
            p.setString(4, old.hash());
            p.setString(5, old.path());
            p.setLong(6, index.getOwner());
            p.setString(7, old.path());
            p.setString(8, old.hash());
            p.setLong(9, index.getOwner());
            p.setString(10, old.path());
            p.setString(11, source);
            p.setString(12, old.object());
            try (var r = p.executeQuery()) {
                if (!valid(old)) return;
                while (r.next()) {
                    if (!seen.contains(new Member(old.object(), r.getString(2), r.getString(1))))
                        continue;
                    var bytes = new ImapArchive.Fingerprint(old.size(), old.hash());
                    try (var in =
                            Files.newInputStream(index.getArchive().message(r.getString(1)))) {
                        if (bytes.equals(ImapArchive.fingerprint(in)) && verifies(old, bytes))
                            Files.delete(index.getArchive().message(old.path()));
                        return;
                    }
                }
            }
        }
    }
}
