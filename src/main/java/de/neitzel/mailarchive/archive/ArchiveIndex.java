package de.neitzel.mailarchive.archive;

import jakarta.mail.MessagingException;

import lombok.Getter;

import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

public final class ArchiveIndex {
    private static final Pattern WORDS = Pattern.compile("\\S+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS folder (owner INTEGER NOT NULL, path TEXT NOT NULL, parent"
            + " TEXT, PRIMARY KEY(owner,path)) WITHOUT ROWID",
        "CREATE INDEX IF NOT EXISTS folder_parent ON folder(owner,parent)",
        """
        CREATE TABLE IF NOT EXISTS mail (
            owner INTEGER NOT NULL, path TEXT NOT NULL, hash TEXT, folder TEXT NOT NULL, size INTEGER NOT NULL,
            modified TEXT NOT NULL, sent INTEGER, subject TEXT NOT NULL,
            sender TEXT NOT NULL, recipient TEXT NOT NULL, cc TEXT NOT NULL,
            body TEXT NOT NULL, unreadable INTEGER NOT NULL, UNIQUE(owner,path)
        )
        """,
        """
        CREATE INDEX IF NOT EXISTS mail_folder ON mail(owner,folder)
        """,
        """
        CREATE VIRTUAL TABLE IF NOT EXISTS mail_fts USING fts5(
            subject, sender, recipient, cc, body, content='mail', content_rowid='rowid'
        )
        """,
        """
        CREATE TRIGGER IF NOT EXISTS mail_ai AFTER INSERT ON mail BEGIN
            INSERT INTO mail_fts(rowid, subject, sender, recipient, cc, body)
            VALUES (new.rowid, new.subject, new.sender, new.recipient, new.cc, new.body);
        END
        """,
        """
        CREATE TRIGGER IF NOT EXISTS mail_ad AFTER DELETE ON mail BEGIN
            INSERT INTO mail_fts(mail_fts, rowid, subject, sender, recipient, cc, body)
            VALUES ('delete', old.rowid, old.subject, old.sender, old.recipient, old.cc, old.body);
        END
        """,
        """
        CREATE TRIGGER IF NOT EXISTS mail_au AFTER UPDATE ON mail BEGIN
            INSERT INTO mail_fts(mail_fts, rowid, subject, sender, recipient, cc, body)
            VALUES ('delete', old.rowid, old.subject, old.sender, old.recipient, old.cc, old.body);
            INSERT INTO mail_fts(rowid, subject, sender, recipient, cc, body)
            VALUES (new.rowid, new.subject, new.sender, new.recipient, new.cc, new.body);
        END
        """
    };
    private static final String UPSERT =
            """
            INSERT INTO mail(path, folder, size, modified, sent, subject, sender,
                             recipient, cc, body, unreadable, owner, hash)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(owner,path) DO UPDATE SET folder=excluded.folder, size=excluded.size,
                modified=excluded.modified, sent=excluded.sent, subject=excluded.subject,
                sender=excluded.sender, recipient=excluded.recipient, cc=excluded.cc,
                body=excluded.body, hash=excluded.hash, unreadable=excluded.unreadable
            """;

    @Getter private final ArchiveFolder archive;
    @Getter private final long owner;
    @Getter private final Path database;
    private final MessageReader reader;

    ArchiveIndex(ArchiveFolder archive, Path database, MessageReader reader, long owner) {
        this.archive = archive;
        this.database = database;
        this.reader = reader;
        this.owner = owner;
    }

    public static ArchiveIndex open(ArchiveFolder archive, Path cacheDirectory, MessageReader reader)
            throws IOException, SQLException {
        Files.createDirectories(cacheDirectory);
        // The schema version in the file name lets a newer application rebuild its own index.
        Path database = cacheDirectory.resolve("v1-" + cacheKey(archive.root()) + ".sqlite");
        var index = new ArchiveIndex(archive, database, reader, 0);
        index.initialize();
        return index;
    }

