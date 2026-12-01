package org.albi.core.dashboard;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.albi.core.Core;
import org.albi.core.data.PluginDataStorage;
import org.bukkit.configuration.file.FileConfiguration;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

public final class DashboardServer implements AutoCloseable {
    private static final String COOKIE_NAME = "__Host-vise_dashboard";
    private static final String COOKIE_FLAGS = "; Path=/; Secure; HttpOnly; SameSite=Strict";
    private static final int MAX_FORM_BYTES = 4096;
    private static final String HTML = "text/html; charset=utf-8";
    private static final String JSON = "application/json; charset=utf-8";

    private final HttpsServer server;
    private final ThreadPoolExecutor executor;
    private final DashboardAuth auth;
    private final DashboardNetwork network;
    private final DashboardData data;
    private final HttpViseApi api;
    private final ApiKeys apiKeys;
    private final byte[] console;
    private final byte[] script;
    private final byte[] stylesheet;
    private final Logger logger;

    public static DashboardServer start(Core plugin) {
        FileConfiguration config = plugin.getConfig();
        Logger logger = plugin.getLogger();
        Path directory = plugin.getDataFolder().toPath().resolve("dashboard");
        try {
            var passwords = new DashboardPasswords(directory, logger);
            if (!config.getBoolean("dashboard.enabled")) return null;

            int port = config.getInt("dashboard.port", 8443);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("dashboard.port must be between 1 and 65535.");
            String bind = config.getString("dashboard.bind_address", "0.0.0.0").strip();
            if (bind.isEmpty()) throw new IllegalArgumentException("dashboard.bind_address cannot be blank.");
            String domain = config.getString("dashboard.domain", "").strip();
            boolean cloudflare = config.getBoolean("dashboard.cloudflare_proxy");
            var network = new DashboardNetwork(domain, cloudflare, directory);
            String password = System.getenv("VISE_DASHBOARD_KEYSTORE_PASSWORD");
            if (password == null) password = config.getString("dashboard.keystore_password", "");
            if (password.isEmpty()) throw new IllegalArgumentException("Set the dashboard TLS keystore password.");
            Path keystore = directory.resolve(config.getString("dashboard.keystore_file", "tls.p12"));
            SSLContext tls = loadTls(keystore, password.toCharArray());
            boolean initialPassword = passwords.needsChange();
            var data = new DashboardData(plugin);
            var dashboard = new DashboardServer(new InetSocketAddress(bind, port), tls,
                    new DashboardAuth(passwords, Clock.systemUTC()), network, data,
                    new HttpViseApi(plugin.getViseApi()), ApiKeys.from(config.getConfigurationSection("dashboard.api.keys"), logger), logger);
            data.start();
            logger.info("Vise Core dashboard is listening for HTTPS on " + bind + ":" + port + ".");
            if (initialPassword) {
                logger.info("Sign in with the password in dashboard/" + DashboardPasswords.INITIAL_FILE
                        + " and replace it to finish dashboard setup.");
            }
            return dashboard;
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            logger.warning("Dashboard unavailable. " + e.getMessage());
            return null;
        }
    }

