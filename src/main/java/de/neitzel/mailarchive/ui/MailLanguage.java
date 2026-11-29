package de.neitzel.mailarchive.ui;

import de.neitzel.fx.i18n.LanguageMenu;
import de.neitzel.fx.i18n.Localizer;
import java.util.Locale;
import de.neitzel.core.config.ApplicationDirectories;
import java.io.IOException;

/** Loads and persists the language used by the mail archive interface. */
final class MailLanguage {
    /** Settings used by mail language. */
    static final RecentDatabases SETTINGS = new RecentDatabases(
            ApplicationDirectories.configurationDirectory("MailArchive").resolve("config.json"));
    /** Languages used by mail language. */
    static final Localizer LANGUAGES = new Localizer(initial(), Locale.GERMAN,
            new Localizer.Catalog(MailArchiveApp.class, "MailArchive", "de.neitzel.mailarchive"), LanguageMenu.CATALOG);

    /** Restricts construction to the static operations on this type. */
    private MailLanguage() {}

    /**
     * Loads the saved mail interface language with a fallback if settings cannot be read.
     *
     * @return the saved mail interface language with a fallback if settings cannot be read
     */
    private static Locale initial() {
        try {
            return SETTINGS.language();
        } catch (IOException failure) {
            System.getLogger(MailLanguage.class.getName()).log(System.Logger.Level.WARNING, "Cannot read language preference", failure);
            return null;
        }
    }

    /**
     * Persists a change of the mail interface language.
     *
     * @param value language to persist for subsequent sessions
     */
    static void remember(Locale value) {
        try {
            SETTINGS.rememberLanguage(value);
        } catch (IOException failure) {
            System.getLogger(MailLanguage.class.getName()).log(System.Logger.Level.WARNING, "Cannot save language preference", failure);
        }
    }
}
