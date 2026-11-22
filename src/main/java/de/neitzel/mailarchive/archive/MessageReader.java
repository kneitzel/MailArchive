package de.neitzel.mailarchive.archive;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.util.SharedFileInputStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;

public final class MessageReader {
    private static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_IMAGES_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PARTS = 2_000;
    private static final int MAX_DEPTH = 32;

    private static final Session SESSION = Session.getInstance(new Properties());
    private static final Cleaner HTML_CLEANER = new Cleaner(new Safelist()
            .addTags("p", "div", "span", "br", "hr", "blockquote", "pre", "code", "b", "strong",
                    "em", "i", "u", "s", "small", "sub", "sup", "h1", "h2", "h3", "h4", "h5",
                    "h6", "ul", "ol", "li", "dl", "dt", "dd", "table", "thead", "tbody", "tfoot",
                    "tr", "th", "td", "img", "a")
            .addAttributes("th", "colspan", "rowspan")
            .addAttributes("td", "colspan", "rowspan")
            .addAttributes("img", "src", "alt", "title")
            .addProtocols("img", "src", "data"));

    public record Headers(String subject, String sender, String recipient, String cc, Instant sent) {}

    public record Attachment(String name, String contentType, List<Integer> partPath) {
        public Attachment {
            partPath = List.copyOf(partPath);
        }

        public java.util.Optional<String> viewerExtension() {
            return java.util.Optional.ofNullable(switch (contentType) {
                case "application/pdf" -> ".pdf";
                case "image/gif" -> ".gif";
                case "image/jpeg" -> ".jpg";
                case "image/png" -> ".png";
                case "text/plain" -> ".txt";
                default -> null;
            });
        }

        @Override
        public String toString() {
            return name + "  (" + contentType + ")";
        }
    }

    public record Preview(Headers headers, String plain, String html, List<Attachment> attachments,
                          boolean truncated, ArchiveFolder.Stamp stamp) {}

    public record IndexedMessage(Headers headers, String body) {}

    public IndexedMessage index(Path file) throws IOException, MessagingException {
        try (var input = new SharedFileInputStream(file.toString())) {
            var message = new MimeMessage(SESSION, input);
            Body body = new Parts().read(message, List.of(), false);
            String text = body.plain().isBlank() ? Jsoup.parse(body.html()).text() : body.plain();
            return new IndexedMessage(headers(message), text);
        }
    }

    public Preview preview(Path file) throws IOException, MessagingException {
        var stamp = ArchiveFolder.Stamp.read(file);
        try (var input = new SharedFileInputStream(file.toString())) {
            var message = new MimeMessage(SESSION, input);
            var parts = new Parts();
            Body body = parts.read(message, List.of(), false);
            String html = body.html().isBlank() ? "" : safeHtml(body.html(), parts.attachments);
            Headers header = headers(message);
            return new Preview(header, body.plain(), html,
                    parts.attachments.stream().map(StoredPart::attachment).toList(), parts.truncated, stamp);
        }
    }

