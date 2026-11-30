package de.neitzel.mailarchive.archive;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;

import org.eclipse.angus.mail.iap.ProtocolException;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPMessage;
import org.eclipse.angus.mail.imap.IMAPStore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;

/** Fetches selected IMAP mailboxes and applies retention only after the corresponding local copy has been verified. */
public final class ImapImport {
    /** Batch size used by IMAP import. */
    private static final int BATCH_SIZE = 250;
    /** Time limit for the connect phase. */
    private static final int CONNECT_TIMEOUT = 15_000;
    /** Time limit for the read phase. */
    private static final int READ_TIMEOUT = 30_000;

    /** Time source used for retention and progress decisions. */
    private final Clock clock;

    /** Initializes the IMAP import. */
    public ImapImport() {
        this(Clock.systemUTC());
    }

    /**
     * Initializes the IMAP import with the supplied clock.
     *
     * @param clock time source used for retention and progress decisions
     */
    ImapImport(Clock clock) {
        this.clock = clock;
    }

    /** Transport security mode required before sending IMAP credentials. */
    public enum Security {
        /** Tls option in the security selection. */
        TLS("TLS (IMAPS)", 993),
        /** Starttls option in the security selection. */
        STARTTLS("STARTTLS", 143);

        /** Human-readable label presented in the interface. */
        private final String label;
        /** Port chosen when an IMAP profile supplies no explicit port. */
        private final int defaultPort;

        /**
         * Initializes the security for IMAP import with the supplied label.
         *
         * @param label human-readable label presented in the interface
         * @param defaultPort TCP port used when the connection has no explicit override
         */
        Security(String label, int defaultPort) {
            this.label = label;
            this.defaultPort = defaultPort;
        }

        /**
         * Selects the standard IMAP port for the configured transport security mode.
         *
         * @return TCP port used when the connection has no explicit override
         */
        public int defaultPort() {
            return defaultPort;
        }

        /** {@inheritDoc} */
        @Override
        public String toString() {
            return label;
        }
    }

    /**
     * IMAP connection, mailbox selection and retention settings for a fetch run.
     *
     * @param host IMAP server hostname
     * @param port TCP port of the mail server
     * @param security transport security mode required by the connection
     * @param user login name for the server connection
     * @param folders folder names or records in the current scope
     * @param retentionDays retention interval in days
     */
    public record Settings(String host, int port, Security security, String user, List<String> folders,
                           int retentionDays) {
        /**
         * Initializes the settings for IMAP import with the supplied host.
         *
         * @param host IMAP server hostname
         * @param port TCP port of the mail server
         * @param security transport security mode required by the connection
         * @param user login name for the server connection
         * @param folders folder names or records in the current scope
         */
        public Settings(String host, int port, Security security, String user, List<String> folders) {
            this(host, port, security, user, folders, 0);
        }

        /**
         * Captures the settings state with a defensive copy of the supplied collection.
         *
         * @param host IMAP server hostname
         * @param port TCP port of the mail server
         * @param security transport security mode required by the connection
         * @param user login name for the server connection
         * @param folders folder names or records in the current scope
         * @param retentionDays retention interval in days
         */
        public Settings {
            Objects.requireNonNull(security);
            host = host.strip().toLowerCase(Locale.ROOT);
            user = user.strip();
            if (host.isEmpty() || host.codePoints().anyMatch(c -> Character.isWhitespace(c)
                    || Character.isISOControl(c) || c == '/' || c == '\\' || c == '@')) {
                throw new IllegalArgumentException("Bitte einen IMAP-Hostnamen ohne URL eingeben.");
            }
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException(
                        "Bitte einen Port zwischen 1 und 65535 eingeben.");
            }
            if (user.isEmpty() || user.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Bitte einen gültigen Benutzernamen eingeben.");
            }
            if (retentionDays < 0) {
                throw new IllegalArgumentException(
                        "Die Aufbewahrungsfrist muss mindestens 0 Tage betragen.");
            }
            folders = List.copyOf(folders);
        }

