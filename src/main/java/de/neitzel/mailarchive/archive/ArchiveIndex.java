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

/** Maintains the SQLite full-text index, scan inventory and scoped search of archived EML files. */
public final class ArchiveIndex {
    /** Compiled pattern for matching words in archive index. */
    private static final Pattern WORDS = Pattern.compile("\\S+", Pattern.UNICODE_CHARACTER_CLASS);
    /** Schema used by archive index. */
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
    /** SQL used for upsert in the archive catalog. */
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

    /** Archive session or root being accessed. */
    @Getter private final ArchiveFolder archive;
    /** Account ID used to scope indexed messages, or zero for a standalone local archive. */
    @Getter private final long owner;
    /** SQLite catalog or index backing the operation. */
    @Getter private final Path database;
    /** Component that decodes the archived document. */
    private final MessageReader reader;

    /**
     * Initializes the archive index with the supplied archive.
     *
     * @param archive validated root containing the archived EML messages
     * @param database SQLite catalog or index backing the operation
     * @param reader component that parses or displays the document
     * @param owner numeric account identifier assigned to the indexed row
     */
    ArchiveIndex(ArchiveFolder archive, Path database, MessageReader reader, long owner) {
        this.archive = archive;
        this.database = database;
        this.reader = reader;
        this.owner = owner;
    }

    /**
     * Initializes the index for the selected local EML archive.
     *
     * @param archive validated root containing the archived EML messages
     * @param cacheDirectory directory holding the per-user mail search index
     * @param reader component that parses or displays the document
     * @return search index for the active mail archive
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public static ArchiveIndex open(ArchiveFolder archive, Path cacheDirectory, MessageReader reader)
            throws IOException, SQLException {
        Files.createDirectories(cacheDirectory);
        // The schema version in the file name lets a newer application rebuild its own index.
        Path database = cacheDirectory.resolve("v1-" + cacheKey(archive.root()) + ".sqlite");
        var index = new ArchiveIndex(archive, database, reader, 0);
        index.initialize();
        return index;
    }

    /**
     * Creates or migrates the SQLite structures used for search and synchronization.
     *
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Counts of messages, unreadable files and folders observed by a scan.
     *
     * @param messages messages in the requested mailbox or result
     * @param unreadable number or state of files that could not be indexed
     * @param folders folder names or records in the current scope
     */
    public record ScanResult(int messages, int unreadable, List<String> folders) {
        /**
         * Captures the scan result state with a defensive copy of the supplied collection.
         *
         * @param messages messages in the requested mailbox or result
         * @param unreadable number or state of files that could not be indexed
         * @param folders folder names or records in the current scope
         */
        public ScanResult {
            folders = List.copyOf(folders);
        }
    }

    /**
     * Folder scope, query mode and text used to select matching messages.
     *
     * @param folder folder within the current archive or mailbox scope
     * @param input source text, stream or form data to consume
     * @param advanced whether to pass the search expression through in advanced mode
     * @param allAccounts whether to search across account roots
     */
    public record Criteria(String folder, String input, boolean advanced, boolean allAccounts) {
        /**
         * Initializes the criteria for archive index with the supplied folder.
         *
         * @param folder folder within the current archive or mailbox scope
         * @param input source text, stream or form data to consume
         * @param advanced whether to pass the search expression through in advanced mode
         */
        public Criteria(String folder, String input, boolean advanced) {
            this(folder, input, advanced, false);
        }
        /**
         * Initializes the criteria for archive index with the supplied folder.
         *
         * @param folder folder within the current archive or mailbox scope
         * @param input source text, stream or form data to consume
         * @param advanced whether to pass the search expression through in advanced mode
         * @param allAccounts whether to search across account roots
         */
        public Criteria {
            folder = folder == null ? "" : folder;
            input = input == null ? "" : input.strip();
            if (input.length() > 4_096) {
                throw new IllegalArgumentException("Die Suchanfrage ist zu lang.");
            }
        }