    public void saveAttachment(Path file, Preview preview, Attachment attachment, Path target)
            throws IOException, MessagingException {
        if (!preview.attachments().contains(attachment)) {
            throw new IllegalArgumentException("Der Anhang gehört nicht zur geöffneten Nachricht.");
        }
        if (!preview.stamp().equals(ArchiveFolder.Stamp.read(file))) {
            throw new IOException("Die EML-Datei wurde geändert. Bitte die Nachricht erneut öffnen.");
        }
        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Die Zieldatei existiert bereits. Bitte einen anderen Namen wählen.");
        }
        Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".mailarchive-", ".tmp");
        try {
            try (var source = new SharedFileInputStream(file.toString())) {
                Part part = new MimeMessage(SESSION, source);
                for (int index : attachment.partPath()) {
                    if (!(part.getContent() instanceof Multipart multipart) || index >= multipart.getCount()) {
                        throw new IOException("Der Anhang ist in der EML-Datei nicht mehr vorhanden.");
                    }
                    part = multipart.getBodyPart(index);
                }
                try (var content = part.getInputStream()) {
                    Files.copy(content, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (!preview.stamp().equals(ArchiveFolder.Stamp.read(file))) {
                throw new IOException("Die EML-Datei wurde während des Exports geändert.");
            }
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Headers headers(MimeMessage message) throws MessagingException {
        var sent = message.getSentDate();
        return new Headers(Objects.toString(message.getSubject(), ""), addresses(message.getFrom()),
                addresses(message.getRecipients(Message.RecipientType.TO)),
                addresses(message.getRecipients(Message.RecipientType.CC)), sent == null ? null : sent.toInstant());
    }

    private static String addresses(Address[] values) {
        return values == null ? "" : String.join(", ", Arrays.stream(values)
                .map(value -> value instanceof jakarta.mail.internet.InternetAddress address
                        ? address.toUnicodeString() : value.toString())
                .toList());
    }

    public static String safeFilename(String name) {
        String filename = name.replace('\\', '/');
        filename = filename.substring(filename.lastIndexOf('/') + 1)
                .replaceAll("[\\p{Cntrl}<>:\"|?*]", "_").strip().replaceAll("[. ]+$", "");
        return filename.isBlank() ? "Anhang" : filename;
    }

    private record StoredPart(Part part, Attachment attachment, String cid) {}

    private record Body(String plain, String html) {
        private static final Body EMPTY = new Body("", "");

        private boolean hasText() {
            return !plain.isBlank() || !html.isBlank();
        }

        private Body prefer(Body next) {
            return new Body(next.plain.isBlank() ? plain : next.plain,
                    next.html.isBlank() ? html : next.html);
        }
    }

    private static final class Parts {
        private final List<StoredPart> attachments = new ArrayList<>();
        private int visited;
        private boolean truncated;

        private Body read(Part part, List<Integer> path, boolean attachmentOnly)
                throws IOException, MessagingException {
            if (++visited > MAX_PARTS || path.size() > MAX_DEPTH) {
                throw new MessagingException("Die MIME-Struktur überschreitet das unterstützte Limit.");
            }
            String filename = part.getFileName();
            if (attachmentOnly || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())
                    || filename != null || part.isMimeType("message/rfc822")) {
                add(part, path, filename);
                return Body.EMPTY;
            }
            if (part.isMimeType("multipart/*")) {
                if (!(part.getContent() instanceof Multipart multipart)) {
                    throw new MessagingException("Ein Multipart-Abschnitt lässt sich nicht lesen.");
                }
                return readMultipart(multipart, path);
            }
            if (part.isMimeType("text/plain")) {
                return new Body(readText(part), "");
            }
            if (part.isMimeType("text/html")) {
                return new Body("", readText(part));
            }
            add(part, path, null);
            return Body.EMPTY;
        }

        private Body readMultipart(Multipart multipart, List<Integer> path)
                throws IOException, MessagingException {
            var type = new ContentType(multipart.getContentType());
            boolean alternative = type.getSubType().equalsIgnoreCase("alternative");
            boolean related = type.getSubType().equalsIgnoreCase("related");
            int count = multipart.getCount();
            int main = 0;
            String start = cid(type.getParameter("start"));
            if (related && !start.isEmpty()) {
                for (int i = 0; i < count; i++) {
                    if (start.equals(partCid(multipart.getBodyPart(i)))) {
                        main = i;
                        break;
                    }
                }
            }
            Body body = Body.EMPTY;
            for (int i = 0; i < count; i++) {
                var childPath = new ArrayList<>(path);
                childPath.add(i);
                Body child = read(multipart.getBodyPart(i), childPath,
                        (related && i != main) || (!alternative && !related && body.hasText()));
                body = body.prefer(child);
            }
            return body;
        }

        private String readText(Part part) throws IOException, MessagingException {
            byte[] bytes;
            try (var input = part.getInputStream()) {
                bytes = input.readNBytes(MAX_TEXT_BYTES + 1);
            }
            boolean exceedsLimit = bytes.length > MAX_TEXT_BYTES;
            if (exceedsLimit) {
                bytes = Arrays.copyOf(bytes, MAX_TEXT_BYTES);
                truncated = true;
            }
            String declared = new ContentType(part.getContentType()).getParameter("charset");
            if (declared != null) {
                try {
                    return new String(bytes, Charset.forName(MimeUtility.javaCharset(declared)));
                } catch (IllegalArgumentException unsupportedCharset) {
                    // Some archives contain unknown charset labels. Try UTF-8 before the legacy fallback.
                }
            }
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException malformedUtf8) {
                return new String(bytes, exceedsLimit ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
            }
        }

        private void add(Part part, List<Integer> path, String name) throws MessagingException {
            var type = new ContentType(part.getContentType()).getBaseType().toLowerCase(Locale.ROOT);
            String fallback = "Anhang " + (attachments.size() + 1) + (type.equals("message/rfc822") ? ".eml" : "");
            var attachment = new Attachment(safeFilename(Objects.toString(name, fallback)), type, path);
            attachments.add(new StoredPart(part, attachment, partCid(part)));
        }
    }

    private static String safeHtml(String html, List<StoredPart> parts) throws MessagingException, IOException {
        Document document = Jsoup.parseBodyFragment(html);
        int remaining = MAX_IMAGES_BYTES;
        var images = new HashMap<String, String>();
        for (Element img : document.select("img[src]")) {
            String source = img.attr("src").strip();
            img.removeAttr("src");
            if (!source.regionMatches(true, 0, "cid:", 0, 4)) {
                continue;
            }
            String id = cid(source.substring(4));
            if (id.isEmpty()) {
                continue;
            }
            String data = images.get(id);
            if (data == null) {
                data = inlineImage(parts, id, remaining);
                images.put(id, data);
            }
            if (!data.isEmpty() && data.length() <= remaining) {
                img.attr("src", data);
                remaining -= data.length();
            }
        }
        return """
                <!doctype html><html lang="de"><head><meta charset="utf-8">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'">
                <style>body{font:15px system-ui,sans-serif;margin:14px;color:#172536;overflow-wrap:anywhere}
                img{max-width:100%;height:auto}pre{white-space:pre-wrap}blockquote{border-left:3px solid #bcc7d5;padding-left:12px}
                table{max-width:100%;border-collapse:collapse}td,th{padding:3px 7px}</style></head><body>
                """ + HTML_CLEANER.clean(document).body().html() + "</body></html>";
    }

    private static String inlineImage(List<StoredPart> parts, String id, int remaining)
            throws IOException, MessagingException {
        for (StoredPart stored : parts) {
            if (!id.equals(stored.cid())) {
                continue;
            }
            String type = stored.attachment().contentType();
            if (!List.of("image/png", "image/jpeg", "image/gif").contains(type) || remaining <= 0) {
                return "";
            }
            try (var stream = stored.part().getInputStream()) {
                byte[] bytes = stream.readNBytes(MAX_IMAGE_BYTES + 1);
                if (bytes.length <= MAX_IMAGE_BYTES && hasImageSignature(type, bytes)) {
                    String data = "data:" + type + ";base64," + Base64.getEncoder().encodeToString(bytes);
                    if (data.length() <= remaining) {
                        return data;
                    }
                }
            }
        }
        return "";
    }

    private static boolean hasImageSignature(String type, byte[] bytes) {
        return switch (type) {
            case "image/png" -> Arrays.equals(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10},
                    Arrays.copyOf(bytes, 8)) && bytes.length >= 8;
            case "image/jpeg" -> bytes.length >= 3 && bytes[0] == (byte) 255
                    && bytes[1] == (byte) 216 && bytes[2] == (byte) 255;
            case "image/gif" -> bytes.length >= 6 && (new String(bytes, 0, 6, StandardCharsets.US_ASCII).equals("GIF89a")
                    || new String(bytes, 0, 6, StandardCharsets.US_ASCII).equals("GIF87a"));
            default -> false;
        };
    }

    private static String partCid(Part part) throws MessagingException {
        String[] header = part.getHeader("Content-ID");
        return header == null || header.length == 0 ? "" : cid(header[0]);
    }

    private static String cid(String raw) {
        return raw == null ? "" : raw.strip().replaceFirst("^<", "").replaceFirst(">$", "");
    }
}
