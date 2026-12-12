package dev.tendril.recorder;

import feign.Client;
import feign.Request;
import feign.Response;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards what the recorder costs the application's threads, by the bytes they allocate (stable, unlike timings):
 * nothing to speak of while the IDE is away, and a small constant per SQL statement while recording.
 */
class RecorderFootprintTest {

    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    @BeforeEach
    void ideAway() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort(); // nobody listens there once closed
        }
        System.setProperty("tendril.recorder.port", Integer.toString(port));
        Sender.send("{\"kind\":\"hello\"}");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Sender.active() && System.nanoTime() < deadline) Thread.sleep(20);
        assertFalse(Sender.active());
    }

    @AfterEach
    void clear() {
        System.clearProperty("tendril.recorder.port");
    }

    @Test
    void whileTheIdeIsAwayTheHttpFilterAllocatesNothing() throws Exception {
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(TestApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off")) {
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest ping = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/ping")).build();
            for (int i = 0; i < 3000; i++) client.send(ping, HttpResponse.BodyHandlers.discarding()); // warm up
            for (AtomicLong total : Measure.ALL) total.set(0);
            int n = 3000;
            for (int i = 0; i < n; i++) assertEquals("pong", client.send(ping, HttpResponse.BodyHandlers.ofString()).body());
            assertFalse(Sender.active(), "the IDE must still be away for this to measure the pass-through");
            // the same two measures around a filter that does nothing: what one step of the chain and a measure cost
            long around = (Measure.BEFORE.get() - Measure.AFTER.get()) / n;
            long control = (Measure.CONTROL_BEFORE.get() - Measure.CONTROL_AFTER.get()) / n;
            long perRequest = around - control;
            assertTrue(perRequest < 16, "the recorder's filter allocated " + perRequest + " bytes per request");
        }
    }

    @Test
    void whileTheIdeIsAwayAFeignCallAllocatesNothingMore() throws Exception {
        Request request = Request.create(Request.HttpMethod.GET, "http://orders/v1/orders/1", Map.of(), null,
                StandardCharsets.UTF_8, null);
        Response answer = Response.builder().status(200).request(request).headers(Map.<String, Collection<String>>of())
                .body("{}", StandardCharsets.UTF_8).build();
        Client service = (r, options) -> answer;
        Client recorded = new FeignRecording().enrich(service);
        Request.Options options = new Request.Options();
        int n = 50_000;
        for (int i = 0; i < n; i++) {
            service.execute(request, options);
            recorded.execute(request, options);
        }
        long direct = allocated(() -> service.execute(request, options), n);
        long through = allocated(() -> recorded.execute(request, options), n);
        assertTrue(through - direct < 16, "the recording client allocated " + (through - direct) + " bytes more per call");
    }

    @Test
    void whileRecordingASqlStatementCostsOnlyItsWrapper() throws Exception {
        try (Connection raw = DriverManager.getConnection("jdbc:h2:mem:footprint")) {
            raw.createStatement().execute("create table t(id int primary key, a int)");
            raw.createStatement().execute("insert into t values (1, 1)");
            SqlRecording.begin();
            try {
                Connection wrapped = SqlRecording.wrap(raw);
                int n = 20_000;
                allocated(() -> statement(raw), n);
                allocated(() -> statement(wrapped), n);
                long direct = allocated(() -> statement(raw), n);
                long through = allocated(() -> statement(wrapped), n);
                // the wrapper object and the connection proxy's call to prepareStatement
                assertTrue(through - direct < 128, "SQL recording allocated " + (through - direct) + " bytes more per statement");
            } finally {
                SqlRecording.end();
            }
        }
    }

    private static void statement(Connection c) throws Exception {
        try (var ps = c.prepareStatement("select a from t where id = ? and a >= ?")) {
            ps.setInt(1, 1);
            ps.setInt(2, 0);
            try (var rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    interface Call {
        void run() throws Exception;
    }

    /** Bytes this thread allocates per run of [call], over [n] runs. */
    private static long allocated(Call call, int n) throws Exception {
        long before = THREADS.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < n; i++) call.run();
        return (THREADS.getCurrentThreadAllocatedBytes() - before) / n;
    }

    /** Bytes allocated by the request thread inside the rest of the chain: from right before the recorder's filter, and right after it. */
    static final class Measure implements Filter {
        static final AtomicLong BEFORE = new AtomicLong();
        static final AtomicLong AFTER = new AtomicLong();
        static final AtomicLong CONTROL_BEFORE = new AtomicLong();
        static final AtomicLong CONTROL_AFTER = new AtomicLong();
        static final AtomicLong[] ALL = {BEFORE, AFTER, CONTROL_BEFORE, CONTROL_AFTER};
        private final AtomicLong total;

        Measure(AtomicLong total) {
            this.total = total;
        }

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response,
                             jakarta.servlet.FilterChain chain) throws java.io.IOException, jakarta.servlet.ServletException {
            long before = THREADS.getCurrentThreadAllocatedBytes();
            chain.doFilter(request, response);
            total.addAndGet(THREADS.getCurrentThreadAllocatedBytes() - before);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Ping.class)
    static class TestApplication {
        @Bean
        FilterRegistrationBean<Measure> measureBefore() {
            var registration = new FilterRegistrationBean<>(new Measure(Measure.BEFORE));
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5); // right before the recorder's (HIGHEST_PRECEDENCE + 10)
            return registration;
        }

        @Bean
        FilterRegistrationBean<Measure> measureAfter() {
            var registration = new FilterRegistrationBean<>(new Measure(Measure.AFTER));
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 11); // right after it
            return registration;
        }

        @Bean
        FilterRegistrationBean<Measure> measureBeforeControl() {
            var registration = new FilterRegistrationBean<>(new Measure(Measure.CONTROL_BEFORE));
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 12);
            return registration;
        }

        @Bean
        FilterRegistrationBean<Filter> control() {
            var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> chain.doFilter(request, response));
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 13);
            return registration;
        }

        @Bean
        FilterRegistrationBean<Measure> measureAfterControl() {
            var registration = new FilterRegistrationBean<>(new Measure(Measure.CONTROL_AFTER));
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 14);
            return registration;
        }
    }

    @RestController
    static class Ping {
        @GetMapping("/ping")
        String ping() {
            return "pong";
        }
    }
}
