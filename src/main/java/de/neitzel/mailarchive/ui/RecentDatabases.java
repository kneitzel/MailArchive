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

/**
 * Persists the user's recently opened mail catalogs and language selection.
 *
 * @param file file accessed by the operation
 */
record RecentDatabases(Path file) {
    /**
     * Decodes the ordered paths in the recent catalog history.
     *
     * @return the ordered paths in the recent catalog history
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    List<Path> paths() throws IOException {
        return paths(read());
    }

    /**
     * Reads the per-user settings document, supplying defaults for a missing file.
     *
     * @return the per-user settings document, supplying defaults for a missing file
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    private JsonObject read() throws IOException {
        if (Files.notExists(file)) return new JsonObject();
        try {
            return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("Ungültige Konfiguration in " + file, invalid);
        }
    }

    /**
     * Decodes the ordered paths in the recent catalog history.
     *
     * @param settings configuration values used for the operation
     * @return the ordered paths in the recent catalog history
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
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

    /**
     * Resolves the catalog path before recording it in recent history.
     *
     * @param database SQLite catalog or index backing the operation
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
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

    /**
     * Reads the user's saved interface language preference.
     *
     * @return the user's saved interface language preference
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    java.util.Locale language() throws IOException {
        var value = read().get("language");
        return value == null || !value.isJsonPrimitive() ? null : java.util.Locale.forLanguageTag(value.getAsString());
    }

    /**
     * Persists the selected application language.
     *
     * @param locale locale used for user-visible messages
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
    void rememberLanguage(java.util.Locale locale) throws IOException {
        update(settings -> {
            settings.addProperty("language", locale.toLanguageTag());
            return true;
        });
    }

    /** Updates the settings JSON and reports whether persistence is necessary. */
    @FunctionalInterface
    private interface Change {
        /**
         * Applies a settings edit and indicates whether the file needs rewriting.
         *
         * @param settings configuration values used for the operation
         * @return true when the file needs rewriting
         * @throws IOException if the required file cannot be accessed or its contents are invalid
         */
        boolean apply(JsonObject settings) throws IOException;
    }

    /**
     * Serializes settings updates under a file lock and preserves unrelated properties.
     *
     * @param change edit to apply to the retained state
     * @throws IOException if the required file cannot be accessed or its contents are invalid
     */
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
