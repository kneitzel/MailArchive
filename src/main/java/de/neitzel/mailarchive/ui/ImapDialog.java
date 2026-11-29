package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.Messages;
import de.neitzel.mailarchive.archive.ImapImport.Security;
import de.neitzel.mailarchive.archive.ImapImport.Settings;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.stage.Window;

/** Edits connection, mailbox and retention options for an IMAP import. */
final class ImapDialog {
    /** Localized strings used by the IMAP dialog. */
    private static final Messages TEXTS = MailLanguage.LANGUAGES.forClass(ImapDialog.class);

    /** Restricts construction to the static operations on this type. */
    private ImapDialog() {}

    /**
     * Accepted IMAP settings and transient password supplied by the user.
     *
     * @param settings configuration values used for the operation
     * @param password credential supplied for this connection
     */
    record Login(Settings settings, String password) {
        /** {@inheritDoc} */
        @Override
        public String toString() {
            return "IMAP login";
        }
    }

    /**
     * Shows the IMAP account editor and returns the accepted settings and password.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param previous previous connection settings used to prefill the dialog
     * @param settingsOnly whether to collect settings without synchronizing
     * @return matching entry when present
     */
    static java.util.Optional<Login> show(Window owner, Settings previous, boolean settingsOnly) {
        var dialog = new Dialog<Login>();
        dialog.initOwner(owner);
        dialog.setTitle(settingsOnly ? TEXTS.text("server.imapSettings") : TEXTS.text("server.imapFetch"));
        dialog.setHeaderText(settingsOnly ? TEXTS.text("server.session") : TEXTS.text("server.import"));
        var run = new ButtonType(settingsOnly ? TEXTS.text("server.save") : TEXTS.text("server.fetch"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(run, ButtonType.CANCEL);

        var host = new TextField(previous == null ? "" : previous.host());
        host.setPromptText("imap.beispiel.de");
        host.setId("imap-host");
        var user = new TextField(previous == null ? "" : previous.user());
        user.setId("imap-user");
        var password = new PasswordField();
        password.setId("imap-password");
        var security = new ComboBox<Security>();
        security.getItems().setAll(Security.values());
        security.setValue(previous == null ? Security.TLS : previous.security());
        var port = new TextField(Integer.toString(previous == null ? Security.TLS.defaultPort() : previous.port()));
        port.setId("imap-port");
        security.valueProperty().addListener((property, old, value) ->
                port.setText(Integer.toString(value.defaultPort())));
        var folders = new TextArea(previous == null ? "INBOX" : String.join("\n", previous.folders()));
        folders.setId("imap-folders");
        folders.setPrefRowCount(3);
        folders.setPromptText(TEXTS.text("server.folderLine"));
        var help = new Label(TEXTS.text("server.folderHelp"));
        help.setWrapText(true);
        var retention = new TextField(previous == null || previous.retentionDays() == 0
                ? "" : Integer.toString(previous.retentionDays()));
        retention.setId("imap-retention");
        retention.setPromptText(TEXTS.text("server.off"));
        var retentionHelp = new Label(TEXTS.text("server.retentionWarning"));
        retentionHelp.setWrapText(true);
        var validation = new Label();
        validation.setWrapText(true);
        validation.setStyle("-fx-text-fill: #922b21;");

        var fields = new GridPane();
        fields.setHgap(10);
        fields.setVgap(9);
        fields.setPadding(new Insets(10, 0, 0, 0));
        add(fields, 0, "Server", host);
        add(fields, 1, TEXTS.text("server.encryption"), security);
        add(fields, 2, "Port", port);
        add(fields, 3, TEXTS.text("server.user"), user);
        if (!settingsOnly) add(fields, 4, TEXTS.text("server.secret"), password);
        add(fields, 5, TEXTS.text("server.folders"), folders);
        fields.add(help, 1, 6);
        add(fields, 7, TEXTS.text("server.retention"), retention);
        fields.add(retentionHelp, 1, 8);
        fields.add(validation, 1, 9);
        dialog.getDialogPane().setContent(fields);
        dialog.getDialogPane().setPrefWidth(490);

        var submission = new javafx.beans.property.SimpleObjectProperty<Settings>();
        var runButton = (Button) dialog.getDialogPane().lookupButton(run);
        if (!settingsOnly) runButton.textProperty().bind(javafx.beans.binding.Bindings.createStringBinding(
                () -> retention.getText().strip().matches("[0-9]*[1-9][0-9]*")
                        ? TEXTS.text("server.delete") : TEXTS.text("server.fetch"), retention.textProperty()));
        runButton.addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                int number;
                try {
                    number = Integer.parseInt(port.getText().strip());
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException(TEXTS.text("validation.port"));
                }
                if (!settingsOnly && password.getText().isEmpty()) {
                    throw new IllegalArgumentException(TEXTS.text("validation.password"));
                }
                var scope = folders.getText().lines().map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
                int days = 0;
                if (!retention.getText().isBlank()) {
                    try {
                        String value = retention.getText().strip();
                        if (!value.matches("[0-9]+")) {
                            throw new NumberFormatException();
                        }
                        days = Integer.parseInt(value);
                    } catch (NumberFormatException invalid) {
                        throw new IllegalArgumentException("Bitte bei der Aufbewahrung ganze Tage eingeben.");
                    }
                }
                submission.set(new Settings(host.getText(), number, security.getValue(), user.getText(), scope, days));
            } catch (IllegalArgumentException invalid) {
                validation.setText(invalid.getMessage());
                event.consume();
            }
        });
        dialog.setResultConverter(action -> action == run ? new Login(submission.get(), password.getText()) : null);
        var result = dialog.showAndWait();
        password.clear();
        return result;
    }

    /**
     * Adds a labeled input to the connection settings grid.
     *
     * @param grid DataGrid whose presentation or selection is accessed
     * @param row row number in the settings grid
     * @param text text to parse, index or display
     * @param field name or control for the value being accessed
     */
    private static void add(GridPane grid, int row, String text, javafx.scene.control.Control field) {
        var label = new Label(text);
        label.setLabelFor(field);
        field.setMaxWidth(Double.MAX_VALUE);
        GridPane.setHgrow(field, Priority.ALWAYS);
        grid.addRow(row, label, field);
    }
}
