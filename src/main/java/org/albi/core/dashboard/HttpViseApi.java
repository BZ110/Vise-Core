package org.albi.core.dashboard;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import org.albi.core.api.ViseApi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class HttpViseApi {
    static final String ROOT = "/api/v1";
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final int MAX_BODY = 4096;

    private final ViseApi api;

    HttpViseApi(ViseApi api) {
        this.api = api;
    }

    static boolean matches(String path) {
        return path.equals(ROOT) || path.startsWith(ROOT + "/");
    }

    static ApiKeys.Scope scope(String method, String path) {
        if (method.equals("GET")) return ApiKeys.Scope.READ;
        if (path.startsWith(ROOT + "/players/") && path.endsWith("/actions")) return ApiKeys.Scope.ACT;
        return ApiKeys.Scope.MANAGE;
    }

    Response handle(HttpExchange exchange, String path) throws IOException {
        try {
            String route = path.substring(ROOT.length());
            String method = exchange.getRequestMethod();
            if (!method.equals("GET") && !method.equals("POST")) return error(405, "Method not allowed.");
            if (method.equals("POST")) return post(exchange, route);
            String raw = exchange.getRequestURI().getRawQuery();
            Map<String, String> params = raw == null || raw.isEmpty() ? Map.of()
                    : raw.length() <= 1024 ? DashboardServer.parseFields(raw) : null;
            if (params == null) return error(400, "Invalid query parameters.");

            return switch (route) {
                case "", "/" -> ok(Map.of("version", ViseApi.VERSION, "resources", List.of(
                        "server", "servers", "players", "leaderboards", "ranked",
                        "ranked/matches", "gameplay", "storage", "data", "actions")));
                case "/server" -> ok(await(api.server()));
                case "/servers" -> ok(await(api.peers()));
                case "/players" -> ok(await(api.players(params.get("q"), uuid(params.get("after"), false), limit(params))));
                case "/leaderboards" -> ok(await(api.leaderboard(params.get("game"),
                        enumValue(ViseApi.Metric.class, params.getOrDefault("metric", "rating")), limit(params))));
                case "/ranked" -> ok(await(api.ranked()));
                case "/ranked/matches" -> ok(await(api.matches(uuid(params.get("player"), false), limit(params))));
                case "/gameplay" -> ok(await(api.gameplay()));
                case "/storage" -> ok(await(api.storage()));
                case "/data" -> ok(await(api.data()));
                case "/actions" -> ok(Map.of("playerActions", ViseApi.PlayerAction.values(),
                        "serverActions", List.of("announce", "reload-interface", "backup-data", "migrate-data", "edit-data")));
                default -> item(route, params);
            };
        } catch (IllegalArgumentException | JsonParseException error) {
            return error(400, error.getMessage());
        } catch (TimeoutException error) {
            return error(503, "The operation timed out. Check its outcome before retrying.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return error(503, "The API is temporarily unavailable.");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) cause = cause.getCause();
            if (cause instanceof IllegalArgumentException) return error(400, cause.getMessage());
            if (cause instanceof IllegalStateException) return error(409, cause.getMessage());
            return error(503, "The requested service is temporarily unavailable.");
        }
    }

    private Response post(HttpExchange exchange, String route) throws IOException, ExecutionException, InterruptedException, TimeoutException {
        return switch (route) {
            case "/actions/announce" -> ok(Map.of("recipients", await(api.announce(string(body(exchange), "message", true)))));
            case "/actions/reload-interface" -> await(api.reloadInterface())
                    ? ok(Map.of("reloaded", true)) : error(409, "Could not reload the language and menu files.");
            case "/actions/backup-data" -> ok(Map.of("message", await(api.backupData())));
            case "/actions/migrate-data" -> ok(Map.of("message", await(api.migrateData())));
            case "/actions/edit-data" -> {
                JsonObject edit = body(exchange);
                var fields = edit.get("fields");
                if (fields == null || !fields.isJsonObject()) throw new IllegalArgumentException("Provide a fields object.");
                Map<String, String> values = new HashMap<>();
                for (var field : fields.getAsJsonObject().entrySet()) {
                    if (!field.getValue().isJsonPrimitive()) throw new IllegalArgumentException("Fields must contain scalar values.");
                    values.put(field.getKey(), field.getValue().getAsString());
                }
                yield ok(Map.of("message", await(api.editData(string(edit, "id", true), string(edit, "version", true), values))));
            }
            default -> {
                var parts = route.split("/", -1);
                if (parts.length != 4 || !parts[1].equals("players") || !parts[3].equals("actions")) {
                    yield error(404, "Unknown API route.");
                }
                JsonObject fields = body(exchange);
                var action = enumValue(ViseApi.PlayerAction.class, string(fields, "action", true));
                yield ok(await(api.act(uuid(parts[2], true), action, string(fields, "target", false))));
            }
        };
    }

    private Response item(String route, Map<String, String> params) throws InterruptedException, ExecutionException, TimeoutException {
        var parts = route.split("/", -1);
        if (parts.length == 3 && parts[1].equals("players")) {
            var profile = await(api.player(uuid(parts[2], true)));
            return profile == null ? error(404, "Player profile not found.") : ok(profile);
        }
        if (parts.length == 4 && parts[1].equals("ranked") && parts[2].equals("matches")) {
            var match = await(api.match(parts[3]));
            return match == null ? error(404, "Ranked match not found.") : ok(match);
        }
        if (parts.length == 5 && parts[1].equals("ranked") && parts[2].equals("matches") && parts[4].equals("telemetry")) {
            var stream = enumValue(ViseApi.TelemetryStream.class, params.getOrDefault("stream", "hits"));
            int offset = Integer.parseInt(params.getOrDefault("offset", "0"));
            var samples = await(api.telemetry(parts[3], stream, offset, limit(params)));
            return samples == null ? error(404, "Ranked match not found.") : ok(samples);
        }
        return error(404, "Unknown API route.");
    }

    private static JsonObject body(HttpExchange exchange) throws IOException {
        String header = DashboardNetwork.singleHeader(exchange.getRequestHeaders(), "Content-Type");
        if (header == null || !header.split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
            throw new IllegalArgumentException("Send an application/json object.");
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new IllegalArgumentException("Request body is too large.");
        var value = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        if (!value.isJsonObject()) throw new IllegalArgumentException("Send a JSON object.");
        return value.getAsJsonObject();
    }

    private static String string(JsonObject body, String name, boolean required) {
        var value = body.get(name);
        if (!required && (value == null || value.isJsonNull())) return null;
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Provide a string for " + name + ".");
        }
        return value.getAsString();
    }

    private static int limit(Map<String, String> query) {
        try {
            int limit = Integer.parseInt(query.getOrDefault("limit", "25"));
            if (limit >= 1 && limit <= 100) return limit;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("limit must be between 1 and 100.");
    }

    private static UUID uuid(String value, boolean required) {
        if (!required && value == null) return null;
        if (value != null && value.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) return UUID.fromString(value);
        throw new IllegalArgumentException("A valid UUID is required.");
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        try { return Enum.valueOf(type, value.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Unknown " + type.getSimpleName() + "."); }
    }

    private static <T> T await(CompletableFuture<T> result) throws InterruptedException, ExecutionException, TimeoutException {
        try { return result.get(15, TimeUnit.SECONDS); }
        catch (InterruptedException | TimeoutException failure) {
            result.cancel(false);
            throw failure;
        }
    }

    static Response error(int status, String message) {
        return new Response(status, JSON.toJson(Map.of("error", message == null ? "Request failed." : message)));
    }

    private static Response ok(Object value) {
        return new Response(200, JSON.toJson(value));
    }

    record Response(int status, String json) {}
}
