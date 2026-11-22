package de.neitzel.mailarchive.archive;

import com.google.gson.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

class JmapClient implements AutoCloseable {
    static final String CORE = "urn:ietf:params:jmap:core", MAIL = "urn:ietf:params:jmap:mail";
    static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final String authorization;
    private String api, download, account;
    boolean personal, writable;
    int batch = 100;

    JmapClient(ArchiveDatabase.Profile profile, String secret) {
        authorization =
                "Bearer".equals(profile.security())
                        ? "Bearer " + secret
                        : "Basic "
                                + Base64.getEncoder()
                                        .encodeToString(
                                                (profile.user() + ":" + secret)
                                                        .getBytes(StandardCharsets.UTF_8));
    }

    String discover(ArchiveDatabase.Profile profile) throws IOException, InterruptedException {
        JsonObject session;
        try (var response = request(profile.endpoint(), null)) {
            session =
                    JsonParser.parseReader(new InputStreamReader(response, StandardCharsets.UTF_8))
                            .getAsJsonObject();
        }
        api = str(session, "apiUrl");
        download = str(session, "downloadUrl");
        account =
                profile.remoteAccount().isBlank()
                        ? str(session.getAsJsonObject("primaryAccounts"), MAIL)
                        : profile.remoteAccount();
        var selected = session.getAsJsonObject("accounts").getAsJsonObject(account);
        if (selected == null || !selected.getAsJsonObject("accountCapabilities").has(MAIL))
            throw new IOException("JMAP-Mailkonto nicht verfügbar.");
        personal = selected.get("isPersonal").getAsBoolean();
        writable = !selected.get("isReadOnly").getAsBoolean();
        batch =
                Math.clamp(
                        session.getAsJsonObject("capabilities")
                                .getAsJsonObject(CORE)
                                .get("maxObjectsInGet")
                                .getAsInt(),
                        1,
                        100);
        return account;
    }

    static String str(JsonObject o, String key) {
        return o.get(key).getAsString();
    }

    static List<String> ids(JsonObject o, String key) {
        return o.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString).toList();
    }

    static final class MethodError extends IOException {
        final String type;

        MethodError(String type) {
            super("JMAP-Anfrage fehlgeschlagen · " + type);
            this.type = type;
        }
    }

    JsonObject call(String method, Map<String, ?> args) throws IOException, InterruptedException {
        var data = JSON.toJsonTree(args).getAsJsonObject();
        data.addProperty("accountId", account);
        var body =
                Map.of(
                        "using",
                        List.of(CORE, MAIL),
                        "methodCalls",
                        List.of(List.of(method, data, "c")));
        try (var input = request(api, JSON.toJson(body))) {
            var result =
                    JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8))
                            .getAsJsonObject()
                            .getAsJsonArray("methodResponses")
                            .get(0)
                            .getAsJsonArray();
            var value = result.get(1).getAsJsonObject();
            if (result.get(0).getAsString().equals("error"))
                throw new MethodError(str(value, "type"));
            if (!result.get(0).getAsString().equals(method)
                    || !result.get(2).getAsString().equals("c")
                    || !account.equals(str(value, "accountId")))
                throw new IOException("Unerwartete JMAP-Antwort.");
            return value;
        }
    }

    InputStream blob(String blob) throws IOException, InterruptedException {
        return request(
                download.replace("{accountId}", encode(account))
                        .replace("{blobId}", encode(blob))
                        .replace("{name}", "message.eml")
                        .replace("{type}", "message%2Frfc822"),
                null);
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private InputStream request(String url, String content)
            throws IOException, InterruptedException {
        var uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() != null)
            throw new IOException("JMAP benötigt eine HTTPS-Adresse.");
        var req =
                HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(60))
                        .header("Authorization", authorization);
        if (content != null)
            req.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(content));
        var res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (res.statusCode() != 200) {
            res.body().close();
            throw new IOException("JMAP-Server meldet HTTP " + res.statusCode());
        }
        return res.body();
    }

    @Override
    public void close() {
        http.close();
    }
}