        /**
         * Passes advanced queries through and converts plain input into a literal full-text match expression.
         *
         * @return source text, stream or form data to consume
         */
        String match() {
            if (advanced) {
                return input;
            }
            return String.join(" ", WORDS.matcher(input).results()
                    .map(word -> "\"" + word.group().replace("\"", "\"\"") + "\"")
                    .toList());
        }
    }

    /** Indexed message column available to the sort expression. */
    public enum SortField {
        /** Date option in the sort field selection. */
        DATE("m.sent"),
        /** Subject option in the sort field selection. */
        SUBJECT("m.subject COLLATE NOCASE"),
        /** Sender option in the sort field selection. */
        SENDER("m.sender COLLATE NOCASE"),
        /** Recipient option in the sort field selection. */
        RECIPIENT("m.recipient COLLATE NOCASE");

        /** SQL statement executed against the local catalog. */
        private final String sql;

        /**
         * Initializes the sort field for archive index with the supplied SQL.
         *
         * @param sql SQL statement executed against the local catalog
         */
        SortField(String sql) {
            this.sql = sql;
        }
    }

    /**
     * Selected search column and sorting direction.
     *
     * @param field name or control for the value being accessed
     * @param ascending whether values are sorted in ascending order
     */
    public record Order(SortField field, boolean ascending) {}

    /**
     * Message row returned by the search index with its display and synchronization fields.
     *
     * @param path location of the file or archive entry
     * @param subject subject extracted from the message headers
     * @param sender sender extracted from the archived message
     * @param recipient message recipients from the envelope
     * @param sent timestamp reported by the message
     * @param snippet excerpt surrounding the search match
     * @param unreadable number or state of files that could not be indexed
     * @param owner numeric account identifier assigned to the indexed row
     * @param status processing outcome shown to the caller or view
     * @param origin source assigned to the indexed result
     */
    public record Hit(String path, String subject, String sender, String recipient,
                      Instant sent, String snippet, boolean unreadable, long owner, String status, String origin) {
        /**
         * Builds the result identity from the path and, in catalog mode, its owning account.
         *
         * @return the result identity from the path and, in catalog mode, its owning account
         */
        public String key() { return owner==0?path:owner+":"+path; }
    }

    /**
     * Page of matching messages with the total match count before pagination.
     *
     * @param total total number of matching entries before pagination
     * @param hits matching rows on this result page
     */
    public record Results(long total, List<Hit> hits) {
        /**
         * Captures the results state with a defensive copy of the supplied collection.
         *
         * @param total total number of matching entries before pagination
         * @param hits matching rows on this result page
         */
        public Results {
            hits = List.copyOf(hits);
        }
    }

    /**
     * The root row marks a completed scan, including a scan of an empty archive.
     *
     * @return the folder inventory published by the last completed scan
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Optional<List<String>> catalogFolders() throws SQLException {
        try (var connection = connect(false)) {
            return catalogFolders(connection);
        }
    }

    /**
     * Reads the folder inventory published by the last completed scan.
     *
     * @param connection open connection used by the operation
     * @return the folder inventory published by the last completed scan
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Checks whether the account's archive root needs local verification before retention.
     *
     * @param connection open connection used by the operation
     * @return true when the account's archive root needs local verification before retention
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the configured mail root no longer matches the selected account
     */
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

    /**
     * Rejects retention when the configured archive root cannot be verified.
     *
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the configured root changed or its inventory still needs verification
     */
    void checkRootForRetention() throws SQLException,IOException {
        try(var connection=connect(false)) {
            if(requiresVerification(connection))
                throw new IOException("Das neu zugeordnete Archiv muss zuerst vollständig geprüft werden.");
        }
    }

    /**
     * Prepares the local index for synchronization with the selected mail account.
     *
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the archive root cannot be accessed for synchronization
     */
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

