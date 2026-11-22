package de.neitzel.mailarchive.archive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

public record ArchiveFolder(Path root) {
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

    String key(Path path) {
        return StreamSupport.stream(root.relativize(path).spliterator(), false)
                .map(Path::toString)
                .collect(Collectors.joining("/"));
    }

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

    public void checkExportTarget(Path destination) throws IOException {
        if (destination.toAbsolutePath().getParent().toRealPath().startsWith(root)) {
            throw new IOException("Bitte einen Zielordner außerhalb des EML-Archivs wählen.");
        }
    }

    static boolean isMessage(Path path) {
        String name = path.getFileName().toString();
        return name.length() >= 4 && name.regionMatches(true, name.length() - 4, ".eml", 0, 4);
    }

    public record Stamp(long size, FileTime modified) {
        public static Stamp read(Path file) throws IOException {
            return from(Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
        }

        static Stamp from(BasicFileAttributes attrs) {
            return new Stamp(attrs.size(), attrs.lastModifiedTime());
        }
    }
}
