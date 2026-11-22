package de.neitzel.mailarchive.archive;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

public record ArchiveDatabase(Path file) {
    private static final int APPLICATION = 0x4d41494c;
    private static final Gson JSON = new Gson();

    public record Account(long id, String name, Path root) {
        @Override
        public String toString() {
            return name;
        }
    }

    public record Profile(
            String protocol,
            String endpoint,
            String user,
            String remoteAccount,
            int port,
            String security,
            List<String> folders,
            int days) {
        public Profile {
            folders = List.copyOf(folders);
            if (days < 0) throw new IllegalArgumentException("Ungültige Frist.");
        }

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

        public ImapImport.Settings imap() {
            return new ImapImport.Settings(
                    endpoint, port, ImapImport.Security.valueOf(security), user, folders, days);
        }

        String identity() {
            return JSON.toJson(List.of(protocol, endpoint, user, remoteAccount, port, security));
        }
    }

    public record Source(String id, Profile profile) {}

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

    private Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + file);
    }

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

    public Account register(String name, Path directory) throws IOException, SQLException {
        return locate(0, name, directory);
    }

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

    public ArchiveIndex index(Account account, MessageReader reader) throws SQLException {
        var index = new ArchiveIndex(new ArchiveFolder(account.root()), file, reader, account.id());
        index.initialize();
        return index;
    }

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
