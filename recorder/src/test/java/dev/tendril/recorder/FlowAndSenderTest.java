package dev.tendril.recorder;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FlowAndSenderTest {

    @Test
    void flowIsBoundToTheThread() throws Exception {
        assertEquals(0, Flow.current());
        long id = Flow.begin();
        assertTrue(id > 0);
        assertEquals(id, Flow.current());

        long[] other = new long[1];
        Thread t = new Thread(() -> other[0] = Flow.current());
        t.start();
        t.join();
        assertEquals(0, other[0], "another thread must not see this flow");

        Flow.end();
        assertEquals(0, Flow.current());
    }

    @Test
    void sendsEventsToTheIdeWithTheToken() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/events", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-Tendril-Token");
            received.add(token + "|" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            System.setProperty("tendril.recorder.port", String.valueOf(server.getAddress().getPort()));
            System.setProperty("tendril.recorder.token", "secret");
            Sender.send("{\"kind\":\"hello\"}");
            assertEquals("secret|{\"kind\":\"hello\"}", received.poll(5, TimeUnit.SECONDS));
        } finally {
            server.stop(0);
            System.clearProperty("tendril.recorder.port");
            System.clearProperty("tendril.recorder.token");
        }
    }

    @Test
    void recordsNothingWhileTheIdeIsAwayAndStartsAgainWhenItAnswers() throws Exception {
        int port;
        try (var probe = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort(); // a port nobody listens on once this is closed
        }
        System.setProperty("tendril.recorder.port", String.valueOf(port));
        HttpServer ide = null;
        try {
            assertTrue(Sender.active(), "optimistic until an event fails");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Sender.active() && System.nanoTime() < deadline) {
                // announced again, as the application does: one sent while an earlier event fails is dropped with it
                Sender.send("{\"kind\":\"hello\"}");
                Thread.sleep(100);
            }
            assertFalse(Sender.active(), "the IDE is away: the recorders pass everything through");

            BlockingQueue<String> hellos = new LinkedBlockingQueue<>();
            BlockingQueue<String> received = new LinkedBlockingQueue<>();
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5); ide == null; ) {
                try {
                    ide = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
                } catch (java.net.BindException e) {
                    if (System.nanoTime() > until) throw e;
                    Thread.sleep(100); // Windows can take a moment to free the port
                }
            }
            ide.createContext("/events", exchange -> {
                String event = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                (event.contains("hello") ? hellos : received).add(event);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            ide.start();
            Sender.send("{\"kind\":\"hello\"}"); // the announcement goes out even while the IDE is away
            assertNotNull(hellos.poll(10, TimeUnit.SECONDS));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Sender.active() && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(Sender.active(), "the IDE answered: recording starts again");

            for (int i = 0; i < 3; i++) Sender.send(() -> "{\"kind\":\"later\"}", 10); // written on the sender thread
            for (int i = 0; i < 3; i++) assertEquals("{\"kind\":\"later\"}", received.poll(5, TimeUnit.SECONDS));
        } finally {
            if (ide != null) ide.stop(0);
            System.clearProperty("tendril.recorder.port");
        }
    }

    @Test
    void doesNothingWhenNoPortIsConfigured() {
        System.clearProperty("tendril.recorder.port");
        assertFalse(Config.enabled());
        assertDoesNotThrow(() -> Sender.send("{}"));
    }
}
