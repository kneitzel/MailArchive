package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.Messages;
import de.neitzel.fx.docking.*;
import javafx.geometry.Side;
import javafx.scene.Node;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tooltip;
import javafx.scene.shape.SVGPath;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** Docked navigation, results and message readers share the same drag-and-split workspace. */
final class ArchiveWorkspace {
    /** Localized strings used by the archive workspace. */
    private static final Messages TEXTS = MailLanguage.LANGUAGES.forClass(ArchiveWorkspace.class);

    /** JavaFX container being configured. */
    final DockPane pane = new DockPane();
    /**
     * Registered workspace view and the action used to bring it into focus.
     *
     * @param name name used to register, select or present the item
     * @param show callback that displays the selected view
     */
    private record View(String name, Runnable show) {}
    /** Docking manager that locates, opens and activates workspace tabs. */
    private DockingManager manager;
    /** Lookup of standard views maintained by archive workspace. */
    private final Map<String, View> standardViews = new LinkedHashMap<>();

    /** Initializes the archive workspace. */
    ArchiveWorkspace() {
        var layout = new DockLayout();
        var navigation = new DockGroupDefinition("navigation");
        navigation.setTabSide(Side.LEFT);
        navigation.setPreferredWidth(290);
        layout.setLeft(navigation);
        layout.setCenter(new DockGroupDefinition("messages"));
        var preview = new DockGroupDefinition("preview");
        preview.setPreferredWidth(390);
        preview.setReleaseSpaceWhenEmpty(true);
        layout.setRight(preview);
        pane.setInitialLayout(layout);
    }

    /**
     * Attaches the docking manager and its archive-specific layout to the window.
     *
     * @param stage JavaFX window containing the controls
     * @param menuFactory factory for the context menu of a target row
     */
    void attach(Stage stage, Function<Window, MenuBar> menuFactory) {
        var options = new DockingOptions();
        options.setResourceBundle(TEXTS);
        options.setFallbackTarget(DockTarget.area("messages"));
        options.setFloatingWindowCustomizer(window -> {
            window.setTitle(TEXTS.text("app.title"));
            window.setMenuBarFactory(menuFactory);
            window.getStylesheets().addAll(stage.getScene().getStylesheets());
        });
        manager = DockingManager.attach(stage, pane, options);
    }

    /**
     * Creates an accessible dockable for the supplied view and content.
     *
     * @param id identifier used to look up the corresponding record
     * @param name name used to register, select or present the item
     * @param content prepared document data or JavaFX content to display
     * @param area docking area selected for the view
     * @param icon graphic identifying the command
     */
    void view(String id, String name, Node content, String area, String icon) {
        var tab = new Dockable(new DockableId(id), content);
        tab.accessibleNameProperty().bind(TEXTS.observable(name));
        if (icon == null) tab.titleProperty().bind(TEXTS.observable(name));
        else {
            var shape = new SVGPath();
            shape.setContent(icon);
            shape.setStyle("-fx-fill: -fx-text-base-color");
            var tooltip = new Tooltip();
            tooltip.textProperty().bind(TEXTS.observable(name));
            Tooltip.install(shape, tooltip);
            tab.setIcon(shape);
            if (GEAR.equals(icon)) {
                shape.setFillRule(javafx.scene.shape.FillRule.EVEN_ODD);
                var turn = new javafx.animation.RotateTransition(javafx.util.Duration.millis(320), shape);
                turn.setFromAngle(-45);
                turn.setToAngle(0);
                manager.activeDockableProperty().addListener((obs, old, active) -> {
                    if (tab == active) turn.playFromStart();
                });
            }
        }
        standardViews.put(id, new View(name, () -> show(tab, area)));

        show(tab, area);
    }

    /**
     * Opens the dockable in its requested area and reports a rejected placement.
     *
     * @param tab target tab in the docking workspace
     * @param area docking area selected for the view
     */
    void show(Dockable tab, String area) {
        var result = manager.open(tab, DockTarget.area(area));
        if (result instanceof ActionResult.Rejected failure)
            throw new IllegalStateException(manager.describeFailure(failure.failure()));
    }

    /**
     * Builds the menu for showing the workspace's available views.
     *
     * @return menu
     */
    Menu viewsMenu() {
        var menu = new Menu();
        menu.textProperty().bind(TEXTS.observable("menu.views"));
        standardViews.values().forEach(view -> {
            var item = new MenuItem();
            item.textProperty().bind(TEXTS.observable(view.name()));
            item.setOnAction(event -> view.show().run());
            menu.getItems().add(item);
        });
        return menu;
    }

    /** Requests closure of the main docking window. */
    void quit() {
        manager.requestMainWindowClose();
    }

    /**
     * Opens the registered view identified by its stable name.
     *
     * @param id identifier used to look up the corresponding record
     */
    void showView(String id) {
        standardViews.get(id).show().run();
    }

    /**
     * Activates an existing dockable when it is present in the workspace.
     *
     * @param id identifier used to look up the corresponding record
     * @return whether the operation applies in the current state
     */
    boolean activate(String id) {
        var key = new DockableId(id);
        if (manager.findDockable(key).isEmpty()) return false;
        manager.activate(key);
        return true;
    }

    // 20-unit silhouettes sized for the vertical navigation strip.
    /** Tree used by archive workspace. */
    static final String TREE = "M2 2H8V7H6V10H12V8H19V13H12V12H6V16H12V14H19V19H12V18H4V7H2Z";
    /** Gear used by archive workspace. */
    static final String GEAR = "M8 1H12L12.6 3.4L14 4L16.2 2.8L19 5.6L17.8 7.7L18.4 9L20 9.5V12L17.7 12.7L17.1 14.2L18.2 16.3L15.5 19L13.3 17.8L12 18.3L11.4 20H8.5L7.9 17.8L6.4 17.1L4.3 18.2L1.6 15.5L2.8 13.3L2.2 11.9L0 11.3V8.4L2.3 7.8L2.9 6.4L1.8 4.3L4.5 1.6L6.7 2.8L7.9 2.4Z M10 6A4 4 0 1 0 10 14A4 4 0 1 0 10 6Z";
}