    void initialize() throws SQLException {
        try (var connection = connect(true); var sql = connection.createStatement()) {
            sql.execute("PRAGMA journal_mode=WAL");
            connection.setAutoCommit(false);
            // The old per-directory cache contains derived tables and separate IMAP bindings.
            try (var legacy =
                    sql.executeQuery(
                            "SELECT count(*) FROM pragma_table_info('mail') WHERE name='owner'")) {
                if (legacy.getInt(1) == 0) {
                    legacy.close();
                    sql.executeUpdate("DROP TABLE IF EXISTS mail");
                    sql.executeUpdate("DROP TABLE IF EXISTS mail_fts");
                    sql.executeUpdate("DROP TABLE IF EXISTS folder");
                }
            }
            for (String statement : SCHEMA) {
                sql.executeUpdate(statement);
            }
            SyncStore.schema(connection);
            connection.commit();
        }
    }

    public record ScanResult(int messages, int unreadable, List<String> folders) {
        public ScanResult {
            folders = List.copyOf(folders);
        }
    }

    public record Criteria(String folder, String input, boolean advanced, boolean allAccounts) {
        public Criteria(String folder, String input, boolean advanced) {
            this(folder, input, advanced, false);
        }
        public Criteria {
            folder = folder == null ? "" : folder;
            input = input == null ? "" : input.strip();
            if (input.length() > 4_096) {
                throw new IllegalArgumentException("Die Suchanfrage ist zu lang.");
            }
        }

        String match() {
            if (advanced) {
                return input;
            }
            return String.join(" ", WORDS.matcher(input).results()
                    .map(word -> "\"" + word.group().replace("\"", "\"\"") + "\"")
                    .toList());
        }
    }

    public enum SortField {
        DATE("m.sent"), SUBJECT("m.subject COLLATE NOCASE"),
        SENDER("m.sender COLLATE NOCASE"), RECIPIENT("m.recipient COLLATE NOCASE");

        private final String sql;

        SortField(String sql) {
            this.sql = sql;
        }
    }

    public record Order(SortField field, boolean ascending) {}

    public record Hit(String path, String subject, String sender, String recipient,
                      Instant sent, String snippet, boolean unreadable, long owner, String status, String origin) {
        public String key() { return owner==0?path:owner+":"+path; }
    }

    public record Results(long total, List<Hit> hits) {
        public Results {
            hits = List.copyOf(hits);
        }
    }

    /** The root row marks a completed scan, including a scan of an empty archive. */
    public Optional<List<String>> catalogFolders() throws SQLException {
        try (var connection = connect(false)) {
            return catalogFolders(connection);
        }
    }

