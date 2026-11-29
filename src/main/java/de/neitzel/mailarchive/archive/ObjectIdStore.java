package de.neitzel.mailarchive.archive;

import jakarta.mail.FetchProfile;
import jakarta.mail.Session;
import jakarta.mail.URLName;

import org.eclipse.angus.mail.iap.ParsingException;
import org.eclipse.angus.mail.iap.ProtocolException;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.eclipse.angus.mail.imap.protocol.FetchItem;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.IMAPProtocol;

import java.io.IOException;

/** Registers the optional RFC 8474 EMAILID response with the Angus FETCH parser. */
final class ObjectIdStore extends IMAPStore {
    /** Profile used by object identifier store. */
    static final FetchProfile.Item PROFILE = new FetchProfile.Item("EMAILID") {};
    /** Email identifier used by object identifier store. */
    static final FetchItem EMAIL_ID =
            new FetchItem("EMAILID", PROFILE) {
                @Override
                public Object parseItem(FetchResponse response) throws ParsingException {
                    String[] values = response.readAtomStringList();
                    if (values == null
                            || values.length != 1
                            || !values[0].matches("[A-Za-z0-9_-]{1,255}"))
                        throw new ParsingException("Ungültige IMAP EMAILID.");
                    return values[0];
                }
            };

    /**
     * Initializes the object identifier store with the supplied session.
     *
     * @param session current archive or preview session
     */
    ObjectIdStore(Session session) {
        super(session, new URLName("imap", null, -1, null, null, null));
    }

    /** {@inheritDoc} */
    @Override
    protected IMAPProtocol newIMAPProtocol(String host, int port)
            throws IOException, ProtocolException {
        return new IMAPProtocol(name, host, port, session.getProperties(), isSSL, logger) {
            @Override
            public FetchItem[] getFetchItems() {
                return new FetchItem[] {EMAIL_ID};
            }
        };
    }
}