    /**
     * Walks the mail root and publishes the updated index after a successful traversal.
     *
     * @param rebuild whether to reconstruct derived data even for unchanged files
     * @param progress callback receiving scan progress counts
     * @return counts of indexed messages, unreadable files and discovered folders
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Queries matching messages with the requested scope, sort order and pagination.
     *
     * @param criteria folder scope and search expression
     * @param order requested ordering of search results
     * @param offset number of preceding results to skip
     * @param limit maximum number of records to include
     * @return matching messages with their total count
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Looks up the synchronization state attached to an indexed local message.
     *
     * @param account numeric catalog account identifier used to scope database rows
     * @param path location of the file or archive entry
     * @return matching entry when present
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Binds the search text and folder constraints in SQL parameter order.
     *
     * @param statement prepared statement to bind or execute
     * @param match matched rule or search expression
     * @param folder folder within the current archive or mailbox scope
     * @return next available SQL parameter index
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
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

    /**
     * Locates the interprocess lock used to serialize imports for this archive.
     *
     * @return filesystem path of the lock file shared by concurrent importers
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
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

    /**
     * Opens the SQLite index using the requested transaction mode.
     *
     * @param writing whether the database connection will write changes
     * @return the SQLite index using the requested transaction mode
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    Connection connect(boolean writing) throws SQLException {
        var config = new SQLiteConfig();
        config.setBusyTimeout(5_000);
        if (writing) {
            config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        }
        return DriverManager.getConnection("jdbc:sqlite:" + database, config.toProperties());
    }

    /**
     * Derives a stable digest from the archive root for its per-user cache location.
     *
     * @param root directory that bounds the archive or fixture filesystem operation
     * @return stable lookup key used by the archive
     */
    private static String cacheKey(Path root) {
        try {
            byte[] path = root.toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Aborts the current scan when the worker thread has been interrupted.
     *
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    private static void checkScanCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("Indexierung abgebrochen.");
        }
    }

    /** Filesystem visitor that stages mail folders and changed EML rows during one scan. */
    private final class ArchiveScan extends SimpleFileVisitor<Path> {
        /** Whether to reconstruct derived data even for unchanged files. */
        private final boolean rebuild;
        /** Recipient of progress updates or saved reading position. */
        private final IntConsumer progress;
        /** Objects encountered during traversal. */
        private final PreparedStatement seen;
        /** Prepared lookup of the last recorded file stamp. */
        private final PreparedStatement prior;
        /** Prepared statement used to insert or refresh a catalog row. */
        private final PreparedStatement upsert;
        /** Folder within the current archive or mailbox scope. */
        private final PreparedStatement folder;
        /** Number of matching entries. */
        private int count;
        /** Count of messages that could not be parsed during the scan. */
        private int unreadable;

        /**
         * Initializes the archive scan for archive index with the supplied rebuild.
         *
         * @param rebuild whether to reconstruct derived data even for unchanged files
         * @param progress callback receiving scan progress counts
         * @param folder statement that records a visited mail folder in the index
         * @param seen objects encountered during traversal
         * @param prior lookup of the file stamp from the previous scan
         * @param upsert statement for inserting or updating indexed entries
         */
        private ArchiveScan(boolean rebuild, IntConsumer progress, PreparedStatement folder, PreparedStatement seen,
                            PreparedStatement prior, PreparedStatement upsert) {
            this.rebuild = rebuild;
            this.progress = progress;
            this.folder = folder;
            this.seen = seen;
            this.prior = prior;
            this.upsert = upsert;
        }

        /** {@inheritDoc} */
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

        /** {@inheritDoc} */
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

        /**
         * Reads and indexes the EML file when its stored stamp can no longer be reused.
         *
         * @param key lookup key within the current collection or archive
         * @param stamp file size and modification time used for change detection
         * @throws SQLException if the archive catalog cannot execute the database operation
         * @throws IOException if reading the message fails or its file stamp changes during indexing
         */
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

    /** Wraps a database failure for propagation through filesystem traversal. */
    private static final class ScanFailure extends IOException {
        /** Database failure captured while visiting archive files. */
        private final SQLException sqlException;

        /**
         * Initializes the scan failure for archive index with the supplied failure.
         *
         * @param failure error to report or callback receiving a failure
         */
        private ScanFailure(SQLException failure) {
            super(failure);
            sqlException = failure;
        }
    }
}