    private Optional<List<String>> catalogFolders(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
                var rows =
                        statement.executeQuery(
                                "SELECT path FROM folder WHERE owner="
                                        + owner
                                        + " ORDER BY path")) {
            if (!rows.next() || !rows.getString(1).isEmpty()) {
                return Optional.empty();
            }
            var paths = new ArrayList<String>();
            while (rows.next()) {
                paths.add(rows.getString(1));
            }
            return Optional.of(List.copyOf(paths));
        }
    }

    private boolean requiresVerification(Connection connection) throws SQLException, IOException {
        if (owner == 0) return false;
        try (var query =
                connection.prepareStatement("SELECT root,needs_verify FROM accounts WHERE id=?")) {
            query.setLong(1, owner);
            try (var result = query.executeQuery()) {
                if (!result.next() || !archive.root().equals(Path.of(result.getString(1))))
                    throw new IOException(
                            "EML-Verzeichnis wurde neu zugeordnet. Konto erneut öffnen.");
                return result.getBoolean(2);
            }
        }
    }

    void checkRootForRetention() throws SQLException,IOException {
        try(var connection=connect(false)) {
            if(requiresVerification(connection))
                throw new IOException("Das neu zugeordnete Archiv muss zuerst vollständig geprüft werden.");
        }
    }

    void prepareSync() throws SQLException, IOException {
        boolean verify;
        try (var connection = connect(false)) {
            verify = requiresVerification(connection);
        }
        if (verify) scan(true, ignored -> {});
        if (!Files.isDirectory(archive.root())
                || !archive.root().equals(archive.root().toRealPath()))
            throw new IOException("Archivwurzel nicht verfügbar.");
    }

    public ScanResult scan(boolean rebuild, IntConsumer progress) throws IOException, SQLException {
        try (var connection = connect(true);
                var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            rebuild = requiresVerification(connection) || rebuild;
            sql.executeUpdate("CREATE TEMP TABLE seen (path TEXT PRIMARY KEY) WITHOUT ROWID");
            sql.executeUpdate("DELETE FROM folder WHERE owner=" + owner);
            try (var folder =
                            connection.prepareStatement(
                                    "INSERT INTO folder(path, parent, owner) VALUES (?, ?, "
                                            + owner
                                            + ")");
                    var seen = connection.prepareStatement("INSERT INTO seen(path) VALUES (?)");
                    var prior =
                            connection.prepareStatement(
                                    "SELECT size, modified, unreadable FROM mail WHERE owner="
                                            + owner
                                            + " AND path=?");
                    var upsert = connection.prepareStatement(UPSERT)) {
                var scan = new ArchiveScan(rebuild, progress, folder, seen, prior, upsert);
                try {
                    Files.walkFileTree(archive.root(), scan);
                } catch (ScanFailure failure) {
                    throw failure.sqlException;
                }
                checkScanCancelled();
                sql.executeUpdate(
                        "DELETE FROM mail WHERE owner="
                                + owner
                                + " AND path NOT IN (SELECT path FROM seen)");
                if (rebuild) {
                    sql.executeUpdate("INSERT INTO mail_fts(mail_fts) VALUES ('rebuild')");
                }
                var folders = catalogFolders(connection).orElseThrow(
                        () -> new IOException("Das Archivverzeichnis ist nicht verfügbar."));
                if (owner != 0)
                    sql.executeUpdate("UPDATE accounts SET needs_verify=0 WHERE id=" + owner);
                sql.executeUpdate(
                        """
                        INSERT OR IGNORE INTO observed_file(owner,path,hash,first_seen,origin)
                        SELECT m.owner,m.path,m.hash,unixepoch(),coalesce(p.origin,'lokal vorgefunden')
                        FROM mail m LEFT JOIN placement p ON p.owner=m.owner AND p.path=m.path AND p.hash=m.hash
                        WHERE m.hash IS NOT NULL AND m.owner=\
                        """
                                + owner);
                checkScanCancelled();
                connection.commit();
                return new ScanResult(scan.count, scan.unreadable, folders);
            }
        }
    }

    public Results search(Criteria criteria, List<Order> order, long offset, int limit) throws SQLException {
        if (offset < 0 || limit < 1 || limit > 250) {
            throw new IllegalArgumentException("Ungültige Ergebnisgrenze.");
        }
        String match = criteria.match();
        boolean searching = !match.isBlank();
        boolean scoped = !criteria.folder().isEmpty();
        String from =
                searching ? " FROM mail_fts JOIN mail m ON m.rowid=mail_fts.rowid" : " FROM mail m";
        String where = searching ? " WHERE mail_fts MATCH ?" : " WHERE 1=1";
        if (!criteria.allAccounts()) {
            where += " AND m.owner=" + owner;
        }
        if (scoped) {
            where += " AND (m.folder = ? OR substr(m.folder, 1, length(?) + 1) = ? || '/')";
        }
        var sorts = new ArrayList<String>();
        for (Order sort : order) {
            sorts.add(sort.field().sql + (sort.ascending() ? " ASC" : " DESC") + " NULLS LAST");
        }
        if (sorts.isEmpty()) {
            if (searching) {
                sorts.add("bm25(mail_fts)");
            }
            sorts.add("m.sent DESC NULLS LAST");
        }
        sorts.add("m.owner");
        sorts.add("m.path");
        String snippet = searching ? "snippet(mail_fts, -1, '', '', ' … ', 22)" : "''";
        try (var connection = connect(false)) {
            connection.setAutoCommit(false);
            long total;
            try (var count = connection.prepareStatement("SELECT count(*)" + from + where)) {
                bindScope(count, match, criteria.folder());
                try (var rows = count.executeQuery()) {
                    total = rows.getLong(1);
                }
            }
            var hits = new ArrayList<Hit>();
            String fields =
                    "SELECT m.path, m.subject, m.sender, m.recipient, m.sent, m.unreadable, ";
            String paging = " ORDER BY " + String.join(", ", sorts) + " LIMIT ? OFFSET ?";
            try (var query =
                    connection.prepareStatement(
                            fields
                                    + snippet
                                    + ", m.owner, "
                                    + (owner == 0 ? " 'Lokal' " : SyncStore.STATUS_SQL)
                                    + ", coalesce((SELECT origin FROM observed_file o WHERE"
                                    + " o.owner=m.owner AND o.path=m.path AND o.hash=m.hash),"
                                    + " 'lokal vorgefunden')"
                                    + from
                                    + where
                                    + paging)) {
                int next = bindScope(query, match, criteria.folder());
                query.setInt(next, limit);
                query.setLong(next + 1, offset);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        long epoch = rows.getLong(5);
                        Instant sent = rows.wasNull() ? null : Instant.ofEpochMilli(epoch);
                        hits.add(new Hit(rows.getString(1), rows.getString(2), rows.getString(3),
                                rows.getString(4), sent, rows.getString(7), rows.getBoolean(6), rows.getLong(8), rows.getString(9), rows.getString(10)));
                    }
                }
            }
            connection.commit();
            return new Results(total, hits);
        } catch (SQLException failure) {
            if (criteria.advanced() && searching) {
                String message = failure.getMessage();
                if (message != null
                        && (message.contains("fts5:")
                                || message.contains("no such column")
                                || message.contains("unterminated string"))) {
                    throw new IllegalArgumentException(
                            "Ungültige FTS5-Suche. Bitte Suchsyntax prüfen.", failure);
                }
            }
            throw failure;
        }
    }

    public Optional<String> serverStatus(long account, String path) throws SQLException {
        if (account == 0) return Optional.empty();
        try (var connection = connect(false);
                var query =
                        connection.prepareStatement(
                                "SELECT "
                                        + SyncStore.STATUS_SQL
                                        + " FROM mail m WHERE owner=? AND path=?")) {
            query.setLong(1, account);
            query.setString(2, path);
            try (var rows = query.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        }
    }

    private static int bindScope(PreparedStatement statement, String match, String folder)
            throws SQLException {
        int next = 1;
        if (!match.isBlank()) {
            statement.setString(next++, match);
        }
        if (!folder.isEmpty()) {
            for (int i = 0; i < 3; i++) {
                statement.setString(next++, folder);
            }
        }
        return next;
    }

    Path importLock() throws IOException {
        if(owner!=0) {
            var locks =
                    de.neitzel.core.config.ApplicationDirectories.configurationDirectory(
                                    "MailArchive")
                            .resolve("locks");
            Files.createDirectories(locks);
            return locks.resolve(cacheKey(archive.root())+".lock");
        }
        return database.resolveSibling(database.getFileName() + ".imap.lock");
    }

    Connection connect(boolean writing) throws SQLException {
        var config = new SQLiteConfig();
        config.setBusyTimeout(5_000);
        if (writing) {
            config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        }
        return DriverManager.getConnection("jdbc:sqlite:" + database, config.toProperties());
    }

    private static String cacheKey(Path root) {
        try {
            byte[] path = root.toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void checkScanCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("Indexierung abgebrochen.");
        }
    }

    private final class ArchiveScan extends SimpleFileVisitor<Path> {
        private final boolean rebuild;
        private final IntConsumer progress;
        private final PreparedStatement seen;
        private final PreparedStatement prior;
        private final PreparedStatement upsert;
        private final PreparedStatement folder;
        private int count;
        private int unreadable;

        private ArchiveScan(boolean rebuild, IntConsumer progress, PreparedStatement folder, PreparedStatement seen,
                            PreparedStatement prior, PreparedStatement upsert) {
            this.rebuild = rebuild;
            this.progress = progress;
            this.folder = folder;
            this.seen = seen;
            this.prior = prior;
            this.upsert = upsert;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
            checkScanCancelled();
            String path = archive.key(directory);
            try {
                folder.setString(1, path);
                folder.setString(2, path.isEmpty() ? null : archive.key(directory.getParent()));
                folder.executeUpdate();
            } catch (SQLException failure) {
                throw new ScanFailure(failure);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            checkScanCancelled();
            if (!attrs.isRegularFile() || !ArchiveFolder.isMessage(file)) {
                return FileVisitResult.CONTINUE;
            }
            String key = archive.key(file);
            var stamp = ArchiveFolder.Stamp.from(attrs);
            try {
                seen.setString(1, key);
                seen.executeUpdate();
                indexIfChanged(key, stamp);
            } catch (SQLException failure) {
                throw new ScanFailure(failure);
            }
            if (++count == 1 || count % 100 == 0) {
                progress.accept(count);
            }
            return FileVisitResult.CONTINUE;
        }

        private void indexIfChanged(String key, ArchiveFolder.Stamp stamp) throws SQLException, IOException {
            prior.setString(1, key);
            try (var rows = prior.executeQuery()) {
                if (!rebuild && rows.next() && rows.getLong(1) == stamp.size()
                        && rows.getString(2).equals(stamp.modified().toString()) && !rows.getBoolean(3)) {
                    return;
                }
            }

            MessageReader.IndexedMessage message;
            boolean failed = false;
            String hash = null;
            try {
                Path file = archive.message(key);
                try (var bytes = Files.newInputStream(file)) {
                    hash = ImapArchive.fingerprint(bytes).sha256();
                }
                message = reader.index(file);
                if (!stamp.equals(ArchiveFolder.Stamp.read(file))) {
                    throw new IOException("EML-Datei während des Lesens geändert.");
                }
            } catch (MessagingException | IOException | IllegalArgumentException unreadableFile) {
                checkScanCancelled();
                if(hash!=null) {
                    try {
                        if(!stamp.equals(ArchiveFolder.Stamp.read(archive.message(key)))) hash=null;
                    } catch(IOException unavailable) { hash=null; }
                }
                failed = true;
                unreadable++;
                var headers =
                        new MessageReader.Headers(
                                Path.of(key).getFileName().toString(), "", "", "", null);
                message = new MessageReader.IndexedMessage(headers, "");
            }
            var header = message.headers();
            int slash = key.lastIndexOf('/');
            upsert.setString(1, key);
            upsert.setString(2, slash < 0 ? "" : key.substring(0, slash));
            upsert.setLong(3, stamp.size());
            upsert.setString(4, stamp.modified().toString());
            if (header.sent() == null) {
                upsert.setNull(5, java.sql.Types.BIGINT);
            } else {
                upsert.setLong(5, header.sent().toEpochMilli());
            }
            upsert.setString(6, header.subject().isBlank() ? "(Ohne Betreff)" : header.subject());
            upsert.setString(7, header.sender());
            upsert.setString(8, header.recipient());
            upsert.setString(9, header.cc());
            upsert.setString(10, message.body());
            upsert.setBoolean(11, failed);
            upsert.setLong(12, owner);
            upsert.setString(13, hash);
            upsert.executeUpdate();
        }
    }

    private static final class ScanFailure extends IOException {
        private final SQLException sqlException;

        private ScanFailure(SQLException failure) {
            super(failure);
            sqlException = failure;
        }
    }
}
