package de.neitzel.mailarchive.ui;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;

record RecentDatabases(Path file) {
    List<Path> paths() throws IOException {
        return paths(read());
    }

    private JsonObject read() throws IOException {
        if (Files.notExists(file)) return new JsonObject();
        try {
            return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("Ungültige Konfiguration in " + file, invalid);
        }
    }

    private static List<Path> paths(JsonObject settings) throws IOException {
        var result = new ArrayList<Path>();
        try {
            if (settings.has("recentDatabases")) {
                for (var entry : settings.getAsJsonArray("recentDatabases")) {
                    var path = Path.of(entry.getAsString());
                    if (path.isAbsolute() && !result.contains(path)) result.add(path);
                }
            }
        } catch (RuntimeException invalid) {
            throw new IOException("Ungültige Datenbankliste in der Benutzerkonfiguration.", invalid);
        }
        return result;
    }

    void remember(Path database) throws IOException {
        Path canonical = database.toRealPath();
        update(settings -> {
            var history = paths(settings);
            if (!history.isEmpty() && history.getFirst().equals(canonical)) return false;
            history.remove(canonical);
            history.addFirst(canonical);
            var entries = new JsonArray();
            history.stream().limit(10).map(Path::toString).forEach(entries::add);
            settings.add("recentDatabases", entries);
            return true;
        });
    }

    java.util.Locale language() throws IOException {
        var value = read().get("language");
        return value == null || !value.isJsonPrimitive() ? null : java.util.Locale.forLanguageTag(value.getAsString());
    }

    void rememberLanguage(java.util.Locale locale) throws IOException {
        update(settings -> {
            settings.addProperty("language", locale.toLanguageTag());
            return true;
        });
    }

    @FunctionalInterface
    private interface Change {
        boolean apply(JsonObject settings) throws IOException;
    }

    private void update(Change change) throws IOException {
        Files.createDirectories(file.getParent());
        try (var channel = FileChannel.open(file.resolveSibling("config.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.lock()) {
            var settings = read();
            if (!change.apply(settings)) return;
            var tmp = Files.createTempFile(file.getParent(), "config-", ".tmp");
            try {
                Files.writeString(tmp, new GsonBuilder().setPrettyPrinting().create().toJson(settings));
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }
}
