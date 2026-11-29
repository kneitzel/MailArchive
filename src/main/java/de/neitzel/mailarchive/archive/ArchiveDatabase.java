package de.neitzel.mailarchive.archive;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * SQLite catalog that associates local mail roots with accounts and their synchronization profiles.
 *
 * @param file file accessed by the operation
 */
public record ArchiveDatabase(Path file) {
    /** Identifier used to recognize archive database data. */
    private static final int APPLICATION = 0x4d41494c;
    /** JSON codec used for the persisted or exchanged archive data. */
    private static final Gson JSON = new Gson();

    /**
     * Registered account and the local root containing its archived messages.
     *
     * @param id identifier used to look up the corresponding record
     * @param name name used to register, select or present the item
     * @param root directory that bounds the archive or fixture filesystem operation
     */
    public record Account(long id, String name, Path root) {
        /** {@inheritDoc} */
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Persisted server connection settings and the mailbox scope and age policy for synchronization.
     *
     * @param protocol mail synchronization protocol to use
     * @param endpoint IMAP server hostname or HTTPS URL of the JMAP session resource
     * @param user login name for the server connection
     * @param remoteAccount identifier of the remote account used for synchronization
     * @param port IMAP server port, or zero for JMAP, which uses the endpoint URL
     * @param security IMAP transport mode (TLS or STARTTLS) or JMAP HTTP authentication scheme (Basic or Bearer)
     * @param folders folder names or records in the current scope
     * @param days retention interval in days
     */
    public record Profile(
            String protocol,
            String endpoint,
            String user,
            String remoteAccount,
            int port,
            String security,
            List<String> folders,
            int days) {
        /**
         * Captures the connection profile with a defensive copy of its folder selection.
         *
         * @param protocol mail synchronization protocol to use
         * @param endpoint IMAP server hostname or HTTPS URL of the JMAP session resource
         * @param user login name for the server connection
         * @param remoteAccount identifier of the remote account used for synchronization
         * @param port IMAP server port, or zero for JMAP, which uses the endpoint URL
         * @param security IMAP transport mode (TLS or STARTTLS) or JMAP HTTP authentication scheme (Basic or Bearer)
         * @param folders folder names or records in the current scope
         * @param days retention interval in days
         */
        public Profile {
            folders = List.copyOf(folders);
            if (days < 0) throw new IllegalArgumentException("Ungültige Frist.");
        }

        /**
         * Converts between persisted IMAP profile data and the importer settings.
         *
         * @param settings configuration values used for the operation
         * @return connection profile with the requested protocol settings
         */
        public static Profile imap(ImapImport.Settings settings) {
            return new Profile(
                    "IMAP",
                    settings.host(),
                    settings.user(),
                    "",
                    settings.port(),
                    settings.security().name(),
                    settings.folders(),
                    settings.retentionDays());
        }

        /**
         * Converts between persisted IMAP profile data and the importer settings.
         *
         * @return connection, mailbox and retention settings
         */
        public ImapImport.Settings imap() {
            return new ImapImport.Settings(
                    endpoint, port, ImapImport.Security.valueOf(security), user, folders, days);
        }

        /**
         * Serializes the protocol, endpoint, login, remote account, port and security mode as the stable source key.
         *
         * @return stable lookup key used by the archive
         */
        String identity() {
            return JSON.toJson(List.of(protocol, endpoint, user, remoteAccount, port, security));
        }
    }

    /**
     * Catalog identifier of a configured synchronization profile.
     *
     * @param id identifier used to look up the corresponding record
     * @param profile server settings and synchronization scope for the account
     */
    public record Source(String id, Profile profile) {}

    /**
     * Opens the selected SQLite catalog, creating its schema when requested.
     *
     * @param file file accessed by the operation
     * @param create whether to create a missing catalog or storage object
     * @return database connection or fixture catalog
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the file cannot be opened, created or recognized as this application's catalog
     */
    public static ArchiveDatabase open(Path file, boolean create) throws SQLException, IOException {
        if (create) Files.createFile(file);
        var db = new ArchiveDatabase(file.toRealPath());
        try (var c = db.connect();
                var sql = c.createStatement()) {
            if (create) {
                c.setAutoCommit(false);
                sql.execute("PRAGMA application_id=" + APPLICATION);
                sql.execute("PRAGMA user_version=2");
                sql.execute(
                        "CREATE TABLE accounts(id INTEGER PRIMARY KEY, name TEXT NOT NULL, root"
                            + " TEXT UNIQUE NOT NULL, active TEXT, needs_verify INTEGER NOT NULL"
                            + " DEFAULT 1)");
                sql.execute(
                        "CREATE TABLE sources(id TEXT PRIMARY KEY, owner INTEGER NOT NULL, identity"
                            + " TEXT NOT NULL, profile TEXT NOT NULL, UNIQUE(owner,identity))");
                c.commit();
            } else {
                try (var r = sql.executeQuery("PRAGMA application_id")) {
                    if (r.getInt(1) != APPLICATION)
                        throw new IOException("Keine MailArchive-Datenbank.");
                }
                int version;
                try (var r = sql.executeQuery("PRAGMA user_version")) {
                    version = r.getInt(1);
                }
                if (version == 1) {
                    c.setAutoCommit(false);
                    sql.execute(
                            "ALTER TABLE accounts ADD COLUMN needs_verify INTEGER NOT NULL DEFAULT"
                                + " 1");
                    sql.execute("PRAGMA user_version=2");
                    c.commit();
                } else if (version != 2) throw new IOException("Unbekannte Datenbankversion.");
            }
        }
        return db;
    }

