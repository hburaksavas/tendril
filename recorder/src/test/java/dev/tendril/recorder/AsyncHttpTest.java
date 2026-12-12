package dev.tendril.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Async controllers answer in a second dispatch: the recorder must neither lose their body nor fail to record it. */
class AsyncHttpTest {

    @Test
    void asyncAnswersReachTheClientAndAreRecorded() throws Exception {
        var events = new LinkedBlockingQueue<JsonNode>();
        ObjectMapper json = new ObjectMapper();
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/events", exchange -> {
            JsonNode event = json.readTree(exchange.getRequestBody().readAllBytes());
            if (event.path("kind").asText().equals("http_in")) events.add(event);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        System.setProperty("tendril.recorder.port", Integer.toString(receiver.getAddress().getPort()));
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(TestApplication.class,
                "--server.port=0", "--server.address=127.0.0.1")) {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            String base = "http://127.0.0.1:" + context.getWebServer().getPort();
            Map<String, JsonNode> recorded = new HashMap<>();
            for (String path : new String[]{"/sync", "/future", "/callable", "/stream"}) {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), path);
                assertEquals("answer " + path, response.body(), path);
                JsonNode event = events.poll(5, TimeUnit.SECONDS);
                assertNotNull(event, path);
                recorded.put(path, event);
            }
            for (var e : recorded.entrySet()) {
                assertTrue(e.getValue().path("url").asText().endsWith(e.getKey()), e.getKey());
                assertEquals("answer " + e.getKey(), e.getValue().path("responseBody").asText(), e.getKey());
            }

            // a server-sent event stream asked for without "Accept: text/event-stream"
            HttpResponse<String> sse = client.send(HttpRequest.newBuilder(URI.create(base + "/sse"))
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(sse.body().contains("data:tick"), sse.body());

            // a long stream: the first event must arrive while the stream is still open
            long started = System.nanoTime();
            var lines = client.send(HttpRequest.newBuilder(URI.create(base + "/slow-sse")).build(),
                    HttpResponse.BodyHandlers.ofLines()).body().iterator();
            String firstData = null;
            while (lines.hasNext() && firstData == null) {
                String line = lines.next();
                if (line.startsWith("data:")) firstData = line;
            }
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertEquals("data:first", firstData);
            assertTrue(millis < 2000, "the first event waited for the end of the stream: " + millis + " ms");
        } finally {
            System.clearProperty("tendril.recorder.port");
            receiver.stop(0);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(AsyncController.class)
    static class TestApplication {
    }

    @RestController
    static class AsyncController {
        @GetMapping("/sync")
        String sync() {
            return "answer /sync";
        }

        @GetMapping("/future")
        CompletableFuture<String> future() {
            return CompletableFuture.supplyAsync(() -> "answer /future");
        }

        @GetMapping("/callable")
        Callable<String> callable() {
            return () -> "answer /callable";
        }

        @GetMapping("/stream")
        StreamingResponseBody stream() {
            return out -> out.write("answer /stream".getBytes());
        }

        @GetMapping("/slow-sse")
        SseEmitter slowSse() {
            SseEmitter emitter = new SseEmitter(60_000L);
            CompletableFuture.runAsync(() -> {
                try {
                    emitter.send("first");
                    Thread.sleep(3000);
                    emitter.send("last");
                    emitter.complete();
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }

        @GetMapping("/sse")
        SseEmitter sse() {
            SseEmitter emitter = new SseEmitter(60_000L);
            CompletableFuture.runAsync(() -> {
                try {
                    emitter.send("tick");
                    emitter.complete();
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }
    }
}
