package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.Messages;
import com.github.javakeyring.Keyring;

import de.neitzel.mailarchive.archive.ArchiveDatabase;
import de.neitzel.mailarchive.archive.ImapImport;

import javafx.scene.control.*;
import javafx.scene.layout.GridPane;
import javafx.stage.Window;

import java.net.URI;
import java.util.*;

/** Collects connection details and returns the selected credentials when the dialog is accepted. */
final class ConnectionDialog {

    /** Creates an instance of {@code ConnectionDialog}. */
    ConnectionDialog() {}

    /** Localized strings used by the connection dialog. */
    private static final Messages TEXTS = MailLanguage.LANGUAGES.forClass(ConnectionDialog.class);

    /**
     * Accepted connection profile, authentication secret and credential-storage choice.
     *
     * @param profile server settings and synchronization scope for the account
     * @param secret credential used to authenticate the connection
     * @param remember whether the credential or selection should be persisted
     */
    record Login(ArchiveDatabase.Profile profile, String secret, boolean remember) {
        /** {@inheritDoc} */
        @Override
        public String toString() {
            return profile.protocol();
        }

        /**
         * Obtains the credential associated with the selected account profile.
         *
         * @param source configured mail synchronization source and its profile
         * @return credential used to authenticate the connection
         * @throws Exception if the underlying operation cannot be completed
         */
        String credential(ArchiveDatabase.Source source) throws Exception {
            if (!secret.isEmpty() && !remember) return secret;
            // Bind credentials to the actual service identity even for a copied catalog.
            var key =
                    source.id()
                            + "-"
                            + UUID.nameUUIDFromBytes(
                                    (profile.protocol()
                                                    + "\n"
                                                    + profile.endpoint()
                                                    + "\n"
                                                    + profile.port()
                                                    + "\n"
                                                    + profile.user()
                                                    + "\n"
                                                    + profile.security())
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (var ring = Keyring.create()) {
                if (!secret.isEmpty()) ring.setPassword("de.neitzel.MailArchive", key, secret);
                String value =
                        secret.isEmpty() ? ring.getPassword("de.neitzel.MailArchive", key) : secret;
                if (value == null || value.isEmpty())
                    throw new IllegalArgumentException(TEXTS.text("validation.credentials"));
                return value;
            }
        }
    }

