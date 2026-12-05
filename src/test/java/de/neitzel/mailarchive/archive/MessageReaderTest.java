package de.neitzel.mailarchive.archive;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises message reader behavior using isolated fixtures. */
class MessageReaderTest {

    /** Creates the MessageReaderTest fixture. */
    MessageReaderTest() {}

    /** Temporary directory allocated by JUnit for this test invocation. */
    @TempDir
    Path temporary;

    /**
     * Verifies that decodes alternative and related bodies and saves attachment without changing EML.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void decodesAlternativeAndRelatedBodiesAndSavesAttachmentWithoutChangingEml() throws Exception {
        Path eml = Files.writeString(temporary.resolve("message.eml"), """
                From: =?UTF-8?Q?Hanna_M=C3=BCller?= <hanna@example.test>
                To: Bob <bob@example.test>
                Subject: =?UTF-8?Q?Gr=C3=BC=C3=9Fe?=
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary=outer

                --outer
                Content-Type: multipart/alternative; boundary=alt

                --alt
                Content-Type: text/plain; charset=UTF-8
                Content-Transfer-Encoding: quoted-printable

                Gr=C3=BC=C3=9Fe zur Zahlung
                --alt
                Content-Type: multipart/related; boundary=related; start="<body@local>"

                --related
                Content-Type: image/png
                Content-ID: <photo@local>
                Content-Transfer-Encoding: base64

                iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aF9sAAAAASUVORK5CYII=
                --related
                Content-Type: text/html; charset=UTF-8
                Content-ID: <body@local>

                <p>HTML-Alternative</p>
                <img src="cid:photo@local" srcset="https://example.test/tracker 2x">
                <img src="https://example.test/tracker" style="background:url(https://example.test)">
                <img src="file:///etc/passwd"><img src="data:image/png;base64,bad">
                <a href="https://example.test/">Sichtbarer Link</a>
                <script>window.alert('test')</script>
                --related--
                --alt--
                --outer
                Content-Type: application/octet-stream
                Content-Disposition: attachment; filename*=UTF-8''..%2Fgr%C3%BCsse.bin
                Content-Transfer-Encoding: base64

                YWJj
                --outer--
                """.replace("\n", "\r\n"));
        byte[] original = Files.readAllBytes(eml);
        var reader = new MessageReader();
        var preview = reader.preview(eml);
        moveAwayAndBack(eml);
        assertEquals("Grüße", preview.headers().subject());
        assertTrue(preview.headers().sender().contains("Hanna Müller"));
        assertTrue(preview.plain().contains("Grüße zur Zahlung"));
        assertTrue(preview.html().contains("HTML-Alternative"));
        assertTrue(preview.html().contains("data:image/png;base64,iVBORw"));
        assertTrue(preview.html().contains("Sichtbarer Link"));
        assertFalse(preview.html().contains("https://example.test"));
        assertFalse(preview.html().contains("file:///"));
        assertFalse(preview.html().contains("base64,bad"));
        assertFalse(preview.html().contains("window.alert"));
        assertFalse(preview.html().contains("srcset"));
        assertEquals(2, preview.attachments().size());

        var attachment = preview.attachments().getLast();
        assertEquals("grüsse.bin", attachment.name());
        Path target = temporary.resolve("saved.bin");
        reader.saveAttachment(eml, preview, attachment, target);
        moveAwayAndBack(eml);
        assertEquals("abc", Files.readString(target));
        assertThrows(IOException.class, () -> reader.saveAttachment(eml, preview, attachment, target));
        assertArrayEquals(original, Files.readAllBytes(eml));

        var projection = reader.index(eml);
        moveAwayAndBack(eml);
        assertTrue(projection.body().contains("Grüße zur Zahlung"));
        assertFalse(projection.body().contains("HTML-Alternative"));
        Files.writeString(eml, "Subject: Changed\n\nChanged");
        assertThrows(IOException.class, () -> reader.saveAttachment(
                eml, preview, attachment, temporary.resolve("stale.bin")));
    }

    /**
     * Verifies that makes HTML only messages searchable without indexing hidden script or style.
     *
     * @throws Exception if fixture setup, the exercised operation or cleanup fails
     */
    @Test
    void makesHtmlOnlyMessagesSearchableWithoutIndexingHiddenScriptOrStyle() throws Exception {
        Path file = Files.writeString(temporary.resolve("html.eml"), """
                Subject: Only HTML
                Content-Type: text/html; charset=UTF-8

                <p>Fahrt &amp; Hotel</p><script>hidden-script</script><style>hidden-style</style>
                """);
        var index = new MessageReader().index(file);
        assertEquals("Fahrt & Hotel", index.body());
    }

    /**
     * Verifies that the reader released the file before returning, as required for moves on Windows.
     *
     * @param file original message to move
     * @throws IOException if the file cannot be moved
     */
    private static void moveAwayAndBack(Path file) throws IOException {
        Path moved = Files.move(file, file.resolveSibling("moved.eml"));
        Files.move(moved, file);
    }
}
