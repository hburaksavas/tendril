package dev.tendril.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Two applications with the real agent, one stopped and started again: the IDE keeps hearing from both. */
class TwoAppsRestartTest {

    /** app instance -> its last hello */
    private final Map<String, JsonNode> hellos = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aRestartedApplicationAnnouncesItselfAgain() throws Exception {
        Path jar = Path.of(System.getProperty("tendril.recorder.jar"));
        assertTrue(Files.exists(jar), jar.toString());
        HttpServer ide = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ide.createContext("/events", exchange -> {
            JsonNode event = json.readTree(exchange.getRequestBody().readAllBytes());
            if (event.path("kind").asText().equals("hello")) hellos.put(event.path("app").asText(), event);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        int port = ide.getAddress().getPort();
        List<Process> all = new ArrayList<>();
        try {
            Process a = start(jar, port, "app-a", all);
            Process b = start(jar, port, "app-b", all);
            JsonNode helloA = awaitHello("app-a", null);
            JsonNode helloB = awaitHello("app-b", null);
            assertSql(helloA);
            assertSql(helloB);

            a.destroyForcibly().waitFor();
            Process a2 = start(jar, port, "app-a", all);
            JsonNode helloA2 = awaitHello("app-a", helloA.path("app").asText());
            assertNotEquals(helloA.path("app").asText(), helloA2.path("app").asText());
            assertSql(helloA2);
            assertSql(helloB);
            assertTrue(a2.isAlive() && b.isAlive());
        } finally {
            all.forEach(Process::destroyForcibly);
            ide.stop(0);
        }
    }

    private Process start(Path jar, int port, String name, List<Process> all) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        File log = File.createTempFile(name, ".log");
        Process p = new ProcessBuilder(javaBin,
                "-javaagent:" + jar.toString().replace('\\', '/') + "=port=" + port + ",token=t,project=p",
                // the recorder's own classes come from the agent jar alone, as in a real application
                "-cp", String.join(File.pathSeparator, java.util.Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                        .filter(e -> !e.replace('\\', '/').matches(".*/recorder/build/(classes/java|resources)/main.*")).toList()),
                App.class.getName(), "--spring.application.name=" + name, "--server.port=0")
                .redirectErrorStream(true).redirectOutput(log).start();
        all.add(p);
        System.out.println(name + " log: " + log);
        return p;
    }

    private JsonNode awaitHello(String name, String notInstance) throws Exception {
        long until = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < until) {
            for (JsonNode h : hellos.values()) {
                if (h.path("name").asText().equals(name) && !h.path("app").asText().equals(notInstance)
                        && h.path("httpPort").asInt() > 0) {
                    return h;
                }
            }
            Thread.sleep(200);
        }
        fail("no hello from " + name + " (heard " + hellos.values() + ")");
        return null;
    }

    private void assertSql(JsonNode hello) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + hello.path("control").asInt() + "/sql"))
                .header("X-Tendril-Token", "t").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("sql=select+1&write=false&maxRows=10")).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), hello.path("name").asText() + ": " + response.body());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    public static class App {
        public static void main(String[] args) {
            SpringApplication.run(App.class, args);
        }
    }
}
