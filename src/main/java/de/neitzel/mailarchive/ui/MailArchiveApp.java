package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.LanguageMenu;
import de.neitzel.fx.i18n.Messages;
import de.neitzel.core.config.ApplicationDirectories;
import de.neitzel.fx.control.StatusBar;
import de.neitzel.fx.view.DataGrid;
import de.neitzel.fx.view.ResultColumn;
import de.neitzel.fx.view.ResultRow;
import de.neitzel.grid.GridCoordinator;
import de.neitzel.mailarchive.archive.ArchiveDatabase;
import de.neitzel.mailarchive.archive.ArchiveFolder;
import de.neitzel.mailarchive.archive.ArchiveIndex;
import de.neitzel.fx.docking.Dockable;
import de.neitzel.fx.docking.DockableId;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.MenuBar;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import de.neitzel.mailarchive.archive.ImapImport;
import de.neitzel.mailarchive.archive.JmapImport;
import de.neitzel.mailarchive.archive.MessageReader;

import javafx.application.Application;
import javafx.concurrent.Task;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.scene.control.SeparatorMenuItem;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.binding.Bindings;
import de.neitzel.fx.control.PlatformMenuBar;

import lombok.extern.slf4j.Slf4j;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the mail browser window, selection and asynchronous indexing and import operations. */
@Slf4j
public final class MailArchiveApp extends Application {

    /** Creates an instance of {@code MailArchiveApp}. */
    public MailArchiveApp() {}

    /** Localized strings used by the mail archive app. */
    private static final Messages TEXTS = MailLanguage.LANGUAGES.forClass(MailArchiveApp.class);

    /** Formatter for short date in the archive interface. */
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu")
            .withZone(java.time.ZoneId.systemDefault());
    /**
     * Defines the result columns displayed by the archive search grid.
     *
     * @return ordered results
     */
    private static List<ResultColumn> columns() {
        return List.of(
            new ResultColumn("DATE", TEXTS.text("message.date"), 92, 70, 165, -1),
            new ResultColumn("SUBJECT", TEXTS.text("message.subject"), 254, 130, 520, -1),
            new ResultColumn("SENDER", TEXTS.text("message.from"), 150, 85, 400, -1),
            new ResultColumn("RECIPIENT", TEXTS.text("message.to"), 140, 85, 400, -1));
    }

