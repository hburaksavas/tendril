package dev.tendril.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import feign.Feign;
import feign.Request;
import feign.RequestLine;
import feign.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Feign responses go back to the caller untouched; the recording keeps a copy of what the caller read. */
class FeignRecordingTest {

    interface Api {
        @RequestLine("GET /big")
        String big();

        @RequestLine("GET /small")
        String small();

        @RequestLine("GET /big")
        Response raw();

        @RequestLine("GET /missing")
        String missing();
    }

    private static final String BIG = "x".repeat(100_000);

    private HttpServer ide;
    private HttpServer service;
    private final LinkedBlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
    private Api api;

    @BeforeEach
    void start() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ide = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ide.createContext("/events", exchange -> {
            JsonNode event = json.readTree(exchange.getRequestBody().readAllBytes());
            if (event.path("kind").asText().equals("http_out")) events.add(event);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = (path.equals("/big") ? BIG : path.equals("/small") ? "small" : "nope").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(path.equals("/missing") ? 404 : 200, 0); // chunked: no length known up front
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        service.start();
        System.setProperty("tendril.recorder.port", Integer.toString(ide.getAddress().getPort()));
        api = Feign.builder().addCapability(new FeignRecording())
                .options(new Request.Options(1, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true))
                .target(Api.class, "http://127.0.0.1:" + service.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        System.clearProperty("tendril.recorder.port");
        ide.stop(0);
        service.stop(0);
    }

    @Test
    void theCallerGetsTheWholeBodyAndTheRecordingItsStart() throws Exception {
        assertEquals(BIG, api.big());
        JsonNode big = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(big);
        assertEquals(200, big.path("status").asInt());
        assertEquals(Config.MAX_BODY, big.path("responseBody").asText().length());
        assertTrue(big.path("responseBodyTruncated").asBoolean());
        assertEquals("Api#big()", big.path("client").asText());

        assertEquals("small", api.small());
        JsonNode small = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(small);
        assertEquals("small", small.path("responseBody").asText());
        assertFalse(small.has("responseBodyTruncated"));
    }

    @Test
    void aResponseTheCallerReadsItselfIsRecordedWhenItIsClosed() throws Exception {
        try (Response response = api.raw(); InputStream in = response.body().asInputStream()) {
            byte[] first = in.readNBytes(10);
            assertEquals("xxxxxxxxxx", new String(first, StandardCharsets.UTF_8));
            assertNull(events.poll(300, TimeUnit.MILLISECONDS), "nothing is sent while the caller still reads");
        }
        JsonNode event = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(event);
        assertEquals("xxxxxxxxxx", event.path("responseBody").asText(), "the part the caller read");
    }

    @Test
    void anErrorResponseIsRecorded() throws Exception {
        assertThrows(feign.FeignException.NotFound.class, () -> api.missing());
        JsonNode event = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(event);
        assertEquals(404, event.path("status").asInt());
        assertEquals("nope", event.path("responseBody").asText());
    }
}
