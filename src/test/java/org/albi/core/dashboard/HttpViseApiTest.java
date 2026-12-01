package org.albi.core.dashboard;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.albi.core.api.ViseApi;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class HttpViseApiTest {
    @Test
    void routesDirectoryAndTypedPlayerActionsAndRejectsMalformedRequests() throws Exception {
        var player = UUID.fromString("d36f5d09-0f20-4321-a642-6aa562f14d67");
        ViseApi service = (ViseApi) Proxy.newProxyInstance(ViseApi.class.getClassLoader(), new Class<?>[]{ViseApi.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "players" -> {
                        assertEquals("Alex_", args[0]);
                        assertNull(args[1]);
                        assertEquals(10, args[2]);
                        yield CompletableFuture.completedFuture(new ViseApi.Directory(
                                List.of(new ViseApi.PlayerEntry(player, "Alex_One", false)), null, true));
                    }
                    case "player" -> CompletableFuture.completedFuture(null);
                    case "act" -> {
                        assertArrayEquals(new Object[]{player, ViseApi.PlayerAction.SPECTATE, "OtherPlayer"}, args);
                        yield CompletableFuture.completedFuture(new ViseApi.ActionResult(true));
                    }
                    default -> throw new IllegalStateException(method.getName());
                });
        var api = new HttpViseApi(service);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (HttpClient client = HttpClient.newHttpClient()) {
            server.createContext("/api/v1", exchange -> {
                try (exchange) {
                    var result = api.handle(exchange, exchange.getRequestURI().getRawPath());
                    byte[] body = result.json().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(result.status(), body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
            var found = client.send(HttpRequest.newBuilder(URI.create(base + "/players?q=Alex_%26limit&limit=invalid")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, found.statusCode());
            assertNotNull(JsonParser.parseString(found.body()).getAsJsonObject().get("error"));
            var page = client.send(HttpRequest.newBuilder(URI.create(base + "/players?q=Alex_&limit=10")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Alex_One"));
            var absent = client.send(HttpRequest.newBuilder(URI.create(base + "/players/" + player)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, absent.statusCode());
            var action = client.send(HttpRequest.newBuilder(URI.create(base + "/players/" + player + "/actions"))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"action\":\"spectate\",\"target\":\"OtherPlayer\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, action.statusCode());
            assertTrue(JsonParser.parseString(action.body()).getAsJsonObject().get("dispatched").getAsBoolean());
        } finally {
            server.stop(0);
        }
    }
}
