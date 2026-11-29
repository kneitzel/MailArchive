package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.Messages;
import de.neitzel.mailarchive.archive.MessageReader;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebView;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.function.Consumer;

/** Displays message headers, message body and selectable attachments. */
final class MessagePane extends BorderPane {
    /** Localized strings used by the message pane. */
    private static final Messages TEXTS = MailLanguage.LANGUAGES.forClass(MessagePane.class);

    /** Formatter for date time in the archive interface. */
    static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(java.util.Locale.GERMAN).withZone(ZoneId.systemDefault());

    /** Control used to display or edit browser in message pane. */
    private final WebView browser = new WebView();
    /** Control used to display or edit plain in message pane. */
    private final TextArea plain = new TextArea();
    /** Control used to display or edit attachments in message pane. */
    private final ListView<MessageReader.Attachment> attachments = new ListView<>();
    /** Control used to display or edit modes in message pane. */
    private final TabPane modes = new TabPane();
    /** Control used to display or edit subject in message pane. */
    private final Label subject = new Label();
    /** Control used to display or edit from in message pane. */
    private final Label from = new Label();
    /** Control used to display or edit to in message pane. */
    private final Label to = new Label();
    /** Control used to display or edit cc in message pane. */
    private final Label cc = new Label();
    /** Control used to display or edit date in message pane. */
    private final Label date = new Label();
    /** Control used to display or edit notice in message pane. */
    private final Label notice = new Label();
    /** Control used to display or edit empty in message pane. */
    private final Label empty = new Label();
    /** Display area for message envelope fields. */
    private final VBox header;
    /** Message or sample document body for presentation. */
    private final VBox body;
    /** Tab containing the sanitized HTML alternative of the current message. */
    private final Tab htmlTab = new Tab("HTML", browser);
    /** Tab presenting the plain-text alternative of the selected message. */
    private final Tab plainTab = new Tab("", plain);
    /** Tab exposing the message's available attachments. */
    private final Tab attachmentsTab;

    /**
     * Initializes the message pane with the supplied save attachment.
     *
     * @param saveAttachment callback exporting the selected attachment
     * @param openAttachment callback opening the selected attachment externally
     */
    MessagePane(Consumer<MessageReader.Attachment> saveAttachment,
                Consumer<MessageReader.Attachment> openAttachment) {
        getStyleClass().add("preview-pane");
        plainTab.textProperty().bind(TEXTS.observable("message.plain"));
        setMinWidth(260);
        setId("message-pane");
        subject.getStyleClass().add("message-title");
        subject.setWrapText(true);
        header = new VBox(5, subject, from, to, cc, date);
        header.getStyleClass().add("message-header");
        for (Label field : new Label[] {from, to, cc, date}) {
            field.getStyleClass().add("message-meta");
            field.setWrapText(true);
            field.setMaxHeight(55);
        }

        browser.setContextMenuEnabled(false);
        browser.getEngine().setJavaScriptEnabled(false);
        browser.getEngine().setCreatePopupHandler(options -> null);
        browser.setId("html-preview");
        plain.setEditable(false);
        plain.setWrapText(true);
        plain.setId("text-preview");
        plain.setAccessibleText(TEXTS.text("message.body"));
        attachments.setPlaceholder(new Label(TEXTS.text("message.noAttachments")));
        attachments.setAccessibleText(TEXTS.text("message.attachments"));
        attachments.setId("attachments");
        Button save = new Button();
        save.textProperty().bind(TEXTS.observable("attachment.save"));
        save.setId("save-attachment");
        save.disableProperty().bind(attachments.getSelectionModel().selectedItemProperty().isNull());
        save.setOnAction(event -> saveAttachment.accept(attachments.getSelectionModel().getSelectedItem()));
        Button open = new Button();
        open.textProperty().bind(TEXTS.observable("attachment.open"));
        open.setId("open-attachment");
        open.setAccessibleText(TEXTS.text("attachment.viewer"));
        open.setTooltip(new javafx.scene.control.Tooltip(TEXTS.text("attachment.formats")));
        open.disableProperty().bind(javafx.beans.binding.Bindings.createBooleanBinding(() -> {
            var attachment = attachments.getSelectionModel().getSelectedItem();
            return attachment == null || attachment.viewerExtension().isEmpty();
        }, attachments.getSelectionModel().selectedItemProperty()));
        open.setOnAction(event -> openAttachment.accept(attachments.getSelectionModel().getSelectedItem()));
        var actions = new HBox(7, open, save);
        actions.setPadding(new Insets(8));
        attachmentsTab = new Tab(TEXTS.text("message.attachments"), new BorderPane(attachments, null, null, actions, null));
        modes.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        modes.setAccessibleText(TEXTS.text("message.contents"));
        VBox.setVgrow(modes, Priority.ALWAYS);
        notice.getStyleClass().add("message-notice");
        notice.setWrapText(true);
        notice.managedProperty().bind(notice.visibleProperty());
        body = new VBox(notice, modes);

        empty.getStyleClass().add("empty-message");
        empty.setWrapText(true);
        clear(TEXTS.text("message.pick"));
    }

    /**
     * Releases the displayed message body and resets its attachments and headers.
     *
     * @param message message being processed or text displayed to the user
     */
    void clear(String message) {
        if (getCenter() == body) {
            browser.getEngine().getLoadWorker().cancel();
            browser.getEngine().loadContent("");
            plain.clear();
            attachments.getItems().clear();
            modes.getTabs().clear();
        }
        empty.setText(message);
        setTop(null);
        setCenter(empty);
    }

    /**
     * Presents the prepared headers, message body and attachment selection.
     *
     * @param preview prepared content for display before committing or opening
     */
    void display(MessageReader.Preview preview) {
        var info = preview.headers();
        subject.setText(info.subject().isBlank() ? TEXTS.text("message.noSubject") : info.subject());
        headerValue(from, TEXTS.text("message.from"), info.sender());
        headerValue(to, TEXTS.text("message.to"), info.recipient());
        headerValue(cc, "CC", info.cc());
        headerValue(date, TEXTS.text("message.date"), info.sent() == null ? "" : DATE_TIME.format(info.sent()));
        notice.setText(TEXTS.text("message.truncated"));
        notice.setVisible(preview.truncated());
        modes.getTabs().clear();
        if (!preview.html().isBlank()) {
            browser.getEngine().loadContent(preview.html(), "text/html");
            modes.getTabs().add(htmlTab);
        }
        if (!preview.plain().isBlank() || preview.html().isBlank()) {
            plain.setText(preview.plain().isBlank() ? TEXTS.text("message.noBody")
                    : preview.plain());
            plain.positionCaret(0);
            modes.getTabs().add(plainTab);
        }
        attachments.getItems().setAll(preview.attachments());
        attachmentsTab.setText(TEXTS.text("message.attachmentsCount", preview.attachments().size()));
        modes.getTabs().add(attachmentsTab);
        modes.getSelectionModel().selectFirst();
        setTop(header);
        setCenter(body);
    }

    /**
     * Builds the displayed value of the message header.
     *
     * @param field name or control for the value being accessed
     * @param name name used to register, select or present the item
     * @param value value to apply or decode
     */
    private static void headerValue(Label field, String name, String value) {
        field.setText(name + ": " + value);
        field.setVisible(!value.isBlank());
        field.setManaged(!value.isBlank());
    }
}
