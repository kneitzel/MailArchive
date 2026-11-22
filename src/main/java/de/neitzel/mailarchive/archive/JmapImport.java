package de.neitzel.mailarchive.archive;

import static de.neitzel.mailarchive.archive.JmapClient.*;

import com.google.gson.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

public final class JmapImport {
    private final Clock clock;

    public JmapImport() {
        this(Clock.systemUTC());
    }

    JmapImport(Clock clock) {
        this.clock = clock;
    }

    private static final List<String> EMAIL =
            List.of("id", "blobId", "mailboxIds", "receivedAt", "size");
    private static final List<String> BOX = List.of("id", "parentId", "name", "myRights");

    public record Result(ArchiveIndex.ScanResult scan, int downloaded, int deleted) {}

    private record Inventory(Map<String, JsonObject> items, String state) {}

    public Result run(
            ArchiveIndex index,
            ArchiveDatabase.Source source,
            String secret,
            Consumer<String> progress)
            throws Exception {
        try (var client = new JmapClient(source.profile(), secret)) {
            return run(index, source, client, progress);
        }
    }

    Result run(
            ArchiveIndex index,
            ArchiveDatabase.Source source,
            JmapClient client,
            Consumer<String> progress)
            throws Exception {
        try (var channel =
                        FileChannel.open(
                                index.importLock(),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = ImapArchive.lock(channel);
                var db = index.connect(true)) {
            index.prepareSync();
            if (!source.equals(new ArchiveDatabase(index.getDatabase()).active(index.getOwner())))
                throw new IOException("Die aktive Verbindung wurde geändert.");
            var profile = source.profile();
            pinAccount(db, source.id(), client.discover(profile));
            var store = new SyncStore(index, db, source.id(), "JMAP");
            progress.accept("JMAP-Ordner und Nachrichten abgleichen …");
            var boxes = inventory(client, db, source.id(), "Mailbox");
            var emails = inventory(client, db, source.id(), "Email");
            var cutoff = clock.instant().minus(Duration.ofDays(profile.days()));
            var archived = archive(client, store, profile, boxes, emails, cutoff, progress);
            store.finish(
                    profile.folders().isEmpty() && completeVisibility(client, boxes.items), true);
            checkpoint(db, source.id(), boxes, emails);
            int deleted = expire(client, store, source, emails, archived.candidates(), cutoff);
            return new Result(index.scan(false, ignored -> {}), archived.downloaded(), deleted);
        }
    }

    private static void pinAccount(Connection db, String source, String account)
            throws SQLException, IOException {
        try (var s = db.createStatement()) {
            s.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS jmap_account(source TEXT PRIMARY KEY,account TEXT"
                            + " NOT NULL)");
        }
        try (var p = db.prepareStatement("INSERT OR IGNORE INTO jmap_account VALUES(?,?)")) {
            p.setString(1, source);
            p.setString(2, account);
            p.executeUpdate();
        }
        try (var p = db.prepareStatement("SELECT account FROM jmap_account WHERE source=?")) {
            p.setString(1, source);
            try (var r = p.executeQuery()) {
                if (!account.equals(r.getString(1)))
                    throw new IOException("JMAP-Konto geändert. Konto-ID explizit konfigurieren.");
            }
        }
    }

    private record Archived(int downloaded, List<String> candidates) {}

    private static Archived archive(
            JmapClient client,
            SyncStore store,
            ArchiveDatabase.Profile profile,
            Inventory boxes,
            Inventory emails,
            Instant cutoff,
            Consumer<String> progress)
            throws Exception {
        var candidates = new ArrayList<String>();
        var directories = new HashMap<String, String>();
        int downloaded = 0;
        for (var message : emails.items.values()) {
            String id = str(message, "id");
            var missing = new LinkedHashMap<String, String>();
            var members = message.getAsJsonObject("mailboxIds").keySet();
            if (members.isEmpty()) throw new IOException("JMAP-Nachricht ohne sichtbare Mailbox.");
            for (var box : members) {
                if (!included(box, profile, boxes.items)) {
                    store.observeMembership(id, box);
                    continue;
                }
                if (!directories.containsKey(box))
                    directories.put(box, store.directory(path(box, boxes.items)));
                var dir = directories.get(box);
                if (!store.reuse(id, box, dir)) missing.put(box, dir);
            }
            if (!missing.isEmpty()) {
                var existing = store.entries(id).stream().filter(store::valid).findFirst();
                if (existing.isPresent()
                        && store.verifies(
                                existing.get(),
                                new ImapArchive.Fingerprint(
                                        existing.get().size(), existing.get().hash()))) {
                    var e = existing.get();
                    for (var place : missing.entrySet())
                        store.place(
                                id,
                                place.getKey(),
                                place.getValue(),
                                store.index.getArchive().message(e.path()),
                                new ImapArchive.Fingerprint(e.size(), e.hash()));
                } else {
                    progress.accept("JMAP · Nachricht " + (downloaded + 1) + " laden …");
                    try (var in = client.blob(str(message, "blobId"));
                            var payload = store.download(in, message.get("size").getAsLong())) {
                        for (var place : missing.entrySet())
                            store.place(
                                    id,
                                    place.getKey(),
                                    place.getValue(),
                                    payload.file(),
                                    payload.fingerprint());
                    }
                    downloaded++;
                }
            } else if (profile.days() > 0
                    && eligible(message, profile, boxes.items, cutoff, client)) candidates.add(id);
        }
        return new Archived(downloaded, candidates);
    }

    private static void checkpoint(Connection db, String source, Inventory boxes, Inventory emails)
            throws SQLException {
        db.setAutoCommit(false);
        try {
            save(db, source, "Mailbox", boxes);
            save(db, source, "Email", emails);
            try (var p = db.prepareStatement("INSERT OR REPLACE INTO jmap_state VALUES(?,?,?)")) {
                p.setString(1, source);
                p.setString(2, emails.state);
                p.setString(3, boxes.state);
                p.executeUpdate();
            }
            db.commit();
        } finally {
            db.rollback();
            db.setAutoCommit(true);
        }
    }

    private static int expire(
            JmapClient client,
            SyncStore store,
            ArchiveDatabase.Source source,
            Inventory emails,
            List<String> candidates,
            Instant cutoff)
            throws Exception {
        var profile = source.profile();
        int deleted = 0;
        for (var id : candidates) {
            var fresh = get(client, "Email", List.of(id));
            if (fresh.getAsJsonArray("list").size() != 1) continue;
            var message = fresh.getAsJsonArray("list").get(0).getAsJsonObject();
            if (!id.equals(str(message, "id"))) throw new IOException("Falsche JMAP-Nachricht.");
            var members = message.getAsJsonObject("mailboxIds").keySet();
            if (!members.equals(emails.items.get(id).getAsJsonObject("mailboxIds").keySet()))
                continue;
            // Refresh mailbox permissions and hierarchy immediately before a destructive operation.
            var rights = get(client, "Mailbox", null);
            var current = new HashMap<String, JsonObject>();
            addList(current, rights);
            if (!eligible(message, profile, current, cutoff, client)) continue;
            long size = message.get("size").getAsLong();
            if (size <= 0) continue;
            ImapArchive.Fingerprint hash;
            try (var input = client.blob(str(message, "blobId"))) {
                hash = ImapArchive.fingerprint(input);
            }
            if (hash.bytes() != size) continue;
            boolean verified = false;
            for (var e : store.entries(id)) {
                if (e.present() == 1 && members.contains(e.box()) && store.verifies(e, hash)) {
                    verified = true;
                    break;
                }
            }
            if (!verified) continue;
            store.index.checkRootForRetention();
            if (!source.equals(
                    new ArchiveDatabase(store.index.getDatabase()).active(store.index.getOwner())))
                throw new IOException("Verbindung während des Abgleichs geändert.");
            var response =
                    client.call(
                            "Email/set",
                            Map.of("destroy", List.of(id), "ifInState", str(fresh, "state")));
            if (response.has("destroyed")
                    && !response.get("destroyed").isJsonNull()
                    && ids(response, "destroyed").contains(id)) {
                store.deleted(id);
                deleted++;
            } else throw new IOException("JMAP-Löschung wurde nicht bestätigt.");
        }
        return deleted;
    }

    private static boolean eligible(
            JsonObject e,
            ArchiveDatabase.Profile profile,
            Map<String, JsonObject> boxes,
            Instant cutoff,
            JmapClient client)
            throws IOException {
        if (!completeVisibility(client, boxes)
                || !client.writable
                || !e.has("receivedAt")
                || e.get("receivedAt").isJsonNull()
                || Instant.parse(str(e, "receivedAt")).isAfter(cutoff)) return false;
        var members = e.getAsJsonObject("mailboxIds").keySet();
        if (members.isEmpty()) return false;
        for (var box : members) {
            var mailbox = boxes.get(box);
            if (mailbox == null
                    || !included(box, profile, boxes)
                    || !mailbox.getAsJsonObject("myRights").get("mayRemoveItems").getAsBoolean())
                return false;
        }
        return true;
    }

    private static boolean completeVisibility(JmapClient client, Map<String, JsonObject> boxes) {
        return client.personal
                && boxes.values().stream()
                        .allMatch(
                                box ->
                                        box.getAsJsonObject("myRights")
                                                .get("mayReadItems")
                                                .getAsBoolean());
    }

    private static boolean included(
            String id, ArchiveDatabase.Profile profile, Map<String, JsonObject> boxes)
            throws IOException {
        if (profile.folders().isEmpty()) return true;
        var segments = path(id, boxes);
        for (String base : profile.folders()) {
            var scope = List.of(base.split("/", -1));
            if (segments.size() >= scope.size() && segments.subList(0, scope.size()).equals(scope))
                return true;
        }
        return false;
    }

    private static List<String> path(String id, Map<String, JsonObject> boxes) throws IOException {
        var parts = new ArrayList<String>();
        var visited = new HashSet<String>();
        while (id != null) {
            var box = boxes.get(id);
            if (box == null || !visited.add(id))
                throw new IOException("JMAP-Ordnerstruktur unvollständig.");
            parts.addFirst(str(box, "name"));
            id = box.get("parentId").isJsonNull() ? null : str(box, "parentId");
        }
        return parts;
    }

    private static Inventory inventory(JmapClient client, Connection db, String source, String kind)
            throws Exception {
        String state = null;
        try (var p = db.prepareStatement("SELECT email,mailbox FROM jmap_state WHERE source=?")) {
            p.setString(1, source);
            try (var r = p.executeQuery()) {
                if (r.next()) state = r.getString(kind.equals("Email") ? 1 : 2);
            }
        }
        if (state != null) {
            var items = new HashMap<String, JsonObject>();
            try (var p =
                    db.prepareStatement(
                            "SELECT id,data FROM jmap_object WHERE source=? AND kind=?")) {
                p.setString(1, source);
                p.setString(2, kind);
                try (var r = p.executeQuery()) {
                    while (r.next())
                        items.put(
                                r.getString(1),
                                JsonParser.parseString(r.getString(2)).getAsJsonObject());
                }
            }
            try {
                return changes(client, kind, items, state);
            } catch (MethodError error) {
                if (!error.type.equals("cannotCalculateChanges")) throw error;
            }
        }
        var items = new HashMap<String, JsonObject>();
        if (kind.equals("Mailbox")) {
            var all = get(client, kind, null);
            addList(items, all);
            return new Inventory(items, str(all, "state"));
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            items.clear();
            state = str(get(client, kind, List.of()), "state");
            int position = 0;
            String queryState = null;
            while (true) {
                var page =
                        client.call(
                                "Email/query", Map.of("position", position, "limit", client.batch));
                if (page.get("position").getAsInt() != position)
                    throw new IOException("Ungültige JMAP-Seite.");
                var current = str(page, "queryState");
                if (queryState != null && !current.equals(queryState)) break;
                queryState = current;
                var ids = ids(page, "ids");
                if (ids.isEmpty()) return catchUp(client, kind, items, state);
                addList(items, get(client, kind, ids));
                position = Math.addExact(position, ids.size());
                if (ids.size()
                        < Math.min(
                                client.batch,
                                page.has("limit") ? page.get("limit").getAsInt() : client.batch))
                    return catchUp(client, kind, items, state);
            }
        }
        throw new IOException("JMAP-Bestand änderte sich während der Inventur.");
    }

    private static Inventory catchUp(
            JmapClient client, String kind, Map<String, JsonObject> items, String state)
            throws Exception {
        if (state.equals(str(get(client, kind, List.of()), "state")))
            return new Inventory(items, state);
        return changes(client, kind, items, state);
    }

    private static Inventory changes(
            JmapClient client, String kind, Map<String, JsonObject> items, String state)
            throws Exception {
        while (true) {
            var delta = client.call(kind + "/changes", Map.of("sinceState", state));
            if (!str(delta, "oldState").equals(state))
                throw new IOException("JMAP-Änderungsstand stimmt nicht überein.");
            var changed = new ArrayList<>(ids(delta, "created"));
            changed.addAll(ids(delta, "updated"));
            for (int i = 0; i < changed.size(); i += client.batch)
                addList(
                        items,
                        get(
                                client,
                                kind,
                                changed.subList(i, Math.min(i + client.batch, changed.size()))));
            ids(delta, "destroyed").forEach(items::remove);
            var next = str(delta, "newState");
            if (!delta.get("hasMoreChanges").getAsBoolean()) return new Inventory(items, next);
            if (next.equals(state))
                throw new IOException("JMAP-Änderungsstand macht keinen Fortschritt.");
            state = next;
        }
    }

    private static JsonObject get(JmapClient client, String kind, List<String> ids)
            throws Exception {
        var args = new HashMap<String, Object>();
        args.put("properties", kind.equals("Email") ? EMAIL : BOX);
        if (ids != null) args.put("ids", ids);
        return client.call(kind + "/get", args);
    }

    private static void addList(Map<String, JsonObject> items, JsonObject response) {
        for (var value : response.getAsJsonArray("list")) {
            var o = value.getAsJsonObject();
            items.put(str(o, "id"), o);
        }
        if (response.has("notFound") && !response.get("notFound").isJsonNull())
            ids(response, "notFound").forEach(items::remove);
    }

    private static void save(Connection db, String source, String kind, Inventory inventory)
            throws SQLException {
        try (var p = db.prepareStatement("DELETE FROM jmap_object WHERE source=? AND kind=?")) {
            p.setString(1, source);
            p.setString(2, kind);
            p.executeUpdate();
        }
        try (var p = db.prepareStatement("INSERT INTO jmap_object VALUES (?,?,?,?)")) {
            for (var item : inventory.items.entrySet()) {
                p.setString(1, source);
                p.setString(2, kind);
                p.setString(3, item.getKey());
                p.setString(4, item.getValue().toString());
                p.addBatch();
            }
            p.executeBatch();
        }
    }
}