    /**
     * Opens a SQLite connection with the catalog's transaction and busy-timeout settings.
     *
     * @return SQLite connection owned and closed by the caller
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + file);
    }

    /**
     * Reads the configured mail accounts available in this catalog.
     *
     * @return the configured mail accounts available in this catalog
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public List<Account> accounts() throws SQLException {
        try (var c = connect();
                var s = c.createStatement();
                var r = s.executeQuery("SELECT id,name,root FROM accounts ORDER BY id")) {
            var result = new ArrayList<Account>();
            while (r.next())
                result.add(new Account(r.getLong(1), r.getString(2), Path.of(r.getString(3))));
            return List.copyOf(result);
        }
    }

    /**
     * Registers a new account with a local mail directory.
     *
     * @param name name used to register, select or present the item
     * @param directory filesystem directory on which the operation acts
     * @return registered account and its local archive root
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Account register(String name, Path directory) throws IOException, SQLException {
        return locate(0, name, directory);
    }

    /**
     * Associates the account with its canonical local directory after checking placement constraints.
     *
     * @param id identifier used to look up the corresponding record
     * @param name name used to register, select or present the item
     * @param directory filesystem directory on which the operation acts
     * @return registered account and its local archive root
     * @throws IOException if the path is invalid, resolves outside the portable archive or overlaps another account root
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Account locate(long id, String name, Path directory) throws IOException, SQLException {
        var root = directory.toRealPath();
        if (!Files.isDirectory(root) || name.isBlank())
            throw new IOException("Name und EML-Verzeichnis angeben.");
        try (var c = connect();
                var s = c.createStatement()) {
            s.execute("BEGIN IMMEDIATE");
            try (var r = s.executeQuery("SELECT id,root FROM accounts")) {
                while (r.next()) {
                    var other = Path.of(r.getString(2));
                    if (r.getLong(1) != id && (other.startsWith(root) || root.startsWith(other)))
                        throw new IOException(
                                "EML-Verzeichnisse der Konten dürfen sich nicht überschneiden.");
                }
            }
            String query =
                    id == 0
                            ? "INSERT INTO accounts(name,root) VALUES (?,?)"
                            : "UPDATE accounts SET name=?,root=?,needs_verify=1 WHERE id=?";
            try (var p = c.prepareStatement(query)) {
                p.setString(1, name.strip());
                p.setString(2, root.toString());
                if (id != 0) p.setLong(3, id);
                if (p.executeUpdate() != 1) throw new SQLException("Unbekanntes Konto.");
            }
            if (id == 0)
                try (var r = s.executeQuery("SELECT last_insert_rowid()")) {
                    id = r.getLong(1);
                }
            s.execute("COMMIT");
        }
        return new Account(id, name.strip(), root);
    }

    /**
     * Initializes an index scoped to the account and its local EML files.
     *
     * @param account registered local mail account and its archive root
     * @param reader component that parses or displays the document
     * @return search index for the active mail archive
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public ArchiveIndex index(Account account, MessageReader reader) throws SQLException {
        var index = new ArchiveIndex(new ArchiveFolder(account.root()), file, reader, account.id());
        index.initialize();
        return index;
    }

    /**
     * Looks up the synchronization source currently selected for the account.
     *
     * @param account numeric catalog account identifier used to scope database rows
     * @return synchronization source and connection profile
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Source active(long account) throws SQLException {
        try (var c = connect();
                var p =
                        c.prepareStatement(
                                "SELECT s.id,s.profile FROM accounts a JOIN sources s ON"
                                    + " s.id=a.active AND s.owner=a.id WHERE a.id=?")) {
            p.setLong(1, account);
            try (var r = p.executeQuery()) {
                return r.next()
                        ? new Source(r.getString(1), JSON.fromJson(r.getString(2), Profile.class))
                        : null;
            }
        }
    }

    /**
     * Stores the connection profile and selects its source for subsequent synchronization.
     *
     * @param account numeric catalog account identifier used to scope database rows
     * @param profile server settings and synchronization scope for the account
     * @return synchronization source and connection profile
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Source configure(long account, Profile profile) throws SQLException {
        try (var c = connect()) {
            c.setAutoCommit(false);
            String id;
            try (var p =
                    c.prepareStatement(
                            "INSERT INTO sources VALUES (?,?,?,?) ON CONFLICT(owner,identity) DO"
                                + " UPDATE SET profile=excluded.profile RETURNING id")) {
                p.setString(1, UUID.randomUUID().toString());
                p.setLong(2, account);
                p.setString(3, profile.identity());
                p.setString(4, JSON.toJson(profile));
                try (var r = p.executeQuery()) {
                    id = r.getString(1);
                }
            }
            try (var p = c.prepareStatement("UPDATE accounts SET active=? WHERE id=?")) {
                p.setString(1, id);
                p.setLong(2, account);
                if (p.executeUpdate() != 1) throw new SQLException("Unbekanntes Konto.");
            }
            c.commit();
            return new Source(id, profile);
        }
    }
}
