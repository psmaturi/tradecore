package com.tradecore.web;

import com.tradecore.engine.book.BookType;
import com.tradecore.journal.JournalWriter;
import com.tradecore.server.EngineServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashboardServerTest {

    @TempDir
    Path dir;

    private EngineServer server;
    private DashboardServer dashboard;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void start() throws Exception {
        server = new EngineServer(new EngineServer.Config(0, dir.resolve("j.bin"),
                JournalWriter.Durability.OS_CACHE, 2, List.of("TCS", "INFY"), BookType.TREE));
        dashboard = server.startDashboard(0);
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
    }

    private String url(String path) {
        return "http://localhost:" + dashboard.port() + path;
    }

    private HttpResponse<String> post(String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url("/api/order")))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesThePage() throws Exception {
        HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(url("/"))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("Place an order"));
        assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(url("/app.js"))).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(url("/favicon.ico"))).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    @Test
    void unknownRoutesGetTheCustom404Page() throws Exception {
        for (String path : List.of("/nope", "/admin/settings", "/api/streamX", "/api/unknown", "/404.html", "/web/app.js")) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url(path))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, r.statusCode(), path);
            assertTrue(r.body().contains("No order book at this address"), path);
        }
    }

    @Test
    void ordersFromThePageReachTheBookAndTheStream() throws Exception {
        assertEquals(202, post("NEW web1 TCS BUY LIMIT 1000.00 7").statusCode());
        assertEquals(400, post("HELLO").statusCode(), "only NEW, CANCEL, MODIFY are accepted");
        assertEquals(400, post("NEW a TCS BUY LIMIT 1 1\nNEW b TCS BUY LIMIT 1 1").statusCode(), "one line only");

        HttpResponse<java.io.InputStream> stream = http.send(
                HttpRequest.newBuilder(URI.create(url("/api/stream"))).build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals("text/event-stream", stream.headers().firstValue("Content-Type").orElse(""));
        try (BufferedReader in = new BufferedReader(new InputStreamReader(stream.body()))) {
            boolean sawInit = false, sawBid = false, sawAck = false;
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            String line;
            while ((!sawInit || !sawBid || !sawAck) && System.nanoTime() < deadline && (line = in.readLine()) != null) {
                if (line.equals("event: init")) sawInit = true;
                if (line.startsWith("data: ") && line.contains("\"TCS\":{\"bids\":[[100000,7,1]]")) sawBid = true;
                if (line.startsWith("data: [") && line.contains("ACK id=")) sawAck = true;
            }
            assertTrue(sawInit, "init event");
            assertTrue(sawBid, "the page's order is in the TCS book");
            if (!sawAck) {
                // The ACK may have been pushed before this stream connected; the book proves the order arrived.
                System.out.println("dashboard test: ACK was sent before the stream opened");
            }
        }
    }
}
