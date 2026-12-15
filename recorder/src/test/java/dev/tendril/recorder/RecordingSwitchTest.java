package dev.tendril.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The IDE switches recording off and on in a running application; mocks answer either way. */
class RecordingSwitchTest {

    @Test
    void recordingIsSwitchedOffAndOnWhileTheApplicationRuns() throws Exception {
        var hellos = new LinkedBlockingQueue<JsonNode>();
        var requests = new LinkedBlockingQueue<JsonNode>();
        ObjectMapper json = new ObjectMapper();
        HttpServer ide = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ide.createContext("/events", exchange -> {
            JsonNode event = json.readTree(exchange.getRequestBody().readAllBytes());
            switch (event.path("kind").asText()) {
                case "hello" -> hellos.add(event);
                case "http_in" -> requests.add(event);
                default -> {
                }
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        System.setProperty("tendril.recorder.port", Integer.toString(ide.getAddress().getPort()));
        System.setProperty("tendril.recorder.token", "switch-token");
        try (var context = SpringApplication.run(TestApplication.class,
                "--server.port=0", "--server.address=127.0.0.1")) {
            // the sender's queue is shared by the tests of this JVM: a hello of an earlier test's application, whose
            // control port is closed by now, may arrive first
            JsonNode hello;
            do {
                hello = hellos.poll(10, TimeUnit.SECONDS);
                assertNotNull(hello, "the application announces itself");
            } while (hello.path("control").asInt() != Config.controlPort());
            assertTrue(hello.path("recording").asBoolean(), "an application starts recording");
            int control = hello.path("control").asInt();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port");

            assertEquals("real", get(client, base + "/thing"));
            assertNotNull(requests.poll(5, TimeUnit.SECONDS), "recorded while on");

            assertEquals("off", switchTo(client, control, "false"));
            assertTrue(Sender.paused());
            assertFalse(Sender.active(), "paused: the recorders pass everything through");
            assertEquals("real", get(client, base + "/thing"));
            assertNull(requests.poll(1, TimeUnit.SECONDS), "nothing is recorded while off");

            // mocks still answer while recording is off
            Mocks.replace(Mocks.parse(Map.of("count", "1", "0.kind", "http", "0.path", "/thing", "0.status", "200",
                    "0.body", "mocked")), "v1");
            assertEquals("mocked", get(client, base + "/thing"));
            assertNull(requests.poll(500, TimeUnit.MILLISECONDS));
            Mocks.replace(List.of(), "");

            assertEquals("on", switchTo(client, control, "true"));
            assertEquals("real", get(client, base + "/thing"));
            JsonNode again = requests.poll(5, TimeUnit.SECONDS);
            assertNotNull(again, "recorded again once on");
            assertTrue(again.path("url").asText().endsWith("/thing"));

            assertEquals("on", switchTo(client, control, null), "without on= it only answers the state");
            assertEquals(400, client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + control + "/recording"))
                    .header("X-Tendril-Token", "switch-token").POST(HttpRequest.BodyPublishers.ofString("on=maybe")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(403, client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + control + "/recording"))
                    .POST(HttpRequest.BodyPublishers.ofString("on=false")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertFalse(Sender.paused(), "a call without the token changes nothing");
        } finally {
            Sender.pause(false);
            Mocks.replace(List.of(), "");
            System.clearProperty("tendril.recorder.port");
            System.clearProperty("tendril.recorder.token");
            ide.stop(0);
        }
    }

    private static String get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static String switchTo(HttpClient client, int control, String on) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + control + "/recording"))
                .header("X-Tendril-Token", "switch-token")
                .POST(HttpRequest.BodyPublishers.ofString(on == null ? "" : "on=" + on)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Thing.class)
    static class TestApplication {
    }

    @RestController
    static class Thing {
        @GetMapping("/thing")
        String thing() {
            return "real";
        }
    }
}