    /** Messages in the requested mailbox or result. */
    private final MessageReader messages = new MessageReader();
    /** Executor for background mail archive app work. */
    private final ExecutorService indexing =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("archive-index").factory());
    /** Executor for background mail archive app work. */
    private final ExecutorService reading = Executors.newVirtualThreadPerTaskExecutor();
    /** Current set of completed matches or operation results. */
    private final StackPane results = new StackPane();
    /** Control used to display or edit folders in mail archive app. */
    private final TreeView<String> folders = new TreeView<>();
    /** Control used to display or edit query in mail archive app. */
    private final TextField query = new TextField();
    /** Control used to display or edit advanced in mail archive app. */
    private final CheckBox advanced = new CheckBox();
    /** Control used to display or edit search in mail archive app. */
    private final Button search = new Button();
    /** Control used to display or edit reset in mail archive app. */
    private final Button reset = new Button();
    /** Observable archive busy used by mail archive app. */
    private final SimpleBooleanProperty archiveBusy = new SimpleBooleanProperty();
    /** Example synchronization source selected for the office mail account. */
    private final Button imap = new Button(TEXTS.text("action.imap"));
    /** Docking workspace that owns the open views and their activation state. */
    private final ArchiveWorkspace workspace = new ArchiveWorkspace();
    /** User-level archive or catalog history used by the recent-items menu. */
    private final RecentDatabases history = MailLanguage.SETTINGS;
    /** Control used to display or edit settings in mail archive app. */
    private final Button settings = new Button();
    /** Control used to display or edit connection summary in mail archive app. */
    private final Label connectionSummary = new Label();
    /** Control used to display or edit configured in mail archive app. */
    private final ListView<ArchiveDatabase.Account> configured = new ListView<>();
    /** Callback receiving a refreshed snapshot of the simulated trash. */
    private final Button update = new Button();
    /** Control used to display or edit rebuild in mail archive app. */
    private final Button rebuild = new Button();
    /** Control used to display or edit archive name in mail archive app. */
    private final Label archiveName = new Label(TEXTS.text("archive.none"));
    /** Current operation or selection message shown in the view. */
    private final Label status = new Label(TEXTS.text("status.ready"));
    /** Control used to display or edit search status in mail archive app. */
    private final Label searchStatus = new Label();
    /** Recipient of progress updates or saved reading position. */
    private final ProgressIndicator progress = new ProgressIndicator();

    /** Control used to display or edit stage in mail archive app. */
    private Stage stage;
    /** Prepared content for display before committing or opening. */
    private MessageView preview;
    /** Message previews retained until their docking tabs close. */
    private final java.util.Set<MessageView> openMessages = new java.util.HashSet<>();
    /** Search index for the active mail archive. */
    private ArchiveIndex index;
    /** DataGrid displaying the current archive result set. */
    private DataGrid<String, ArchiveIndex.Hit> grid;
    /** Running background operation that prevents conflicting archive changes. */
    private Task<?> archiveJob;
    /** Most recently accepted IMAP settings used to prefill the next import. */
    private ImapImport.Settings lastImapSettings;
    /** Query, account scope and folder filters for the visible result grid. */
    private ArchiveIndex.Criteria currentCriteria;
    /** Whether repopulating tree applies to the current mail archive app. */
    private boolean repopulatingTree;
    /** Filesystem location of export directory for mail archive app. */
    private Path exportDirectory;
    /** SQLite catalog used to resolve archive identities. */
    private ArchiveDatabase catalog;
    /** Control used to display or edit accounts in mail archive app. */
    private final ComboBox<ArchiveDatabase.Account> accounts = new ComboBox<>();
    /** Control used to display or edit add account in mail archive app. */
    private final Button addAccount = new Button();
    /** Control used to display or edit relocate in mail archive app. */
    private final Button relocate = new Button();
    /** Control used to display or edit all accounts in mail archive app. */
    private final CheckBox allAccounts = new CheckBox();
    /** Whether selecting account applies to the current mail archive app. */
    private boolean selectingAccount;

    /**
     * Launches the JavaFX application with the archive arguments supplied by the operating system.
     *
     * @param args arguments supplied at application launch
     */
    public static void main(String[] args) {
        launch(args);
    }

    /** {@inheritDoc} */
    @Override
    public void start(Stage window) {
        stage = window;
        advanced.textProperty().bind(TEXTS.observable("search.syntax"));
        search.textProperty().bind(TEXTS.observable("action.search"));
        reset.textProperty().bind(TEXTS.observable("action.clear"));
        settings.textProperty().bind(TEXTS.observable("action.settings"));
        update.textProperty().bind(TEXTS.observable("action.refresh"));
        rebuild.textProperty().bind(TEXTS.observable("action.rebuild"));
        addAccount.textProperty().bind(TEXTS.observable("action.addAccount"));
        relocate.textProperty().bind(TEXTS.observable("action.relocate"));
        allAccounts.textProperty().bind(TEXTS.observable("search.allAccounts"));
        preview = new MessageView();
        var layout = new BorderPane();
        layout.setCenter(workspace.pane);
        layout.setBottom(statusBar());

        setEnabled(false);
        results.getChildren().add(placeholder(TEXTS.text("archive.prompt")));
        var scene = new Scene(layout, 1330, 810);
        scene.getStylesheets()
                .add(
                        Objects.requireNonNull(getClass().getResource("mail-archive.css"))
                                .toExternalForm());
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN), () -> {
            if (index != null) {
                workspace.showView("list");
                query.requestFocus();
                query.selectAll();
            }
        });
        stage.setScene(scene);
        stage.titleProperty().bind(TEXTS.observable("app.title"));
        stage.setMinWidth(905);
        stage.setMinHeight(480);
        workspace.attach(stage, this::menuBar);
        workspace.view("configuration", "view.config", configurationPane(), "navigation", ArchiveWorkspace.GEAR);
        workspace.view("folders", "view.folders", sidebar(), "navigation", ArchiveWorkspace.TREE);
        workspace.view("preview", "view.preview", preview.pane, "preview", null);
        workspace.view("list", "view.list", searchPane(), "messages", null);
        layout.setTop(new VBox(menuBar(stage), toolbar()));
        stage.show();

        List<String> arguments = getParameters().getUnnamed();
        if (!arguments.isEmpty()) {
            Path path = Path.of(arguments.getFirst());
            if (Files.isDirectory(path)) load(path); else useDatabase(stage, path, false);
        } else {
            try {
                history.paths().stream().findFirst().filter(Files::isRegularFile)
                        .ifPresent(path -> useDatabase(stage, path, false));
            } catch (IOException failure) {
                showError(TEXTS.text("error.lastDb"), failure);
            }
        }
    }

    /**
     * Builds the localized archive, account and view menus.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @return localized menu bar for the current mail browser
     */
    private MenuBar menuBar(Window owner) {
        var open = new MenuItem();
        open.textProperty().bind(TEXTS.observable("menu.open"));
        var create = new MenuItem();
        create.textProperty().bind(TEXTS.observable("menu.new"));
        var recent = new Menu();
        recent.textProperty().bind(TEXTS.observable("menu.recent"));
        open.disableProperty().bind(archiveBusy);
        create.disableProperty().bind(archiveBusy);
        recent.disableProperty().bind(archiveBusy.or(Bindings.isEmpty(recent.getItems())));
        open.setOnAction(event -> chooseDatabase(owner, false));
        open.setAccelerator(new KeyCodeCombination(KeyCode.O, KeyCombination.SHORTCUT_DOWN));
        create.setOnAction(event -> chooseDatabase(owner, true));
        create.setAccelerator(new KeyCodeCombination(KeyCode.N, KeyCombination.SHORTCUT_DOWN));
        var file = new Menu();
        file.textProperty().bind(TEXTS.observable("menu.file"));
        file.getItems().addAll(create, open, recent);
        file.setOnShowing(event -> populateRecent(owner, recent));
        if (owner != stage) {
            var close = new MenuItem();
            close.textProperty().bind(TEXTS.observable("menu.close"));
            close.setAccelerator(new KeyCodeCombination(KeyCode.W, KeyCombination.SHORTCUT_DOWN));
            close.setOnAction(event -> owner.fireEvent(new WindowEvent(owner, WindowEvent.WINDOW_CLOSE_REQUEST)));
            file.getItems().addAll(new SeparatorMenuItem(), close);
        }
        var quit = new MenuItem();
        quit.textProperty().bind(TEXTS.observable("menu.quit"));
        quit.setOnAction(event -> workspace.quit());
        return PlatformMenuBar.create(file, quit, workspace.viewsMenu(),
                LanguageMenu.create(MailLanguage.LANGUAGES, () -> owner,
                        MailLanguage::remember, java.util.Locale.GERMAN, java.util.Locale.ENGLISH));
    }

    /**
     * Rebuilds the recent archive or catalog menu from saved locations.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param recent recent locations supplied to the menu
     */
    private void populateRecent(Window owner, Menu recent) {
        recent.getItems().clear();
        try {
            for (var path : history.paths()) {
                var item = new MenuItem(path.toString());
                item.setDisable(!Files.isRegularFile(path));
                item.setOnAction(event -> useDatabase(owner, path, false));
                recent.getItems().add(item);
            }
        } catch (IOException failure) {
            showError(owner, TEXTS.text("error.history"), failure);
        }
    }

    /**
     * Builds the account configuration controls for the archive window.
     *
     * @return panel
     */
    private VBox configurationPane() {
        configured.setId("configured-accounts");
        configured.setItems(accounts.getItems());
        configured.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(ArchiveDatabase.Account account, boolean empty) {
                super.updateItem(account, empty);
                setText(empty || account == null ? null : account.name() + "\n" + account.root());
                setWrapText(true);
            }
        });
        configured.getSelectionModel().selectedItemProperty().addListener((obs, old, value) -> {
            if (!selectingAccount && archiveJob == null && value != null && !value.equals(accounts.getValue()))
                accounts.setValue(value);
        });
        connectionSummary.setWrapText(true);
        settings.setOnAction(event -> configureServer());
        var heading = new Label();
        heading.textProperty().bind(TEXTS.observable("view.config"));
        heading.getStyleClass().add("section-title");
        var panel = new VBox(9, heading, new Label(TEXTS.text("config.accounts")),
                configured, addAccount, relocate, connectionSummary, settings);
        VBox.setVgrow(configured, Priority.ALWAYS);
        panel.getStyleClass().add("folder-pane");
        return panel;
    }

    /** Refreshes account configuration controls after a selection or profile change. */
    private void updateConfiguration() {
        var account = accounts.getValue();
        configured.getSelectionModel().select(account);
        if (account == null || catalog == null) {
            connectionSummary.setText(index == null ? "" : index.getArchive().root().toString());
            return;
        }
        try {
            var source = catalog.active(account.id());
            if (source == null) connectionSummary.setText(TEXTS.text("account.local"));
            else {
                var profile = source.profile();
                connectionSummary.setText(profile.protocol() + " · " + profile.endpoint()
                        + "\n" + TEXTS.text("server.scopes", profile.folders().isEmpty() ? TEXTS.text("server.all") : String.join(", ", profile.folders()))
                        + "\n" + TEXTS.text("server.retentionValue", profile.days() == 0 ? TEXTS.text("server.disabled") : TEXTS.text("server.daysCount", profile.days())));
            }
        } catch (Exception failure) {
            connectionSummary.setText(TEXTS.text("server.error"));
        }
    }

    /**
     * Builds the window toolbar and binds it to archive actions.
     *
     * @return toolbar
     */
    private HBox toolbar() {
        var title = new Label();
        title.textProperty().bind(TEXTS.observable("app.title"));
        title.getStyleClass().add("app-title");
        imap.setId("imap-import");
        imap.setOnAction(event -> importMail());
        update.setOnAction(event -> refresh(false));
        rebuild.setOnAction(event -> refresh(true));
        update.setTooltip(new Tooltip(TEXTS.text("tip.refresh")));
        rebuild.setTooltip(new Tooltip(TEXTS.text("tip.rebuild")));
        archiveName.getStyleClass().add("archive-name");
        archiveName.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(archiveName, Priority.ALWAYS);
        var toolbar = new HBox(9, title, archiveName, imap, update, rebuild);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.getStyleClass().add("archive-toolbar");
        return toolbar;
    }

    /**
     * Builds the account and folder navigation sidebar.
     *
     * @return sidebar
     */
    private VBox sidebar() {
        var title = new Label();
        title.textProperty().bind(TEXTS.observable("folders.title"));
        title.getStyleClass().add("section-title");
        folders.setId("archive-folders");
        folders.setAccessibleText(TEXTS.text("view.folders"));
        folders.setCellFactory(tree -> new TreeCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty ? null : value.isEmpty() ? TEXTS.text("folders.all") : folderName(value));
            }
        });
        folders.getSelectionModel()
                .selectedItemProperty()
                .addListener(
                        (property, old, chosen) -> {
                            if (!repopulatingTree && chosen != null) {
                                allAccounts.setSelected(false);
                                submitSearch();
                            }
                        });
        VBox.setVgrow(folders, Priority.ALWAYS);
        accounts.setId("archive-accounts");
        allAccounts.setId("all-accounts");
        accounts.promptTextProperty().bind(TEXTS.observable("account.choose"));
        accounts.setMaxWidth(Double.MAX_VALUE);
        accounts.setOnAction(
                event -> {
                    if (!selectingAccount && accounts.getValue() != null && archiveJob == null)
                        selectAccount(accounts.getValue());
                });
        addAccount.setOnAction(event -> editAccount(false));
        relocate.setOnAction(event -> editAccount(true));
        allAccounts.setOnAction(event -> submitSearch());
        var sidebar = new VBox(9, accounts, allAccounts, title, folders);
        sidebar.getStyleClass().add("folder-pane");
        sidebar.setMinWidth(140);
        return sidebar;
    }

    /**
     * Builds the search text, scope and query-mode controls.
     *
     * @return JavaFX container being configured
     */
    private BorderPane searchPane() {
        query.promptTextProperty().bind(TEXTS.observable("search.hint"));
        query.setAccessibleText(TEXTS.text("search.full"));
        query.setId("search-input");
        query.setTextFormatter(new javafx.scene.control.TextFormatter<String>(change ->
                change.getControlNewText().length() <= 4096 ? change : null));
        query.setOnAction(event -> submitSearch());
        search.setId("search-button");
        search.setOnAction(event -> submitSearch());
        reset.setOnAction(event -> {
            query.clear();
            submitSearch();
        });
        advanced.setTooltip(
                new Tooltip("Beispiele: subject:Rechnung, anna OR bob, \"genaue Phrase\", rechn*"));
        advanced.setOnAction(event -> submitSearch());
        HBox.setHgrow(query, Priority.ALWAYS);
        var controls = new HBox(7, query, search, reset);
        var options = new HBox(12, advanced, searchStatus);
        options.setAlignment(Pos.CENTER_LEFT);
        searchStatus.getStyleClass().add("search-status");
        searchStatus.setId("search-status");
        var top = new VBox(7, controls, options);
        top.getStyleClass().add("search-controls");

        var pane = new BorderPane(results, top, null, null, null);
        pane.getStyleClass().add("results-pane");
        pane.setMinWidth(330);
        return pane;
    }

    /**
     * Builds the progress indicator and operation-status display.
     *
     * @return bar
     */
    private StatusBar statusBar() {
        progress.setPrefSize(17, 17);
        progress.setMaxSize(17, 17);
        progress.managedProperty().bind(progress.visibleProperty());
        progress.setVisible(false);
        status.setId("archive-status");
        var bar = new StatusBar();
        bar.getLeftItems().addAll(progress, status);
        return bar;
    }

    /**
     * Shows the chooser for opening or creating a mail catalog.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param fresh true to create a catalog, false to open an existing database
     */
    private void chooseDatabase(Window owner, boolean fresh) {
        if (archiveJob != null) return;
        var chooser = new FileChooser();
        chooser.setTitle(fresh ? TEXTS.text("dialog.create") : TEXTS.text("dialog.open"));
        if (fresh) chooser.setInitialFileName("MailArchive.sqlite");
        var selected = fresh ? chooser.showSaveDialog(owner) : chooser.showOpenDialog(owner);
        if (selected != null) useDatabase(owner, selected.toPath(), fresh);
    }

    /**
     * Activates the selected catalog and refreshes the available accounts.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param file file accessed by the operation
     * @param fresh true to create a catalog, false to open an existing database
     */
    private void useDatabase(Window owner, Path file, boolean fresh) {
        try {
            var next = ArchiveDatabase.open(file, fresh);
            var entries = next.accounts();
            if (grid != null) {
                grid.close();
                grid = null;
            }
            preview.clear();
            folders.setRoot(null);
            index = null;
            catalog = next;
            searchStatus.setText("");
            archiveName.setText(file.getFileName().toString());
            results.getChildren()
                    .setAll(placeholder(TEXTS.text("account.prompt")));
            setEnabled(false);
            selectingAccount = true;
            accounts.getItems().setAll(entries);
            accounts.getSelectionModel().selectFirst();
            selectingAccount = false;
            catalogControls(false);
            updateConfiguration();
            try {
                history.remember(next.file());
            } catch (IOException unavailable) {
                showError(owner, TEXTS.text("error.remember"), unavailable);
            }
            if (entries.isEmpty()) workspace.showView("configuration");
            if (!entries.isEmpty()) selectAccount(entries.getFirst(), entries);
            else status.setText(TEXTS.text("db.created"));
        } catch (Exception failure) {
            showError(owner, TEXTS.text("error.openDb"), failure);
        }
    }

    /**
     * Opens the account editor for the selected local mail root.
     *
     * @param move true to relocate the existing account, false to register a new account
     */
    private void editAccount(boolean move) {
        if (catalog == null || archiveJob != null) return;
        var current = accounts.getValue();
        var chooser = new DirectoryChooser();
        chooser.setTitle(TEXTS.text("dialog.root"));
        var path = chooser.showDialog(stage);
        if (path == null) return;
        var name = new TextInputDialog(move ? current.name() : path.getName());
        name.initOwner(stage);
        name.setHeaderText(TEXTS.text("dialog.account"));
        name.showAndWait()
                .ifPresent(
                        value -> {
                            try {
                                var entry =
                                        catalog.locate(
                                                move ? current.id() : 0, value, path.toPath());
                                selectingAccount = true;
                                accounts.getItems().setAll(catalog.accounts());
                                accounts.setValue(entry);
                                selectingAccount = false;
                                selectAccount(entry);
                            } catch (Exception failure) {
                                selectingAccount = false;
                                showError(TEXTS.text("error.accountSave"), failure);
                            }
                        });
    }

    /**
     * Loads the active mail account into the browser and its controls.
     *
     * @param account registered local mail account and its archive root
     */
    private void selectAccount(ArchiveDatabase.Account account) {
        selectAccount(account, List.of(account));
    }

    /**
     * Loads the active mail account into the browser and its controls.
     *
     * @param account registered local mail account and its archive root
     * @param toScan accounts whose local mail folders should be scanned after selecting the active account
     */
    private void selectAccount(
            ArchiveDatabase.Account account, List<ArchiveDatabase.Account> toScan) {
        updateConfiguration();
        var database = catalog;
        var task =
                new Task<Opened>() {
                    @Override
                    protected Opened call() throws Exception {
                        var target = database.index(account, messages);
                        return new Opened(target, target.catalogFolders());
                    }
                };
        task.setOnSucceeded(
                e -> {
                    finishArchiveJob();
                    var opened = task.getValue();
                    showArchive(opened.index(), opened.folders().orElse(List.of()));
                    if (toScan.size() == 1) scan(opened.index(), false, false);
                    else scanAccounts(database, opened.index(), toScan);
                });
        task.setOnFailed(
                e -> {
                    finishArchiveJob();
                    if (grid != null) {
                        grid.close();
                        grid = null;
                    }
                    index = null;
                    preview.clear();
                    folders.setRoot(null);
                    setEnabled(false);
                    results.getChildren()
                            .setAll(placeholder(TEXTS.text("error.account")));
                    showError(TEXTS.text("error.account"), task.getException());
                });
        startArchiveJob(task);
    }

    /**
     * Starts local inventory scans for the configured accounts.
     *
     * @param database SQLite catalog or index backing the operation
     * @param selected value or rows currently selected
     * @param entries document or message entries in the current scope
     */
    private void scanAccounts(
            ArchiveDatabase database,
            ArchiveIndex selected,
            List<ArchiveDatabase.Account> entries) {
        record Inventory(ArchiveIndex.ScanResult selected, List<String> errors) {}
        var task =
                new Task<Inventory>() {
                    @Override
                    protected Inventory call() throws Exception {
                        ArchiveIndex.ScanResult visible = null;
                        var errors = new java.util.ArrayList<String>();
                        for (var entry : entries) {
                            if (isCancelled()) break;
                            updateMessage(entry.name() + " · EML-Dateien abgleichen …");
                            try {
                                var target =
                                        entry.id() == selected.getOwner()
                                                ? selected
                                                : database.index(entry, messages);
                                var result =
                                        target.scan(
                                                false,
                                                n ->
                                                        updateMessage(
                                                                entry.name()
                                                                        + " · "
                                                                        + n
                                                                        + " EML-Dateien geprüft"));
                                if (target == selected) visible = result;
                            } catch (IOException | java.sql.SQLException problem) {
                                errors.add(entry.name() + " · " + problem.getLocalizedMessage());
                            }
                        }
                        return new Inventory(visible, errors);
                    }
                };
        task.setOnSucceeded(
                e -> {
                    finishArchiveJob();
                    var result = task.getValue();
                    if (result.selected() != null) refreshResults(result.selected());
                    else grid.refresh();
                    status.setText(
                            result.errors().isEmpty()
                                    ? TEXTS.text("status.sync")
                                    : String.join(" · ", result.errors()));
                });
        startScanJob(task);
    }

    /**
     * Requests an index scan when no archive job is active.
     *
     * @param full whether to rebuild the complete inventory
     */
    private void refresh(boolean full) {
        if (index != null && archiveJob == null) {
            scan(index, full, false);
        }
    }

    /**
     * Completed archive load ready to publish the index and folder choices to the UI.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param folders previously indexed folder inventory when available
     */
    private record Opened(ArchiveIndex index, java.util.Optional<List<String>> folders) {}

    /**
     * Loads the selected archive index and its folders on a worker thread.
     *
     * @param folder local directory selected for this archive operation
     */
    private void load(Path folder) {
        var task =
                new Task<Opened>() {
                    @Override
                    protected Opened call() throws Exception {
                        updateMessage(TEXTS.text("status.opening"));
                        var cache =
                                ApplicationDirectories.configurationDirectory("MailArchive")
                                        .resolve("indexes");
                        var target = ArchiveIndex.open(ArchiveFolder.open(folder), cache, messages);
                        return new Opened(target, target.catalogFolders());
                    }
                };
        task.setOnSucceeded(event -> {
            finishArchiveJob();
            var opened = task.getValue();
            opened.folders().ifPresent(paths -> showArchive(opened.index(), paths));
            scan(opened.index(), false, opened.folders().isEmpty());
        });
        startScanJob(task);
    }

    /**
     * Runs the local mail scan in a task and publishes the completed inventory.
     *
     * @param target index supplying metadata for the search result
     * @param full whether to rebuild the complete inventory
     * @param firstScan whether this scan initializes the archive's first inventory
     */
    private void scan(ArchiveIndex target, boolean full, boolean firstScan) {
        var task =
                new Task<ArchiveIndex.ScanResult>() {
                    @Override
                    protected ArchiveIndex.ScanResult call() throws Exception {
                        updateMessage(
                                full
                                        ? TEXTS.text("status.indexing")
                                        : TEXTS.text("status.checking"));
                        return target.scan(full, n -> updateMessage(TEXTS.text("status.checked", n)));
                    }
                };
        task.setOnSucceeded(
                event -> {
                    finishArchiveJob();
                    var result = task.getValue();
                    if (firstScan) {
                        showArchive(target, result.folders());
                    } else {
                        refreshResults(result);
                    }
                    status.setText(
                            result.messages()
                                    + " EML-Dateien"
                                    + (result.unreadable() == 0
                                            ? ""
                                            : " · " + result.unreadable() + " nicht lesbar"));
                });
        startScanJob(task);
    }

    /**
     * Schedules an archive scan and updates progress without blocking the JavaFX thread.
     *
     * @param task background work to execute
     */
    private void startScanJob(Task<?> task) {
        task.setOnFailed(event -> {
            if (archiveJob == task) {
                finishArchiveJob();
                status.setText(TEXTS.text("error.archiveRead"));
                showError(TEXTS.text("error.archive"), task.getException());
            }
        });
        startArchiveJob(task);
    }

    /** Starts mail import for the current account and connection profile. */
    private void importMail() {
        if (index == null || archiveJob != null) {
            return;
        }
        if (catalog != null) {
            try {
                var source = catalog.active(index.getOwner());
                if (source == null) {
                    workspace.showView("configuration");
                    configureServer();
                } else ConnectionDialog.synchronize(stage, source)
                        .ifPresent(login -> synchronizeAccount(source, login));
            } catch (Exception problem) {
                showError(TEXTS.text("error.connect"), problem);
            }
            return;
        }
        ImapDialog.show(stage, lastImapSettings, false).ifPresent(this::startImport);
    }

    /** Collects server settings for the selected mail account. */
    private void configureServer() {
        if (archiveJob != null) return;
        var database = catalog;
        if (database == null) {
            ImapDialog.show(stage,lastImapSettings,true).ifPresent(login -> {
                lastImapSettings = login.settings();
                connectionSummary.setText("IMAP · " + lastImapSettings.host() + "\nAufbewahrung: "
                        + lastImapSettings.retentionDays() + " Tage");
            });
            return;
        }
        var account = accounts.getValue();
        if (account == null) return;
        try {
            ConnectionDialog.settings(stage, database.active(account.id())).ifPresent(login -> {
                var task = new Task<Void>() {
                    @Override protected Void call() throws Exception {
                        updateMessage(TEXTS.text("status.saving"));
                        var source = database.configure(account.id(), login.profile());
                        if (login.remember()) login.credential(source);
                        return null;
                    }
                };
                task.setOnSucceeded(event -> {
                    finishArchiveJob();
                    updateConfiguration();
                    if (grid != null) grid.refresh();
                    status.setText(TEXTS.text("server.saved"));
                });
                task.setOnFailed(event -> {
                    finishArchiveJob(); updateConfiguration();
                    showError(TEXTS.text("error.saveSettings"), task.getException());
                });
                startArchiveJob(task);
            });
        } catch (Exception problem) {
            showError(TEXTS.text("error.openSettings"), problem);
        }
    }

    /**
     * Starts synchronization against the source selected for the current account.
     *
     * @param source configured mail synchronization source and its profile
     * @param login accepted credentials and connection settings
     */
    private void synchronizeAccount(ArchiveDatabase.Source source, ConnectionDialog.Login login) {
        var target = index;
        record Report(ArchiveIndex.ScanResult scan, String summary, Exception problem) {}
        var task =
                new Task<Report>() {
                    @Override
                    protected Report call() throws Exception {
                        var credential = login.credential(source);
                        if (source.profile().protocol().equals("IMAP")) {
                            var r =
                                    new ImapImport()
                                            .run(
                                                    target,
                                                    source.profile().imap(),
                                                    credential,
                                                    p ->
                                                            updateMessage(
                                                                    p.mailbox() == null
                                                                            ? "Suchindex"
                                                                                  + " aktualisieren"
                                                                                  + " …"
                                                                            : p.mailbox()));
                            return new Report(
                                    r.scan(),
                                    "IMAP · "
                                            + r.saved()
                                            + " neu · "
                                            + r.deleted()
                                            + " gelöscht · "
                                            + r.protectedMessages()
                                            + " geschützt",
                                    r.fetchError() != null ? r.fetchError() : r.retentionError());
                        }
                        try {
                            var r =
                                    new JmapImport()
                                            .run(target, source, credential, this::updateMessage);
                            return new Report(
                                    r.scan(),
                                    "JMAP · "
                                            + r.downloaded()
                                            + " geladen · "
                                            + r.deleted()
                                            + " gelöscht",
                                    null);
                        } catch (Exception failure) {
                            return new Report(
                                    target.scan(false, ignored -> {}),
                                    "JMAP-Abruf unvollständig",
                                    failure);
                        }
                    }
                };
        task.setOnSucceeded(
                event -> {
                    finishArchiveJob();
                    var r = task.getValue();
                    refreshResults(r.scan());
                    status.setText(r.summary());
                    if (r.problem() != null) showError(TEXTS.text("error.incomplete"), r.problem());
                });
        startScanJob(task);
    }

    /**
     * Starts the accepted import in a background worker.
     *
     * @param login accepted credentials and connection settings
     */
    private void startImport(ImapDialog.Login login) {
        lastImapSettings = login.settings();
        ArchiveIndex target = index;
        var task = new Task<ImapImport.Result>() {
            @Override
            protected ImapImport.Result call() throws Exception {
                updateMessage(TEXTS.text("status.connecting"));
                return new ImapImport().run(target, login.settings(), login.password(), event -> {
                    if (event.mailbox() == null) {
                        updateMessage(TEXTS.text("status.updating"));
                    } else {
                        updateMessage(event.mailbox() + " · " + event.saved() + " neu · "
                                + event.reused() + " bereits im Archiv");
                    }
                });
            }
        };
        task.setOnSucceeded(
                event -> {
                    finishArchiveJob();
                    var result = task.getValue();
                    refreshResults(result.scan());
                    status.setText(
                            "IMAP · "
                                    + result.saved()
                                    + " neu · "
                                    + result.reused()
                                    + " bereits im Archiv"
                                    + (login.settings().retentionDays() == 0
                                            ? ""
                                            : " · " + result.deleted() + " vom Server gelöscht")
                                    + (result.protectedMessages() == 0
                                            ? ""
                                            : " · " + result.protectedMessages() + " geschützt")
                                    + (result.fetchError() == null ? "" : " · Abruf unvollständig")
                                    + (result.retentionError() == null
                                            ? ""
                                            : " · Aufbewahrung unvollständig")
                                    + (result.scan().unreadable() == 0
                                            ? ""
                                            : " · "
                                                    + result.scan().unreadable()
                                                    + " nicht lesbar"));
                    if (result.fetchError() != null) {
                        showError(
                                TEXTS.text("error.fetch"),
                                result.fetchError());
                    } else if (result.retentionError() != null) {
                        showError(
                                TEXTS.text("error.retention"),
                                result.retentionError());
                    }
                });
        task.setOnFailed(event -> {
            finishArchiveJob();
            status.setText("IMAP-Abruf konnte nicht abgeschlossen werden.");
            showError(TEXTS.text("error.fetch"), task.getException());
        });
        startArchiveJob(task);
    }

    /**
     * Reloads the result grid using its current filters.
     *
     * @param result completed operation or search result to process
     */
    private void refreshResults(ArchiveIndex.ScanResult result) {
        openMessages.forEach(view -> view.updateStatus(index));
        String scope = currentCriteria.folder();
        setFolders(result.folders(), scope);
        var chosen = folders.getSelectionModel().getSelectedItem();
        if (chosen == null || !scope.equals(chosen.getValue())) {
            submitSearch();
        } else {
            grid.refresh();
        }
    }

    /**
     * Marks an archive operation active and submits it for background execution.
     *
     * @param task background work to execute
     */
    private void startArchiveJob(Task<?> task) {
        archiveJob = task;
        status.textProperty().bind(task.messageProperty());
        progress.setVisible(true);
        imap.setDisable(true);
        update.setDisable(true);
        rebuild.setDisable(true);
        catalogControls(true);
        indexing.execute(task);
    }

    /** Completes the current background operation and restores control availability. */
    private void finishArchiveJob() {
        status.textProperty().unbind();
        archiveJob = null;
        progress.setVisible(false);
        catalogControls(false);
        imap.setDisable(index == null);
        update.setDisable(index == null);
        rebuild.setDisable(index == null);
    }

    /**
     * Releases the previous preview and grid before displaying the selected archive.
     *
     * @param target index supplying metadata for the search result
     * @param paths paths involved in the operation
     */
    private void showArchive(ArchiveIndex target, List<String> paths) {
        preview.clear();
        if (grid != null) {
            grid.close();
        }
        if (index != null && !index.getArchive().equals(target.getArchive()) && lastImapSettings != null) {
            var previous = lastImapSettings;
            lastImapSettings = new ImapImport.Settings(previous.host(), previous.port(), previous.security(),
                    previous.user(), previous.folders());
        }
        index = target;
        Path archivePath = index.getArchive().root();
        archiveName.setText(archivePath.toString());
        archiveName.setTooltip(new Tooltip(archivePath.toString()));
        allAccounts.setSelected(false);
        currentCriteria = new ArchiveIndex.Criteria("", "", false);
        var source = new ArchiveGridSource(index, reading, currentCriteria);
        var roots = new HashMap<Long, ArchiveFolder>();
        for (var account : accounts.getItems())
            roots.put(account.id(), new ArchiveFolder(account.root()));
        roots.put(target.getOwner(), target.getArchive());
        grid = new DataGrid<>(columns(), hit -> row(target, roots.get(hit.owner()), hit), source);
        grid.setId("message-grid");
        grid.selectedElementProperty()
                .addListener(
                        (property, old, hit) ->
                                preview.load(
                                        target,
                                        hit == null ? target.getArchive() : roots.get(hit.owner()),
                                        hit));
        grid.stateProperty()
                .addListener(
                        (property, old, state) -> {
                            if (state.error() != null) {
                                searchStatus.setText(
                                        state.error() instanceof IllegalArgumentException
                                                ? state.error().getMessage()
                                                : TEXTS.text("search.failed"));
                                log.debug("Archive search failed", state.error());
                            } else if (state.phase() == GridCoordinator.Phase.READY) {
                                long count = state.result().total().orElse(0);
                                searchStatus.setText(
                                        count == 1 ? TEXTS.text("search.one") : TEXTS.text("search.many", count));
                            } else {
                                searchStatus.setText(TEXTS.text("search.running"));
                            }
                        });
        query.clear();
        advanced.setSelected(false);
        setFolders(paths, "");
        results.getChildren().setAll(grid);
        setEnabled(true);
        grid.load();
    }

    /**
     * Updates command availability for the current archive and catalog mode.
     *
     * @param ready condition indicating the initial view is ready
     */
    private void setEnabled(boolean ready) {
        catalogControls(false);
        imap.textProperty().bind(TEXTS.observable(catalog == null ? "action.imap" : "action.sync"));
        folders.setDisable(!ready);
        query.setDisable(!ready);
        search.setDisable(!ready);
        reset.setDisable(!ready);
        advanced.setDisable(!ready);
        imap.setDisable(!ready);
        update.setDisable(!ready);
        rebuild.setDisable(!ready);
    }

    /**
     * Builds the controls used to select and manage catalog accounts.
     *
     * @param busy observable flag blocking conflicting actions while work is running
     */
    private void catalogControls(boolean busy) {
        archiveBusy.set(busy);
        configured.setDisable(busy);
        settings.setDisable(busy || (catalog == null ? index == null : accounts.getValue() == null));
        addAccount.setDisable(busy || catalog == null);
        relocate.setDisable(busy || accounts.getValue() == null);
        accounts.setDisable(busy || catalog == null);
        allAccounts.setDisable(catalog == null || index == null);
    }

    /**
     * Replaces the folder choices with the latest indexed inventory.
     *
     * @param values values to compare, convert or persist
     * @param selected value or rows currently selected
     */
    private void setFolders(List<String> values, String selected) {
        repopulatingTree = true;
        try {
            var root = new TreeItem<>("");
            root.setExpanded(true);
            var nodes = new HashMap<String, TreeItem<String>>();
            nodes.put("", root);
            for (String folder : values) {
                var node = new TreeItem<>(folder);
                nodes.put(folder, node);
                String parent =
                        folder.lastIndexOf('/') < 0
                                ? ""
                                : folder.substring(0, folder.lastIndexOf('/'));
                nodes.get(parent).getChildren().add(node);
            }
            TreeItem<String> chosen = nodes.getOrDefault(selected, root);
            for (var parent = chosen.getParent(); parent != null; parent = parent.getParent()) {
                parent.setExpanded(true);
            }
            folders.setRoot(root);
            folders.getSelectionModel().select(chosen);
        } finally {
            repopulatingTree = false;
        }
    }

    /** Applies the current search text and refreshes the paged result grid. */
    private void submitSearch() {
        if (grid == null) {
            return;
        }
        var folder = folders.getSelectionModel().getSelectedItem();
        currentCriteria =
                new ArchiveIndex.Criteria(
                        allAccounts.isSelected() || folder == null ? "" : folder.getValue(),
                        query.getText(),
                        advanced.isSelected(),
                        allAccounts.isSelected());
        grid.setSource(new ArchiveGridSource(index, reading, currentCriteria));
    }

    /**
     * Selected message path and its prepared preview.
     *
     * @param archive validated root containing the archived EML messages
     * @param path location of the file or archive entry
     * @param preview prepared content for display before committing or opening
     */
    private record Selection(ArchiveFolder archive, String path, MessageReader.Preview preview) {}

    /** Tracks the visible mail preview and cancels superseded background loads. */
    private final class MessageView {
        /** JavaFX container being configured. */
        private final MessagePane pane;
        /** Current work or input awaiting completion. */
        private Task<MessageReader.Preview> pending;
        /** Items targeted by the command. */
        private Selection selection;
        /** Search index scoped to the selected catalog account. */
        private ArchiveIndex catalogIndex;
        /** Message selected for presentation in the reader. */
        private ArchiveIndex.Hit displayed;
        /** Generation associated with the current operation-status text. */
        private int statusGeneration;

        /**
         * Reflects the latest operation or selection in the status display.
         *
         * @param refreshed new snapshot to publish after the operation
         */
        private void updateStatus(ArchiveIndex refreshed) {
            var hit = displayed;
            if (hit == null
                    || hit.owner() != refreshed.getOwner()
                    || !catalogIndex.getDatabase().equals(refreshed.getDatabase())) return;
            int generation = ++statusGeneration;
            var task =
                    new Task<String>() {
                        @Override
                        protected String call() throws Exception {
                            return refreshed
                                    .serverStatus(hit.owner(), hit.path())
                                    .orElse("Lokaler Ablagepfad geändert");
                        }
                    };
            task.setOnSucceeded(
                    event -> {
                        if (displayed == hit && generation == statusGeneration)
                            pane.setBottom(
                                    new Label(
                                            task.getValue() + " · Ersterfassung: " + hit.origin()));
                    });
            reading.execute(task);
        }

        /** Restricts construction to the static operations on this type. */
        private MessageView() {
            pane = new MessagePane(this::saveSelected,
                    attachment -> openAttachment(selection, attachment));
        }

        /**
         * Exports the currently selected message or attachment to the chosen location.
         *
         * @param attachment MIME part selected for opening or export
         */
        private void saveSelected(MessageReader.Attachment attachment) {
            saveAttachment(pane.getScene().getWindow(), selection, attachment);
        }

        /** Cancels pending preview work and releases the previously displayed message. */
        private void clear() {
            if (pending != null) {
                pending.cancel();
                pending = null;
            }
            displayed=null;
            selection = null;
            pane.setBottom(null);
            pane.clear(TEXTS.text("message.pick"));
        }

        /**
         * Starts loading the selected result after clearing the previous message preview.
         *
         * @param target index supplying metadata for the search result
         * @param archive validated root containing the archived EML messages
         * @param hit matching row returned by the search index
         */
        private void load(ArchiveIndex target, ArchiveFolder archive, ArchiveIndex.Hit hit) {
            clear();
            if (hit == null) {
                return;
            }
            pane.clear(TEXTS.text("message.loading"));

            var task = new Task<MessageReader.Preview>() {
                @Override
                protected MessageReader.Preview call() throws Exception {
                    return messages.preview(archive.message(hit.path()));
                }
            };
            pending = task;
            task.setOnSucceeded(event -> {
                if (pending == task) {
                    pending = null;
                    catalogIndex=target; displayed=hit;
                    selection = new Selection(archive, hit.path(), task.getValue());
                    pane.display(task.getValue());
                    pane.setBottom(new Label(hit.status() + " · Ersterfassung: " + hit.origin()));
                }
            });
            task.setOnFailed(
                    event -> {
                        if (pending == task) {
                            pending = null;
                            pane.clear(
                                    "EML konnte nicht geöffnet werden · "
                                            + archive.root().resolve(hit.path()));
                            var retry = new Button(TEXTS.text("action.refresh"));
                            retry.setOnAction(
                                    action -> {
                                        if (index == target) {
                                            refresh(false);
                                        }
                                        load(target, archive, hit);
                                    });
                            pane.setBottom(retry);
                            log.debug("Could not read message", task.getException());
                        }
                    });
            reading.execute(task);
        }
    }

    /**
     * Loads the preview of the selected archived message.
     *
     * @param target index supplying metadata for the search result
     * @param archive validated root containing the archived EML messages
     * @param hit matching row returned by the search index
     */
    private void openMessage(ArchiveIndex target, ArchiveFolder archive, ArchiveIndex.Hit hit) {
        String id = "mail:" + target.getDatabase() + "\0" + archive.root() + "\0" + hit.path();
        if (workspace.activate(id)) return;
        var view = new MessageView();
        var tab = new Dockable(new DockableId(id), view.pane);
        tab.setTitle(hit.subject());
        tab.setOnClosed(() -> { openMessages.remove(view); view.clear(); });
        workspace.show(tab, "messages");
        openMessages.add(view);
        view.load(target, archive, hit);
    }

    /**
     * Writes the chosen MIME attachment to the selected output location.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param selected value or rows currently selected
     * @param attachment MIME part selected for opening or export
     */
    private void saveAttachment(javafx.stage.Window owner, Selection selected, MessageReader.Attachment attachment) {
        if (selected == null || attachment == null) {
            return;
        }
        var chooser = new FileChooser();
        chooser.setTitle(TEXTS.text("attachment.saveTitle"));
        chooser.setInitialFileName(attachment.name());
        if (exportDirectory != null && Files.isDirectory(exportDirectory)) {
            chooser.setInitialDirectory(exportDirectory.toFile());
        }
        var chosen = chooser.showSaveDialog(owner);
        if (chosen == null) {
            return;
        }
        Path destination = chosen.toPath();
        var task = new Task<Void>() {
            @Override
            protected Void call() throws Exception {
                selected.archive().checkExportTarget(destination);
                messages.saveAttachment(selected.archive().message(selected.path()), selected.preview(),
                        attachment, destination);
                return null;
            }
        };
        task.setOnSucceeded(event -> {
            exportDirectory = destination.toAbsolutePath().getParent();
            if (archiveJob == null) {
                status.setText(TEXTS.text("status.attachmentSaved", destination.getFileName()));
            }
        });
        task.setOnFailed(
                event -> showError(TEXTS.text("error.attachmentSave"), task.getException()));
        reading.execute(task);
    }

    /**
     * Opens the selected attachment using its associated external application.
     *
     * @param selected value or rows currently selected
     * @param attachment MIME part selected for opening or export
     */
    private void openAttachment(Selection selected, MessageReader.Attachment attachment) {
        if (selected == null || attachment == null || attachment.viewerExtension().isEmpty()) {
            return;
        }
        var task =
                new Task<Void>() {
                    @Override
                    protected Void call() throws Exception {
                        if (!Desktop.isDesktopSupported()
                                || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                            throw new IOException(
                                    "Auf diesem Desktop bitte den Anhang speichern und dann"
                                        + " öffnen.");
                        }
                        Path directory = Files.createTempDirectory("mailarchive-attachment-");
                        directory.toFile().deleteOnExit();
                        Path file =
                                directory.resolve(
                                        "Anhang" + attachment.viewerExtension().orElseThrow());
                        file.toFile().deleteOnExit();
                        messages.saveAttachment(
                                selected.archive().message(selected.path()),
                                selected.preview(),
                                attachment,
                                file);
                        Desktop.getDesktop().open(file.toFile());
                        return null;
                    }
                };
        task.setOnFailed(
                event -> showError(TEXTS.text("error.attachmentOpen"), task.getException()));
        reading.execute(task);
    }

    /**
     * Displays the error raised by the current operation.
     *
     * @param title heading shown above the error details in the alert
     * @param failure error to report or callback receiving a failure
     */
    private void showError(String title, Throwable failure) {
        showError(stage, title, failure);
    }

    /**
     * Displays the error raised by the current operation.
     *
     * @param owner JavaFX parent window for the dialog or failure alert
     * @param title heading shown above the error details in the alert
     * @param failure error to report or callback receiving a failure
     */
    private void showError(Window owner, String title, Throwable failure) {
        log.debug(title, failure);
        var alert = new Alert(Alert.AlertType.ERROR);
        alert.initOwner(owner);
        alert.setTitle(TEXTS.text("app.title"));
        alert.setHeaderText(title);
        alert.setContentText(failure == null ? TEXTS.text("error.unknown")
                : Objects.toString(failure.getLocalizedMessage(), TEXTS.text("error.unknown")));
        alert.show();
    }

    /**
     * Formats the folder key for display in the mail browser.
     *
     * @param path location of the file or archive entry
     * @return the folder key for display in the mail browser
     */
    private static String folderName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /**
     * Creates the content shown when the requested view has no selection or rows.
     *
     * @param text text to parse, index or display
     * @return human-readable label presented in the interface
     */
    private static Label placeholder(String text) {
        var label = new Label(text);
        label.getStyleClass().add("empty-message");
        return label;
    }

    /**
     * Constructs the display cells for one mail search hit.
     *
     * @param target index supplying metadata for the search result
     * @param archive validated root containing the archived EML messages
     * @param hit matching row returned by the search index
     * @return the display cells for one mail search hit
     */
    private ResultRow row(ArchiveIndex target,ArchiveFolder archive, ArchiveIndex.Hit hit) {
        var date = cell(hit.sent() == null ? "—" : SHORT_DATE.format(hit.sent()));
        var title = cell(hit.subject());
        title.getStyleClass().add("row-subject");
        var sender = cell(hit.sender());
        var recipient = cell(hit.recipient());
        var subject = new VBox(3, title);
        title.maxWidthProperty().bind(subject.widthProperty());
        String excerpt =
                hit.unreadable()
                        ? TEXTS.text("error.file")
                        : hit.snippet().replaceAll("\\s+", " ");
        if (!excerpt.isBlank()) {
            var snippet = cell(excerpt);
            snippet.getStyleClass().add("row-snippet");
            snippet.maxWidthProperty().bind(subject.widthProperty());
            subject.getChildren().add(snippet);
        }
        if(target.getOwner()!=0) subject.getChildren().add(cell(hit.status()));
        if(currentCriteria.allAccounts()) subject.getChildren().add(cell(archive.root().resolve(hit.path()).toString()));
        var root = new HBox(date, subject, sender, recipient);
        root.getStyleClass().add("mail-row");
        root.setFocusTraversable(true);
        root.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.PRIMARY) {
                root.requestFocus();
                if (event.getClickCount() == 2) {
                    openMessage(target, archive, hit);
                }
            }
        });
        root.focusedProperty().addListener((observable, old, focused) -> {
            if (focused) {
                grid.select(hit.key());
            }
        });
        root.addEventHandler(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER) {
                openMessage(target, archive, hit);
                event.consume();
            }
        });
        return new ResultRow(
                root,
                Map.of("DATE", date, "SUBJECT", subject, "SENDER", sender, "RECIPIENT", recipient),
                () -> {});
    }

    /**
     * Creates a text cell and adds full-text hover feedback when appropriate.
     *
     * @param text text to parse, index or display
     * @return human-readable label presented in the interface
     */
    private static Label cell(String text) {
        var label = new Label(text);
        if (!text.isBlank()) {
            label.setTooltip(new Tooltip(text));
        }
        return label;
    }

    /** {@inheritDoc} */
    @Override
    public void stop() {
        if (archiveJob != null) {
            archiveJob.cancel();
        }
        preview.clear();
        if (grid != null) {
            grid.close();
        }
        indexing.shutdownNow();
        reading.shutdownNow();
    }
}