    /**
     * Collects credentials and confirmation for synchronization of a configured source.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param source configured mail synchronization source and its profile
     * @return accepted credentials and connection settings
     */
    static Optional<Login> synchronize(Window owner, ArchiveDatabase.Source source) {
        var profile = source.profile();
        var dialog = new Dialog<Login>();
        dialog.initOwner(owner);
        dialog.setTitle(TEXTS.text("server.sync"));
        dialog.setHeaderText(profile.protocol() + " · " + profile.endpoint());
        var secret = new PasswordField();
        secret.setPromptText(TEXTS.text("server.savedSecret"));
        var retention = new Label(profile.days() == 0 ? TEXTS.text("server.noDelete")
                : TEXTS.text("server.days", profile.days()));
        var fields = new javafx.scene.layout.VBox(8, retention, new Label(TEXTS.text("server.password")), secret);
        dialog.getDialogPane().setContent(fields);
        var run = new ButtonType(profile.days() == 0 ? TEXTS.text("server.fetch") : TEXTS.text("server.delete"),
                ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(run, ButtonType.CANCEL);
        dialog.setResultConverter(action -> action == run ? new Login(profile, secret.getText(), false) : null);
        var login = dialog.showAndWait();
        secret.clear();
        return login;
    }

    /**
     * Opens the profile editor and returns an accepted login configuration.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param source configured mail synchronization source and its profile
     * @return accepted credentials and connection settings
     */
    static Optional<Login> settings(Window owner, ArchiveDatabase.Source source) {
        var p = source == null ? null : source.profile();
        var dialog = new Dialog<Login>();
        dialog.initOwner(owner);
        dialog.setTitle(TEXTS.text("server.connection"));
        var protocol = new ComboBox<String>();
        protocol.getItems().addAll("IMAP", "JMAP");
        protocol.setValue(p == null ? "IMAP" : p.protocol());
        var endpoint = new TextField(p == null ? "" : p.endpoint());
        var user = new TextField(p == null ? "" : p.user());
        var port = new TextField(p == null ? "993" : Integer.toString(p.port()));
        var security = new ComboBox<String>();
        var account = new TextField(p == null ? "" : p.remoteAccount());
        account.setPromptText(TEXTS.text("server.primary"));
        var folders = new TextArea(p == null ? "" : String.join("\n", p.folders()));
        folders.setPrefRowCount(2);
        folders.setPromptText(TEXTS.text("server.folderHint"));
        var days = new TextField(p == null ? "0" : Integer.toString(p.days()));
        var secret = new PasswordField();
        secret.setPromptText(TEXTS.text("server.savedSecret"));
        var remember = new CheckBox(TEXTS.text("server.keychain"));
        secret.disableProperty().bind(remember.selectedProperty().not());
        secret.setPromptText(TEXTS.text("server.newSecret"));
        Runnable modes =
                () -> {
                    boolean imap = protocol.getValue().equals("IMAP");
                    security.getItems()
                            .setAll(imap ? List.of("TLS", "STARTTLS") : List.of("Bearer", "Basic"));
                    security.getSelectionModel().selectFirst();
                    port.setDisable(!imap);
                    account.setDisable(imap);
                    endpoint.setPromptText(
                            imap
                                    ? "imap.example.org"
                                    : "https://mail.example.org/.well-known/jmap");
                };
        modes.run();
        if (p != null) security.setValue(p.security());
        protocol.setOnAction(
                event -> {
                    modes.run();
                    endpoint.clear();
                    account.clear();
                    days.setText("0");
                    secret.clear();
                    port.setText("993");
                });
        security.setOnAction(
                event -> {
                    if (protocol.getValue().equals("IMAP"))
                        port.setText("STARTTLS".equals(security.getValue()) ? "143" : "993");
                });
        var fields = new GridPane();
        fields.setHgap(10);
        fields.setVgap(7);
        fields.addRow(0, new Label(TEXTS.text("server.protocol")), protocol);
        fields.addRow(1, new Label(TEXTS.text("server.endpoint")), endpoint);
        fields.addRow(2, new Label(TEXTS.text("server.tls")), security);
        fields.addRow(3, new Label(TEXTS.text("server.port")), port);
        fields.addRow(4, new Label(TEXTS.text("server.user")), user);
        fields.addRow(5, new Label(TEXTS.text("server.jmap")), account);
        fields.addRow(6, new Label(TEXTS.text("server.password")), secret);
        fields.add(remember, 1, 7);
        fields.addRow(8, new Label(TEXTS.text("server.scope")), folders);
        fields.addRow(9, new Label(TEXTS.text("server.retention")), days);
        var error = new Label();
        error.setWrapText(true);
        fields.add(new Label(TEXTS.text("server.retentionHelp")), 1, 10);
        fields.add(error, 1, 11);
        dialog.getDialogPane().setContent(fields);
        var run = new ButtonType(TEXTS.text("server.save"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(run, ButtonType.CANCEL);
        var button = (Button) dialog.getDialogPane().lookupButton(run);
        var result = new javafx.beans.property.SimpleObjectProperty<Login>();
        button.addEventFilter(
                javafx.event.ActionEvent.ACTION,
                event -> {
                    try {
                        if (remember.isSelected() && secret.getText().isEmpty())
                            throw new IllegalArgumentException(TEXTS.text("validation.token"));
                        int age =
                                days.getText().isBlank()
                                        ? 0
                                        : Integer.parseInt(days.getText().strip());
                        var scope =
                                folders.getText()
                                        .lines()
                                        .map(String::strip)
                                        .filter(x -> !x.isEmpty())
                                        .distinct()
                                        .toList();
                        ArchiveDatabase.Profile profile;
                        if (protocol.getValue().equals("IMAP")) {
                            profile =
                                    ArchiveDatabase.Profile.imap(
                                            new ImapImport.Settings(
                                                    endpoint.getText(),
                                                    Integer.parseInt(port.getText()),
                                                    ImapImport.Security.valueOf(
                                                            security.getValue()),
                                                    user.getText(),
                                                    scope,
                                                    age));
                        } else {
                            URI uri = URI.create(endpoint.getText().strip());
                            if (!"https".equalsIgnoreCase(uri.getScheme())
                                    || uri.getHost() == null
                                    || uri.getUserInfo() != null)
                                throw new IllegalArgumentException(
                                        TEXTS.text("validation.url"));
                            profile =
                                    new ArchiveDatabase.Profile(
                                            "JMAP",
                                            uri.toString(),
                                            user.getText().strip(),
                                            account.getText().strip(),
                                            0,
                                            security.getValue(),
                                            scope,
                                            age);
                        }
                        result.set(new Login(profile, remember.isSelected() ? secret.getText() : "", remember.isSelected()));
                    } catch (RuntimeException invalid) {
                        error.setText(TEXTS.text("validation.connection", invalid.getMessage()));
                        event.consume();
                    }
                });
        dialog.setResultConverter(b -> b == run ? result.get() : null);
        var login = dialog.showAndWait();
        secret.clear();
        return login;
    }
}
