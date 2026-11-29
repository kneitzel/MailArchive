package de.neitzel.mailarchive.archive;

import com.google.gson.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Performs session discovery, JMAP method calls and raw blob downloads for mail synchronization. */
class JmapClient implements AutoCloseable {
    /** JMAP capability URI used for core. */
    static final String CORE = "urn:ietf:params:jmap:core";
    /** JMAP capability URI used for mail. */
    static final String MAIL = "urn:ietf:params:jmap:mail";
    /** JSON codec used for the persisted or exchanged archive data. */
    static final Gson JSON = new GsonBuilder().serializeNulls().create();
    /** HTTP transport for session discovery, method requests and raw downloads. */
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    /** HTTP Authorization header assembled from the chosen connection profile. */
    private final String authorization;
    /** Method-call URL discovered from the JMAP session. */
    private String api;
    /** Blob download URL template from the current JMAP session. */
    private String download;
    /** Mail account identifier selected during JMAP session discovery. */
    private String account;
    /** Whether the selected JMAP account is marked personal. */
    boolean personal;
    /** Whether the selected JMAP account permits modifications. */
    boolean writable;
    /** Maximum object count requested in a single JMAP get call. */
    int batch = 100;

    /**
     * Initializes the JMAP client with the supplied profile.
     *
     * @param profile server settings and synchronization scope for the account
     * @param secret credential used to authenticate the connection
     */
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

    /**
     * Reads the JMAP session and chooses the account and endpoints used for mail access.
     *
     * @param profile server settings and synchronization scope for the account
     * @return identifier of the selected mail account
     * @throws IOException if the session cannot be fetched or the selected account does not provide JMAP Mail
     * @throws InterruptedException if the waiting thread is interrupted
     */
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

    /**
     * Reads a named JSON string from a JMAP response.
     *
     * @param o JSON response object containing the requested property
     * @param key name of the response property to read
     * @return a named JSON string from a JMAP response
     */
    static String str(JsonObject o, String key) {
        return o.get(key).getAsString();
    }

    /**
     * Collects the object identifiers supplied by the JMAP response.
     *
     * @param o JSON response object containing the requested property
     * @param key name of the response property to read
     * @return the object identifiers supplied by the JMAP response
     */
    static List<String> ids(JsonObject o, String key) {
        return o.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString).toList();
    }

    /** JMAP method-level error returned in a successful HTTP response. */
    static final class MethodError extends IOException {
        /** Error type returned by the JMAP server. */
        final String type;

        /**
         * Initializes the method error for JMAP client with the supplied type.
         *
         * @param type error type returned by the JMAP server
         */
        MethodError(String type) {
            super("JMAP-Anfrage fehlgeschlagen · " + type);
            this.type = type;
        }
    }

    /**
     * Submits a JMAP method call and returns its matching response arguments.
     *
     * @param method fully qualified JMAP method name such as Email/get
     * @param args arguments object sent with the JMAP method call
     * @return response arguments for the named JMAP method
     * @throws IOException if the HTTP exchange fails or the server returns an error or an unexpected method response
     * @throws InterruptedException if the waiting thread is interrupted
     */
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

    /**
     * Downloads the raw message bytes from the session's blob endpoint.
     *
     * @param blob server identifier or data for the message payload
     * @return response stream containing the raw message bytes, to be closed by the caller
     * @throws IOException if the message exchange or local file access fails
     * @throws InterruptedException if the waiting thread is interrupted
     */
    InputStream blob(String blob) throws IOException, InterruptedException {
        return request(
                download.replace("{accountId}", encode(account))
                        .replace("{blobId}", encode(blob))
                        .replace("{name}", "message.eml")
                        .replace("{type}", "message%2Frfc822"),
                null);
    }

    /**
     * Escapes a value for use in a JMAP download URL.
     *
     * @param s statement or text being processed
     * @return percent-encoded URL component
     */
    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Validates the remote URL and sends an authenticated request, rejecting unsuccessful HTTP responses.
     *
     * @param url endpoint or resource address
     * @param content serialized JSON body for a POST request, or {@code null} for a GET request
     * @return body stream of the successful HTTP response, to be closed by the caller
     * @throws IOException if the endpoint is ineligible, the exchange fails or the server returns an unsuccessful status
     * @throws InterruptedException if the waiting thread is interrupted
     */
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

    /** {@inheritDoc} */
    @Override
    public void close() {
        http.close();
    }
}