        /**
         * Derives the account identifier from the selected connection settings.
         *
         * @return stable lookup key used by the archive
         */
        String accountKey() {
            return String.join("\0", security.name(), host, Integer.toString(port), user);
        }
    }

    /**
     * Per-mailbox counters reported while receiving and reusing message files.
     *
     * @param mailbox remote mailbox name or identifier
     * @param saved previously saved state or number of archived messages
     * @param reused count of previously verified archive copies reused
     */
    public record Progress(String mailbox, int saved, int reused) {}

    /**
     * Synchronization counts, scan outcome and any failures reported by fetch or retention.
     *
     * @param saved previously saved state or number of archived messages
     * @param reused count of previously verified archive copies reused
     * @param scan result or context of the local scan
     * @param fetchError failure encountered while downloading messages, if any
     * @param deleted number or inventory of removed entries
     * @param protectedMessages number of retention candidates kept after verification
     * @param retentionError failure encountered during retention, if any
     */
    public record Result(int saved, int reused, ArchiveIndex.ScanResult scan, Exception fetchError,
                         int deleted, int protectedMessages, Exception retentionError) {}

    /**
     * Mailbox and verified message bindings selected for a retention check.
     *
     * @param folder remote mailbox selected for UID-scoped synchronization
     * @param keys identifiers included in the current set
     */
    private record Expiry(IMAPFolder folder, List<ImapArchive.Key> keys) {}

    /**
     * Connects to the IMAP server, archives eligible messages and reports the synchronization outcome.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param settings configuration values used for the operation
     * @param password credential supplied for this connection
     * @param progress callback receiving synchronization or scan progress
     * @return counts and state produced by the completed operation
     * @throws IOException if local storage fails or the selected source changes during synchronization
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    public Result run(ArchiveIndex index, Settings settings, String password, Consumer<Progress> progress)
            throws IOException, SQLException {
        return run(index, settings, password, Session.getInstance(properties(settings.security())), progress);
    }

    // Injecting the Jakarta Mail session lets the integration test use a loopback protocol fixture.
    /**
     * Connects to the IMAP server, archives eligible messages and reports the synchronization outcome.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param settings configuration values used for the operation
     * @param password credential supplied for this connection
     * @param session current archive or preview session
     * @param progress callback receiving synchronization or scan progress
     * @return counts and state produced by the completed operation
     * @throws IOException if local storage fails or the selected source changes during synchronization
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    Result run(ArchiveIndex index, Settings settings, String password, Session session, Consumer<Progress> progress)
            throws IOException, SQLException {
        var counts = new Counts();
        Exception fetchError = null;
        Exception retentionError = null;
        Instant cutoff =
                settings.retentionDays() == 0
                        ? null
                        : clock.instant().minus(Duration.ofDays(settings.retentionDays()));
        try (var file =
                        FileChannel.open(
                                index.importLock(),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = ImapArchive.lock(file)) {
            index.prepareSync();
            try (var database = index.connect(true);
                    var store = new ObjectIdStore(session)) {
                var destination =
                        new ImapArchive(
                                index.getArchive(),
                                database,
                                settings.accountKey(),
                                settings.user() + "@" + settings.host());
                if (index.getOwner() != 0) {
                    var source = new ArchiveDatabase(index.getDatabase()).active(index.getOwner());
                    if (source == null
                            || !source.profile().equals(ArchiveDatabase.Profile.imap(settings)))
                        throw new IOException("Die aktive IMAP-Verbindung wurde geändert.");
                    destination.catalog(
                            new SyncStore(index, database, source.id(), "IMAP"), source);
                }
                ImapArchive.checkInterrupted();
                store.connect(settings.host(), settings.port(), settings.user(), password);
                var expired = fetch(store, settings, destination, counts, progress, cutoff);
                destination.complete(settings.folders().isEmpty());
                if (!expired.isEmpty()) {
                    try {
                        expire(
                                store,
                                expired,
                                cutoff,
                                destination,
                                counts,
                                progress,
                                settings.folders().isEmpty());
                    } catch (IOException | MessagingException | SQLException failure) {
                        retentionError = failure;
                    }
                }
            } catch (AuthenticationFailedException invalidLogin) {
                fetchError =
                        new MessagingException(
                                "IMAP-Anmeldung fehlgeschlagen. Benutzername und Passwort prüfen.");
            } catch (IOException | MessagingException | SQLException failure) {
                fetchError = failure;
            }
            ImapArchive.checkInterrupted();
            progress.accept(new Progress(null, counts.saved, counts.reused));
            try {
                var scan = index.scan(false, ignored -> {});
                return new Result(counts.saved, counts.reused, scan, fetchError,
                        counts.deleted, counts.protectedMessages, retentionError);
            } catch (IOException | SQLException scanFailure) {
                if (fetchError != null) {
                    scanFailure.addSuppressed(fetchError);
                }
                if (retentionError != null) {
                    scanFailure.addSuppressed(retentionError);
                }
                throw scanFailure;
            }
        }
    }

    /**
     * Builds the Jakarta Mail connection properties for the selected security profile.
     *
     * @param security transport security mode required by the connection
     * @return properties
     */
    static Properties properties(Security security) {
        var properties = new Properties();
        properties.setProperty("mail.imap.ssl.enable", Boolean.toString(security == Security.TLS));
        properties.setProperty(
                "mail.imap.starttls.enable", Boolean.toString(security == Security.STARTTLS));
        properties.setProperty(
                "mail.imap.starttls.required", Boolean.toString(security == Security.STARTTLS));
        properties.setProperty("mail.imap.ssl.checkserveridentity", "true");
        properties.setProperty("mail.imap.connectiontimeout", Integer.toString(CONNECT_TIMEOUT));
        properties.setProperty("mail.imap.timeout", Integer.toString(READ_TIMEOUT));
        properties.setProperty("mail.imap.writetimeout", Integer.toString(READ_TIMEOUT));
        properties.setProperty("mail.imap.peek", "true");
        properties.setProperty("mail.imap.fetchsize", "65536");
        return properties;
    }

    /**
     * Enumerates selected mailboxes and accumulates archive and retention results.
     *
     * @param store connected IMAP store or local synchronization store
     * @param settings configuration values used for the operation
     * @param destination target location for the file or operation
     * @param counts accumulated synchronization or scan counters
     * @param progress callback receiving synchronization or scan progress
     * @param cutoff oldest timestamp exempt from retention
     * @return expired
     * @throws MessagingException if the mail message or server response cannot be processed
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the message exchange or local file access fails
     */
    private static List<Expiry> fetch(Store store, Settings settings, ImapArchive destination, Counts counts,
                                      Consumer<Progress> progress, Instant cutoff)
            throws MessagingException, SQLException, IOException {
        var matched = new HashSet<String>();
        var selected = new ArrayList<IMAPFolder>();
        Set<String> selectedNames = new HashSet<>();
        for (Folder entry : store.getDefaultFolder().list("*")) {
            ImapArchive.checkInterrupted();
            char separator = entry.getSeparator();
            String name = entry.getFullName();
            boolean include = settings.folders().isEmpty();
            for (String base : settings.folders()) {
                if (inFolder(name, base, separator)) {
                    matched.add(base);
                    include = true;
                }
            }
            if (include && (entry.getType() & Folder.HOLDS_MESSAGES) != 0 && selectedNames.add(name)) {
                selected.add((IMAPFolder) entry);
            }
        }
        var unknown = settings.folders().stream().filter(name -> !matched.contains(name)).toList();
        if (!unknown.isEmpty()) {
            throw new MessagingException(
                    "IMAP-Ordner nicht gefunden: " + String.join(", ", unknown));
        }
        var expired = new ArrayList<Expiry>();
        for (var folder : selected) {
            ImapArchive.checkInterrupted();
            String mailbox = folder.getFullName();
            progress.accept(new Progress(mailbox, counts.saved, counts.reused));
            folder.open(Folder.READ_ONLY);
            try {
                if (folder.getMode() != Folder.READ_ONLY) {
                    throw new MessagingException(
                            "Der IMAP-Ordner ließ sich nicht schreibgeschützt öffnen.");
                }
                var old = fetchFolder(folder, destination, counts, progress, cutoff);
                if (!old.isEmpty()) {
                    expired.add(new Expiry(folder, old));
                }
            } finally {
                if (folder.isOpen()) {
                    folder.close(false);
                }
            }
        }
        return expired;
    }

    /**
     * Tests whether the mailbox is in the configured folder scope.
     *
     * @param mailbox remote mailbox name or identifier
     * @param base inherited starting policy
     * @param separator delimiter between remote mailbox hierarchy components
     * @return true when the mailbox belongs to the configured scope
     */
    private static boolean inFolder(String mailbox, String base, char separator) {
        String name = canonicalMailbox(mailbox, separator);
        String root = canonicalMailbox(base, separator);
        return name.equals(root) || (separator != '\0' && name.startsWith(root + separator));
    }

    /**
     * Normalizes the server's special INBOX spelling for comparisons.
     *
     * @param name name used to register, select or present the item
     * @param separator delimiter between remote mailbox hierarchy components
     * @return mailbox name with the server's INBOX name normalized
     */
    private static String canonicalMailbox(String name, char separator) {
        int firstEnd = separator == '\0' ? -1 : name.indexOf(separator);
        String first = firstEnd < 0 ? name : name.substring(0, firstEnd);
        return first.equalsIgnoreCase("INBOX") ? "INBOX" + name.substring(first.length()) : name;
    }

    /**
     * Processes message UIDs within one mailbox and its current UIDVALIDITY.
     *
     * @param folder remote mailbox selected for UID-scoped synchronization
     * @param destination target location for the file or operation
     * @param counts accumulated synchronization or scan counters
     * @param progress callback receiving synchronization or scan progress
     * @param cutoff oldest timestamp exempt from retention
     * @return expired
     * @throws MessagingException if the mail message or server response cannot be processed
     * @throws IOException if archiving fails or the server inventory changes while it is being read
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private static List<ImapArchive.Key> fetchFolder(IMAPFolder folder, ImapArchive destination, Counts counts,
                                                     Consumer<Progress> progress, Instant cutoff)
            throws MessagingException, IOException, SQLException {
        long validity = folder.getUIDValidity();
        if (validity <= 0) {
            throw new MessagingException("Der Server lieferte keine gültige UIDVALIDITY.");
        }
        char separator = folder.getSeparator();
        String name = folder.getFullName();
        String mailbox = canonicalMailbox(name, separator);
        int total = folder.getMessageCount();
        var profile = new FetchProfile();
        profile.add(UIDFolder.FetchProfileItem.UID);
        profile.add(FetchProfile.Item.SIZE);
        var expired = new ArrayList<ImapArchive.Key>();
        if (cutoff != null) {
            profile.add(FetchProfile.Item.ENVELOPE);
        }
        var observed = new HashSet<Long>();
        boolean objectIds =
                destination.catalogMode()
                        && ((IMAPStore) folder.getStore()).hasCapability("OBJECTID");
        if(objectIds) profile.add(ObjectIdStore.PROFILE);
        for (int first = 1; first <= total; first += BATCH_SIZE) {
            ImapArchive.checkInterrupted();
            // Use the current sequence count when the server has removed messages since EXAMINE.
            int last = Math.min(Math.min(total, folder.getMessageCount()), first + BATCH_SIZE - 1);
            if (first > last) {
                break;
            }
            var messages = folder.getMessages(first, last);
            folder.fetch(messages, profile);
            for (var message : messages) {
                ImapArchive.checkInterrupted();
                if (message.isExpunged()) {
                    continue;
                }
                long uid = folder.getUID(message);
                if (uid <= 0 || uid > 0xffff_ffffL) {
                    throw new MessagingException(
                            "Der Server lieferte keine gültige Nachrichten-UID.");
                }
                var key = new ImapArchive.Key(mailbox, validity, uid);
                observed.add(uid);
                if (destination.catalogMode()) {
                    destination.identify(
                            key,
                            objectIds
                                    ? (String)
                                            ((IMAPMessage) message).getItem(ObjectIdStore.EMAIL_ID)
                                    : null,
                            separator);
                }
                if (destination.contains(key)) {
                    counts.reused++;
                    if (cutoff != null
                            && destination.previouslyPresent(key)
                            && expired(message, cutoff)) {
                        expired.add(key);
                    }
                } else {
                    var imap = (IMAPMessage) message;
                    long expected = imap.getSizeLong();
                    imap.setPeek(true);
                    try (var input = imap.getMimeStream()) {
                        if (destination.receive(key, separator, expected, input)) {
                            counts.saved++;
                        } else {
                            counts.reused++;
                        }
                    }
                }
                progress.accept(new Progress(name, counts.saved, counts.reused));
            }
        }
        if (destination.catalogMode()) {
            var inventory = new HashSet<Long>();
            for (var message : folder.getMessagesByUID(1,UIDFolder.LASTUID)) {
                if (!message.isExpunged()) inventory.add(folder.getUID(message));
            }
            if (!inventory.equals(observed))
                throw new IOException(
                        "IMAP-Bestand während des Abrufs geändert. Erneut abgleichen.");
            destination.scanned(mailbox);
        }
        return expired;
    }

    /**
     * Checks whether the message predates the configured retention cutoff.
     *
     * @param message message being processed or text displayed to the user
     * @param cutoff oldest timestamp exempt from retention
     * @return true when the message predates the retention cutoff
     * @throws MessagingException if the mail message or server response cannot be processed
     */
    private static boolean expired(Message message, Instant cutoff) throws MessagingException {
        var date = message.getReceivedDate();
        return date != null && !date.toInstant().isAfter(cutoff);
    }

    /**
     * Revalidates archived candidates before requesting UID-scoped server deletion.
     *
     * @param store connected IMAP store or local synchronization store
     * @param candidates entries awaiting eligibility or identity checks
     * @param cutoff oldest timestamp exempt from retention
     * @param destination target location for the file or operation
     * @param counts accumulated synchronization or scan counters
     * @param progress progress updates retained for the current mail operation
     * @param wholeAccount whether the inventory covers the entire remote account
     * @throws MessagingException if the mail message or server response cannot be processed
     * @throws SQLException if the archive catalog cannot execute the database operation
     * @throws IOException if the message exchange or local file access fails
     */
    private static void expire(
            IMAPStore store,
            List<Expiry> candidates,
            Instant cutoff,
            ImapArchive destination,
            Counts counts,
            Consumer<Progress> progress,
            boolean wholeAccount)
            throws MessagingException, SQLException, IOException {
        if (!store.hasCapability("UIDPLUS") && !store.hasCapability("IMAP4rev2")) {
            throw new MessagingException("Der IMAP-Server unterstützt kein gezieltes UID EXPUNGE.");
        }
        for (var batch : candidates) {
            ImapArchive.checkInterrupted();
            IMAPFolder folder = batch.folder();
            progress.accept(
                    new Progress(
                            "Aufbewahrung · " + folder.getFullName(), counts.saved, counts.reused));
            folder.open(Folder.READ_WRITE);
            try {
                Flags permanent = folder.getPermanentFlags();
                if (folder.getMode() != Folder.READ_WRITE || permanent == null
                        || !permanent.contains(Flags.Flag.DELETED)) {
                    throw new MessagingException(
                            "Löschen ist für diesen IMAP-Ordner nicht erlaubt.");
                }
                if (folder.getUIDValidity() != batch.keys().getFirst().validity()) {
                    counts.protectedMessages += batch.keys().size();
                    continue;
                }
                for (var key : batch.keys()) {
                    ImapArchive.checkInterrupted();
                    var message = (IMAPMessage) folder.getMessageByUID(key.uid());
                    if (message == null || message.isExpunged()) {
                        continue;
                    }
                    if (!expired(message, cutoff)) {
                        counts.protectedMessages++;
                        continue;
                    }
                    boolean alreadyDeleted = message.isSet(Flags.Flag.DELETED);
                    if (verifyBeforeDelete(message, key, destination)) {
                        destination.checkActive();
                        expungeUid(folder, message, key.uid(), alreadyDeleted);
                        destination.removed(key,wholeAccount);
                        counts.deleted++;
                    } else {
                        counts.protectedMessages++;
                    }
                }
            } finally {
                if (folder.isOpen()) {
                    folder.close(false);
                }
            }
        }
    }

    /**
     * Checks that the retained file still matches the message selected for expunge.
     *
     * @param message message being processed or text displayed to the user
     * @param key mailbox, UIDVALIDITY and UID identifying the remote message
     * @param destination target location for the file or operation
     * @return true if the observed contents still match the stored reference
     * @throws IOException if the message exchange or local file access fails
     * @throws MessagingException if the mail message or server response cannot be processed
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private static boolean verifyBeforeDelete(IMAPMessage message, ImapArchive.Key key, ImapArchive destination)
            throws IOException, MessagingException, SQLException {
        long size = message.getSizeLong();
        if (size <= 0) {
            return false;
        }
        message.setPeek(true);
        ImapArchive.Fingerprint serverBytes;
        try (var input = message.getMimeStream()) {
            serverBytes = ImapArchive.fingerprint(input);
        }
        return serverBytes.bytes() == size && destination.verifies(key, serverBytes);
    }

    /**
     * Expunges the target UID using the server's scoped IMAP operation.
     *
     * @param folder remote mailbox selected for UID-scoped synchronization
     * @param message message being processed or text displayed to the user
     * @param uid IMAP UID within its mailbox and UIDVALIDITY
     * @param alreadyDeleted whether the target UID already carried the deleted flag
     * @throws MessagingException if the mail message or server response cannot be processed
     * @throws IOException if the message exchange or local file access fails
     */
    private static void expungeUid(IMAPFolder folder, IMAPMessage message, long uid, boolean alreadyDeleted)
            throws MessagingException, IOException {
        ImapArchive.checkInterrupted();
        folder.doCommand(
                protocol -> {
                    if (!protocol.hasCapability("UIDPLUS")
                            && !protocol.hasCapability("IMAP4rev2")) {
                        throw new ProtocolException(
                                "Gezieltes UID EXPUNGE ist in dieser Verbindung nicht verfügbar.");
                    }
                    if (message.isExpunged()) {
                        throw new ProtocolException("Die IMAP-Nachricht ist nicht mehr vorhanden.");
                    }
                    try {
                        if (!alreadyDeleted) {
                            protocol.simpleCommand(
                                    "UID STORE " + uid + " +FLAGS.SILENT (\\Deleted)", null);
                        }
                        protocol.simpleCommand("UID EXPUNGE " + uid, null);
                        if (!message.isExpunged()) {
                            throw new ProtocolException(
                                    "Der Server hat die Löschung der UID "
                                            + uid
                                            + " nicht bestätigt.");
                        }
                    } catch (ProtocolException failure) {
                        if (!alreadyDeleted && !message.isExpunged()) {
                            try {
                                protocol.simpleCommand(
                                        "UID STORE " + uid + " -FLAGS.SILENT (\\Deleted)", null);
                            } catch (ProtocolException rollbackFailed) {
                                failure.addSuppressed(rollbackFailed);
                                throw new ProtocolException(
                                        "Löschung nicht bestätigt. Die UID "
                                                + uid
                                                + " kann als gelöscht markiert sein.",
                                        failure);
                            }
                        }
                        throw failure;
                    }
                    return null;
                });
    }

    /** Counters accumulated while fetching, verifying and expiring IMAP messages. */
    private static final class Counts {

        /** Creates an instance of {@code Counts}. */
        private Counts() {}

        /** Count of messages persisted during synchronization. */
        private int saved;
        /** Count of messages satisfied by an already verified archive copy. */
        private int reused;
        /** Number of remote messages removed by the retention pass. */
        private int deleted;
        /** Count of retention candidates preserved by verification or permission checks. */
        private int protectedMessages;
    }
}
