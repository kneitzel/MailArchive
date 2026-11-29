package de.neitzel.mailarchive.archive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Validated root of an EML archive and conversion boundary between filesystem paths and portable message keys.
 *
 * @param root directory that bounds the archive or fixture filesystem operation
 */
public record ArchiveFolder(Path root) {
    /**
     * Resolves the chosen directory to a real path before using it as an archive.
     *
     * @param selected value or rows currently selected
     * @return validated local EML archive root
     * @throws IOException if the selected path cannot be resolved to an archive directory
     */
    public static ArchiveFolder open(Path selected) throws IOException {
        Path root = selected.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("Bitte einen Archivordner auswählen.");
        }
        Path eml = root.resolve("eml");
        if (Files.isRegularFile(root.resolve("config.yml"), LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(eml, LinkOption.NOFOLLOW_LINKS)) {
            root = eml.toRealPath();
        }
        return new ArchiveFolder(root);
    }

    /**
     * Converts a path under the root to the slash-separated key used in the catalog.
     *
     * @param path location of the file or archive entry
     * @return stable lookup key used by the archive
     */
    String key(Path path) {
        return StreamSupport.stream(root.relativize(path).spliterator(), false)
                .map(Path::toString)
                .collect(Collectors.joining("/"));
    }

    /**
     * Resolves a stored key to a regular EML file beneath the archive root.
     *
     * @param key lookup key within the current collection or archive
     * @return real
     * @throws IOException if the key escapes the archive, resolves through a link or does not name a regular EML file
     */
    public Path message(String key) throws IOException {
        Path target = root.resolve(key).normalize();
        if (!target.startsWith(root) || !isMessage(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Die EML-Datei ist im Archiv nicht verfügbar.");
        }
        Path real = target.toRealPath();
        if (!target.equals(real)) {
            throw new IOException("Die EML-Datei verweist auf einen anderen Pfad.");
        }
        return real;
    }

    /**
     * Rejects an export into the archive so an attachment cannot overwrite archived content.
     *
     * @param destination target location for the file or operation
     * @throws IOException if the target's parent cannot be resolved or lies under the archive root
     */
    public void checkExportTarget(Path destination) throws IOException {
        if (destination.toAbsolutePath().getParent().toRealPath().startsWith(root)) {
            throw new IOException("Bitte einen Zielordner außerhalb des EML-Archivs wählen.");
        }
    }

    /**
     * Recognizes the EML suffix without depending on filename case.
     *
     * @param path location of the file or archive entry
     * @return true when the path has an EML extension
     */
    static boolean isMessage(Path path) {
        String name = path.getFileName().toString();
        return name.length() >= 4 && name.regionMatches(true, name.length() - 4, ".eml", 0, 4);
    }

    /**
     * File size and modification time used to detect changes on a later scan.
     *
     * @param size byte size used for file verification
     * @param modified last observed modification timestamp
     */
    public record Stamp(long size, FileTime modified) {
        /**
         * Reads the file size and modification time used to detect later changes.
         *
         * @param file file accessed by the operation
         * @return file size and last modification time
         * @throws IOException if the required file cannot be accessed or its contents are invalid
         */
        public static Stamp read(Path file) throws IOException {
            return from(Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
        }

        /**
         * Builds the stored file stamp from filesystem attributes.
         *
         * @param attrs filesystem attributes collected during traversal
         * @return the stored file stamp from filesystem attributes
         */
        static Stamp from(BasicFileAttributes attrs) {
            return new Stamp(attrs.size(), attrs.lastModifiedTime());
        }
    }
}
