package de.neitzel.mailarchive;

import de.neitzel.mailarchive.ui.MailArchiveApp;
import javafx.application.Application;

/** Classpath entry point for the native app launcher. */
public final class Main {
    private Main() {}

    public static void main(String[] args) {
        Application.launch(MailArchiveApp.class, args);
    }
}