    private DashboardServer(InetSocketAddress bind, SSLContext tls, DashboardAuth auth, DashboardNetwork network,
                            DashboardData data, HttpViseApi api, ApiKeys apiKeys, Logger logger) throws IOException {
        this.auth = auth;
        this.network = network;
        this.data = data;
        this.api = api;
        this.apiKeys = apiKeys;
        this.logger = logger;
        this.stylesheet = asset("dashboard.css");
        this.console = asset("console.html");
        this.script = asset("console.js");
        this.server = HttpsServer.create(bind, 32);
        this.executor = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
                Thread.ofPlatform().daemon().name("vise-dashboard-", 1).inheritInheritableThreadLocals(false).factory());
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters connection) {
                var parameters = tls.getDefaultSSLParameters();
                parameters.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                connection.setSSLParameters(parameters);
            }
        });
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    private static byte[] asset(String name) throws IOException {
        try (var resource = DashboardServer.class.getResourceAsStream("/dashboard/" + name)) {
            if (resource == null) throw new IOException("Dashboard asset " + name + " is missing from the plugin.");
            return resource.readAllBytes();
        }
    }

    static SSLContext loadTls(Path path, char[] password) throws IOException, GeneralSecurityException {
        try {
            KeyStore keystore = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(path)) {
                keystore.load(in, password);
            }
            boolean hasServerKey = false;
            var aliases = keystore.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (keystore.entryInstanceOf(alias, KeyStore.PrivateKeyEntry.class)
                        && keystore.getCertificate(alias) instanceof X509Certificate certificate) {
                    certificate.checkValidity();
                    hasServerKey = true;
                }
            }
            if (!hasServerKey) throw new GeneralSecurityException("The dashboard TLS keystore needs a certificate and private key.");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keystore, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var response = exchange.getResponseHeaders();
            response.set("Cache-Control", "no-store");
            response.set("X-Content-Type-Options", "nosniff");
            response.set("Referrer-Policy", "same-origin");
            response.set("Content-Security-Policy", "default-src 'none'; style-src 'self'; script-src 'self'; connect-src 'self'; form-action 'self'; "
                    + "frame-ancestors 'none'; base-uri 'none'");

            var headers = exchange.getRequestHeaders();
            var address = network.clientAddress(exchange.getRemoteAddress().getAddress(), headers);
            String origin = network.requestOrigin(headers);
            if (address == null || origin == null) {
                plain(exchange, 403, "Forbidden");
                return;
            }

            String token = sessionCookie(exchange);
            String path = exchange.getRequestURI().getRawPath();
            if (HttpViseApi.matches(path)) {
                api(exchange, path, token);
                return;
            }
            if (exchange.getRequestMethod().equals("POST") && !origin.equals(DashboardNetwork.singleHeader(headers, "Origin"))) {
                plain(exchange, 403, "Forbidden");
                return;
            }
            if (path.startsWith("/api/") && auth.access(token) != DashboardAuth.Access.SIGNED_IN) {
                plain(exchange, 401, "Sign in to view the dashboard.");
                return;
            }
            switch (exchange.getRequestMethod() + " " + path) {
                case "GET /dashboard.css" -> send(exchange, 200, "text/css; charset=utf-8", stylesheet);
                case "GET /console.js" -> send(exchange, 200, "text/javascript; charset=utf-8", script);
                case "GET /" -> home(exchange, token);
                case "GET /api/state" -> json(exchange, 200, data.state());
                case "POST /api/peer-request" -> requestPeer(exchange);
                case "GET /api/peer-response" -> readPeer(exchange);
                case "POST /api/reload-interface" -> reloadInterface(exchange);
                case "POST /api/announce" -> announce(exchange);
                case "GET /api/plugin-data" -> dataOperation(exchange, data::pluginData);
                case "POST /api/plugin-data/migrate" -> dataOperation(exchange, data::migratePluginData);
                case "POST /api/plugin-data/backup" -> dataOperation(exchange, data::backupPluginData);
                case "POST /api/plugin-data/edit" -> editData(exchange);
                case "POST /login" -> login(exchange, address);
                case "POST /setup" -> setup(exchange, token);
                case "POST /logout" -> {
                    auth.signOut(token);
                    cookie(exchange, "", 0);
                    redirectHome(exchange);
                }
                default -> plain(exchange, 404, "Page not found");
            }
        }
    }

    private void api(HttpExchange exchange, String path, String session) throws IOException {
        var headers = exchange.getRequestHeaders();
        var required = HttpViseApi.scope(exchange.getRequestMethod(), path);
        boolean browserRead = !headers.containsKey("Authorization") && required == ApiKeys.Scope.READ
                && auth.access(session) == DashboardAuth.Access.SIGNED_IN;
        var scopes = apiKeys.authorize(DashboardNetwork.singleHeader(headers, "Authorization"));
        HttpViseApi.Response response;
        if (browserRead || scopes.contains(required)) {
            response = api.handle(exchange, path);
        } else if (scopes.isEmpty()) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"Vise Core API\"");
            response = HttpViseApi.error(401, "A valid API token is required.");
        } else {
            response = HttpViseApi.error(403, "The API token is missing the required scope.");
        }
        json(exchange, response.status(), response.json());
    }

    private void home(HttpExchange exchange, String token) throws IOException {
        switch (auth.access(token)) {
            case SIGNED_OUT -> html(exchange, 200, DashboardPages.signIn(""));
            case CHANGE_PASSWORD -> html(exchange, 200, DashboardPages.setup(""));
            case SIGNED_IN -> send(exchange, 200, HTML, console);
        }
    }

    private void requestPeer(HttpExchange exchange) throws IOException {
        var fields = form(exchange);
        String server = fields == null ? null : fields.get("server");
        if (!DashboardPeers.validServer(server)) {
            plain(exchange, 400, "Choose a valid server.");
            return;
        }
        String ticket = data.request(server);
        if (ticket == null) plain(exchange, 503, "That peer cannot be contacted right now.");
        else json(exchange, 202, "{\"ticket\":\"" + ticket + "\"}");
    }

    private void readPeer(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        var fields = query == null || query.length() > 256 ? null : parseFields(query);
        String server = fields == null ? null : fields.get("server");
        String ticket = fields == null ? null : fields.get("ticket");
        if (!DashboardPeers.validServer(server) || !DashboardPeers.validTicket(ticket)) {
            plain(exchange, 400, "Invalid peer request.");
            return;
        }
        String report = data.response(server, ticket);
        if (report == null) json(exchange, 202, "{}");
        else json(exchange, 200, report);
    }

    private void reloadInterface(HttpExchange exchange) throws IOException {
        boolean reloaded;
        try {
            reloaded = data.reloadInterface();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            plain(exchange, 503, "Could not reload the interface. Check the server log.");
            return;
        }
        if (reloaded) json(exchange, 200, "{}");
        else plain(exchange, 409, "Could not reload lang.yml or gui.yml. Check the server log.");
    }

    private void announce(HttpExchange exchange) throws IOException {
        var fields = form(exchange);
        String message = fields == null ? null : fields.get("message");
        if (message == null || message.isBlank() || message.length() > 200
                || message.codePoints().anyMatch(Character::isISOControl)) {
            plain(exchange, 400, "Enter a one-line announcement of up to 200 characters.");
            return;
        }
        int recipients;
        try {
            recipients = data.announce(message.strip());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            plain(exchange, 503, "Could not deliver the announcement. Check the server log.");
            return;
        }
        json(exchange, 200, "{\"recipients\":" + recipients + "}");
    }

    private void editData(HttpExchange exchange) throws IOException {
        var fields = form(exchange);
        if (fields == null) {
            plain(exchange, 400, "Invalid data form.");
            return;
        }
        dataOperation(exchange, () -> data.editPluginData(fields));
    }

    private static void dataOperation(HttpExchange exchange, Callable<String> operation) throws IOException {
        String result;
        try {
            result = operation.call();
        } catch (Exception failure) {
            Throwable cause = failure;
            while (cause instanceof ExecutionException && cause.getCause() != null) cause = cause.getCause();
            if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
            if (cause instanceof TimeoutException) {
                plain(exchange, 503, "The operation is still pending. Refresh the storage status before retrying.");
            } else {
                int code = cause instanceof IllegalArgumentException ? 400 : cause instanceof IllegalStateException ? 409 : 503;
                plain(exchange, code, cause instanceof IllegalArgumentException ? cause.getMessage() : PluginDataStorage.describe(cause));
            }
            return;
        }
        json(exchange, 200, result);
    }

    private void login(HttpExchange exchange, InetAddress address) throws IOException {
        var fields = form(exchange);
        if (fields == null) {
            plain(exchange, 400, "Invalid login form");
            return;
        }
        DashboardAuth.Login result;
        try {
            result = auth.login(address, fields.get("password"));
        } catch (GeneralSecurityException e) {
            logger.warning("Could not verify the dashboard password.");
            plain(exchange, 500, "Unable to sign in");
            return;
        }
        if (result.token() != null) {
            cookie(exchange, result.token(), DashboardAuth.SESSION_TIME.toSeconds());
            redirectHome(exchange);
        } else if (result.retryAfter() > 0) {
            exchange.getResponseHeaders().set("Retry-After", Long.toString(result.retryAfter()));
            String message = result.busy() ? "Sign-in is busy. Try again in a minute."
                    : "Too many failed attempts. Try again in " + Math.ceilDiv(result.retryAfter(), 60) + " minute(s).";
            html(exchange, 429, DashboardPages.signIn(message));
        } else {
            html(exchange, 401, DashboardPages.signIn("Incorrect password."));
        }
    }

    private void setup(HttpExchange exchange, String token) throws IOException {
        if (auth.access(token) != DashboardAuth.Access.CHANGE_PASSWORD) {
            redirectHome(exchange);
            return;
        }
        var fields = form(exchange);
        String password = fields == null ? null : fields.get("password");
        if (password == null || !password.equals(fields.get("confirmation"))) {
            html(exchange, 400, DashboardPages.setup("The two passwords must match."));
            return;
        }
        String replacement;
        try {
            replacement = auth.changeInitialPassword(token, password);
        } catch (IllegalArgumentException e) {
            html(exchange, 400, DashboardPages.setup(e.getMessage()));
            return;
        } catch (IOException | GeneralSecurityException e) {
            logger.warning("Could not save the dashboard password. Check the dashboard directory permissions.");
            html(exchange, 500, DashboardPages.setup("Could not save your password. Check the server log and try again."));
            return;
        }
        if (replacement != null) cookie(exchange, replacement, DashboardAuth.SESSION_TIME.toSeconds());
        redirectHome(exchange);
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        String type = DashboardNetwork.singleHeader(exchange.getRequestHeaders(), "Content-Type");
        if (type == null || !type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT)
                .equals("application/x-www-form-urlencoded")) return null;
        byte[] body = exchange.getRequestBody().readNBytes(MAX_FORM_BYTES + 1);
        if (body.length > MAX_FORM_BYTES) return null;

        return parseFields(new String(body, StandardCharsets.UTF_8));
    }

    static Map<String, String> parseFields(String body) {
        var fields = new HashMap<String, String>();
        try {
            for (String pair : body.split("&")) {
                int equals = pair.indexOf('=');
                if (equals < 0) return null;
                String key = URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
                if (fields.putIfAbsent(key, value) != null) return null;
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        return fields;
    }

    private static String sessionCookie(HttpExchange exchange) {
        String prefix = COOKIE_NAME + "=";
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String cookie : header.split(";")) {
                String value = cookie.strip();
                if (value.startsWith(prefix) && value.length() == prefix.length() + 64) {
                    return value.substring(prefix.length());
                }
            }
        }
        return null;
    }

    private static void cookie(HttpExchange exchange, String token, long seconds) {
        exchange.getResponseHeaders().set("Set-Cookie", COOKIE_NAME + "=" + token + "; Max-Age=" + seconds + COOKIE_FLAGS);
    }

    private static void redirectHome(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Location", "/");
        exchange.sendResponseHeaders(303, -1);
    }

    private static void html(HttpExchange exchange, int status, String html) throws IOException {
        send(exchange, status, HTML, html.getBytes(StandardCharsets.UTF_8));
    }

    private static void json(HttpExchange exchange, int status, String json) throws IOException {
        send(exchange, status, JSON, json.getBytes(StandardCharsets.UTF_8));
    }

    private static void plain(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, "text/plain; charset=utf-8", message.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    @Override
    public void close() {
        data.close();
        server.stop(0);
        executor.shutdownNow();
    }
}
