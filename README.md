# MailArchive

MailArchive ist eine lokale JavaFX-Anwendung mit NeitzelLib. Sie öffnet vorhandene EML-Ordner und Go-Account-Verzeichnisse, durchsucht den Archivbestand und zeigt Nachrichten und ihre Anhänge an. Weitere Nachrichten lassen sich per IMAP oder JMAP übernehmen.

## Desktop-App bauen

Mit einem vollständigen JDK 25 auf dem Zielbetriebssystem bauen. Der POM erwartet `de.neitzel.lib:fx:1.0.2-SNAPSHOT`. Installiere diese Version mit `./mvnw -pl fx -am install` in einem separaten NeitzelLib-Checkout auf der [Revision `32f8d28`](https://gitea.neitzel.de/konrad/NeitzelLib/src/commit/32f8d28159fb475f8792c29faa1fde22c8897568). Unter Windows steht `mvnw.cmd` zur Verfügung. Anschließend in MailArchive ausführen:

```sh
./mvnw clean package
```

Die Maven-Phase `package` erzeugt mit `jpackage` eine startfähige Anwendung mit eigener Java-Laufzeit unter `target/app/`. Auf macOS lässt sich `target/app/MailArchive.app` per Doppelklick öffnen. Unter Windows und Linux liegt dort das plattformspezifische App-Image. Mit `-Djpackage.skip=true` lässt sich das Paketieren der Desktop-App überspringen. Die Bundle-Version ist standardmäßig `1.0` und lässt sich über `-Djpackage.app.version=...` setzen.

## Start während der Entwicklung

Mit JDK 25 aus diesem Projektverzeichnis starten.

```sh
./mvnw javafx:run
```

## Sprache

Das Menü **Sprache** bietet Deutsch und Englisch. MailArchive speichert die Auswahl für den nächsten Start. Ohne gespeicherte Auswahl verwendet es die Anzeigesprache des Systems und fällt bei fehlenden Übersetzungen auf Deutsch zurück. Menüs und gebundene Beschriftungen wechseln sofort. Bereits geladene Ansichten übernehmen weitere Texte beim erneuten Öffnen.

## Erste Schritte

1. **Datei → Neu …** wählen und eine SQLite-Datei anlegen. Später lässt sie sich über **Datei → Öffnen …** oder als Startargument wieder öffnen.
2. Links im Zahnrad-Reiter **Datenbankkonfiguration** die Aktion **Konto hinzufügen …** wählen, den tatsächlichen EML-Wurzelordner angeben und das Konto benennen. Das funktioniert mit vorhandenen Verzeichnisbäumen einschließlich leerer Ordner. Bei alten Go-Archiven den EML-Ordner auswählen. Weitere Konten können eigene, getrennte Verzeichnisbäume verwenden.
3. Das ausgewählte Konto wird im Hintergrund abgeglichen. Der zuletzt abgeschlossene Katalog ist sofort nutzbar. **Aktualisieren** berücksichtigt hinzugefügte, geänderte und entfernte Dateien. **Index neu aufbauen** prüft auch Änderungen bei unveränderter Größe und Änderungszeit.
4. Einen Ordner wählen, Suchbegriffe eingeben und Enter drücken. Die Suche umfasst seine Unterordner. **Alle Konten durchsuchen** erweitert die Suche auf die gesamte Datenbank. **FTS5-Syntax** unterstützt unter anderem `subject:Rechnung`, `anna OR bob`, Phrasen und Wortpräfixe. Die Spaltenköpfe sortieren die Liste.
5. Die Vorschau liest die Original-EML. Doppelklick oder Eingabetaste auf einer Nachrichtenzeile öffnet einen eigenen Nachrichtenreiter. Im Reiter **Anhänge** lassen sich Dateien speichern und unterstützte Typen extern öffnen. Externe Ressourcen sind in der Vorschau gesperrt. Eingebettete CID-Bilder werden lokal dargestellt. Die Textgrenze für Vorschau und Suchindex beträgt 2 MiB je MIME-Teil. Anhänge werden vollständig gestreamt.

## Arbeitsbereich und zuletzt geöffnete Datenbanken

Der Baum-Reiter links zeigt die Archivordner. Der Zahnrad-Reiter zeigt die Konten, ihre lokalen EML-Wurzeln und für das ausgewählte Konto die Serverordner und die Aufbewahrungsfrist. Ordner, Konfiguration, Nachrichtenliste, Vorschau und geöffnete Nachrichten lassen sich an ihrem Reiter verschieben. Am Rand einer anderen Ansicht entsteht eine Teilung. Außerhalb des Hauptfensters entsteht ein eigenes Fenster. Über **Ansicht** lassen sich geschlossene Standardansichten erneut öffnen.

Auf macOS erscheinen **Datei** und **Ansicht** in der Bildschirmmenüleiste des aktiven Fensters. **⌘Q** beendet MailArchive. Unter Windows und Linux enthält jedes Fenster seine Menüleiste mit **Datei → Beenden**. In ausgelagerten Fenstern schließt **Datei → Fenster schließen** das betreffende Fenster.

**Datei → Zuletzt geöffnet** führt bis zu zehn erfolgreich geöffnete Datenbanken. Ohne Startargument öffnet MailArchive die zuletzt verwendete Datenbank, sofern die Datei verfügbar ist. Die Benutzerkonfiguration liegt unter macOS in `~/Library/Application Support/MailArchive/config.json`, unter Windows in `%APPDATA%/MailArchive/config.json` und unter Linux in `$XDG_CONFIG_HOME/MailArchive/config.json` bzw. `~/.config/MailArchive/config.json`.

## Serverabgleich

Ein Konto funktioniert ohne Serververbindung. Im Zahnrad-Reiter das Konto wählen und **Servereinstellungen …** öffnen. **Speichern** übernimmt die IMAP- oder JMAP-Konfiguration samt Aufbewahrungsfrist. Der Abruf wird separat über **Serverabgleich …** gestartet. Eine Verbindung ist je Konto aktiv. Beim Wechsel des Protokolls oder Postfachs bleiben frühere Zuordnungen in der Datenbank erhalten. Server, Benutzer, Abrufbereich und Frist werden gespeichert. Das Passwort oder Token kann für einen einzelnen Abruf eingegeben oder über **Im Systemschlüsselbund speichern** hinterlegt werden. Ein leeres Passwortfeld verwendet das zuvor gespeicherte Geheimnis für dieselbe Verbindung. Auf einem neuen Rechner die Zugangsdaten erneut eingeben.

- **IMAP** verwendet TLS oder verpflichtendes STARTTLS. Basisordner zeilenweise mit dem Trennzeichen des Servers angeben. Ein leeres Feld umfasst alle auswählbaren Ordner. Die Bindung umfasst Verbindung, Mailbox, UIDVALIDITY und UID. Bei einem Wechsel der UIDVALIDITY wird erneut geprüft. Liefert der Server über OBJECTID stabile Email-IDs, können Verschiebungen auch über Mailboxgrenzen nachvollzogen werden. Ohne eindeutige Identität wird die Zielablage angelegt und die bisherige EML erhalten.
- **JMAP** benötigt die HTTPS-URL der Session sowie ein Bearer-Token oder Basic-Zugangsdaten. Die optionale JMAP-Konto-ID wählt das Serverkonto. Bei leerer Angabe wird das primäre Konto beim ersten erfolgreichen Verbindungsaufbau fest zugeordnet. Serverordner mit `/` als Hierarchietrenner eingeben. EMLs stammen aus dem Original-Blob. Mailbox- und Email-Änderungsstände sind getrennt. Ein unbrauchbarer Änderungsstand führt zu einer neuen Inventur.

Die Serverordner werden als lokale Verzeichnisse abgebildet. Eine Nachricht in zwei synchronisierten Ordnern hat zwei lesbare EML-Pfade. Eine schon vorhandene byteidentische EML im passenden Ordner kann ihren Namen behalten. Frei einsortierte Bestandsdateien bleiben beim Einlesen an ihrem Platz. Bei einer bestätigten Verschiebung wird die neue Ablage vor dem Entfernen der bisherigen verwalteten Datei geprüft. Nicht eindeutig zuordenbare, geänderte und ursprünglich frei abgelegte Dateien bleiben erhalten.

## Aufbewahrung und Status

Eine leere Frist oder `0` schaltet die Löschung aus. Eine positive Anzahl ganzer Tage aktiviert **Abrufen und alte Mails löschen**. Das Alter zählt ab IMAP-INTERNALDATE bzw. JMAP-receivedAt. Erst eine bereits lokal gebundene Mail kommt für die Frist infrage. Unmittelbar vor dem Löschauftrag prüft die Anwendung die Serveridentität, das Alter, die vollständige Länge und SHA-256 der lokalen und erneut vom Server gelesenen Rohdaten.

IMAP löscht gezielt über UID EXPUNGE. JMAP löscht die Email mit allen ihren Mailboxmitgliedschaften über Email/set mit ifInState. Für JMAP müssen das persönliche Konto beschreibbar, die Mailboxen einsehbar, alle Mitgliedschaften im Abrufbereich und die nötigen Entfernungsrechte vorhanden sein. Bei einem Zustandskonflikt oder unbestätigten Löschauftrag wird der nächste Abgleich zur Klärung herangezogen.

Nach einer Serverlöschung bleiben die lokalen Dateien samt Anhängen erhalten und durchsuchbar. Liste und Nachrichtendetails zeigen den zuletzt festgestellten Serverstatus und bei bestätigten Zuordnungen den Prüfzeitpunkt. Bei eingeschränktem Abrufbereich wird das Fehlen im geprüften Bereich ausgewiesen. **Serverstatus unbekannt** kennzeichnet unter anderem EMLs ohne Bindung an die aktive Verbindung. Die Detailansicht zeigt außerdem die Ersterfassung.

## Sichern und umziehen

Die ausgewählte Datenbank enthält Konten, Pfade, Suchindex, Ersterfassung, Serverbindungen und Synchronisationsstände. Für eine Dateikopie MailArchive auf allen beteiligten Rechnern schließen und die Datenbank samt eventuell vorhandener SQLite-Begleitdateien sowie alle EML-Wurzeln zusammen sichern. Auf dem Zielrechner die Datenbank öffnen, das jeweilige Konto auswählen und einen geänderten Pfad über **EML-Verzeichnis zuordnen …** angeben. Danach erfolgt ein vollständiger lokaler Abgleich. Nachrichten können auch mit einer neuen Datenbank allein aus den EML-Dateien erschlossen werden. Frühere Synchronisationsstände gehören zur ursprünglichen Datenbank.

Ein Verzeichnis als Startargument öffnet weiterhin den bisherigen Einzelarchiv-Modus mit separatem Profilcache. Die Mehrkontenfunktionen und JMAP sind über die wählbare Archivdatenbank verfügbar.

## Aufbau und Prüfung

Der Paketbuild verwendet JDK 25 mit aktuellem Wartungsstand und JavaFX 27.0.1.1. Die Version der OpenJFX-Module ist unabhängig vom eingebundenen NeitzelLib-Snapshot im POM festgelegt.

- `archive` enthält die vom UI unabhängigen Dienste für EML-Pfade, MIME, FTS5 und den IMAP- und JMAP-Abgleich mit optionaler Aufbewahrungsfrist.
- `ui` enthält die JavaFX-Oberfläche mit NeitzelLib-Konfigurationspfad, DataGrid und Statusleiste. Zugriff auf EML und SQLite läuft im Hintergrund.

```sh
./mvnw verify
```
