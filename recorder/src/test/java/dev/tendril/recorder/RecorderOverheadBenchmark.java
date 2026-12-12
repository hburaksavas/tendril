package dev.tendril.recorder;

import com.sun.net.httpserver.HttpServer;
import feign.Feign;
import feign.Param;
import feign.Request;
import feign.RequestLine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What the recorder costs the application: a Feign client with the recorder calls a backend with the recorder
 * (JDBC in a transaction, request bodies up to 24 KB, an async endpoint), without the recorder, with it while the IDE
 * is away, and with it while the IDE receives. Run with TENDRIL_BENCH=1 and TENDRIL_BENCH_SCENARIO=off, away or
 * receiving, one scenario per JVM; each run appends a line to build/recorder-benchmark.txt.
 */
class RecorderOverheadBenchmark {

    private static final int THREADS = 8;
    private static final int CALLS = 6000;

    interface Api {
        @RequestLine("GET /orders/{id}")
        String get(@Param("id") int id);

        @RequestLine("POST /orders")
        String post(String body);

        @RequestLine("GET /future/{id}")
        String future(@Param("id") int id);
    }

    @Test
    void overhead() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("TENDRIL_BENCH")), "set TENDRIL_BENCH=1 to run");
        HttpServer ide = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger received = new AtomicInteger();
        ide.createContext("/events", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        String idePort = Integer.toString(ide.getAddress().getPort());
        String scenario = System.getenv().getOrDefault("TENDRIL_BENCH_SCENARIO", "off");
        String line;
        try {
            line = switch (scenario) {
                case "off" -> measure("off", null, null);
                case "away" -> measure("on, IDE away", "1", null);
                default -> measure("on, IDE receiving", idePort, received);
            };
        } finally {
            ide.stop(0);
        }
        System.out.println(line);
        Path out = Path.of("build", "recorder-benchmark.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, line + System.lineSeparator(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    private static String measure(String label, String port, AtomicInteger received) throws Exception {
        if (port == null) System.clearProperty("tendril.recorder.port");
        else System.setProperty("tendril.recorder.port", port);
        try (var context = (ServletWebServerApplicationContext) SpringApplication.run(Backend.class,
                "--server.port=0", "--server.address=127.0.0.1", "--logging.level.root=warn",
                "--spring.datasource.url=jdbc:h2:mem:bench" + System.nanoTime())) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            jdbc.execute("create table orders(id int primary key, n int)");
            for (int i = 0; i < 50; i++) jdbc.update("insert into orders values (?, 0)", i);
            Api api = Feign.builder().addCapability(new FeignRecording())
                    .options(new Request.Options(1, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
                    .target(Api.class, "http://127.0.0.1:" + context.getWebServer().getPort());
            Thread.sleep(500); // let the hello reach the IDE
            run(api, CALLS); // warm up
            if (received != null) received.set(0);
            long[] nanos = new long[CALLS];
            AtomicInteger next = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            List<Future<?>> futures = new ArrayList<>();
            var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            System.gc();
            long cpu0 = os.getProcessCpuTime();
            long alloc0 = allocated(threads);
            long started = System.nanoTime();
            for (int t = 0; t < THREADS; t++) {
                futures.add(pool.submit(() -> {
                    for (int n; (n = next.getAndIncrement()) < CALLS; ) {
                        long s = System.nanoTime();
                        call(api, n);
                        nanos[n] = System.nanoTime() - s;
                    }
                }));
            }
            for (Future<?> f : futures) f.get();
            long wall = System.nanoTime() - started;
            Thread.sleep(300); // let the sender finish what it queued: its work is the application's CPU too
            double cpuPerCall = (os.getProcessCpuTime() - cpu0) / 1e3 / CALLS;
            double kbPerCall = (allocated(threads) - alloc0) / 1024.0 / CALLS;
            pool.shutdown();
            Arrays.sort(nanos);
            double mean = Arrays.stream(nanos).average().orElse(0) / 1e6;
            return String.format(java.util.Locale.ROOT, "%-18s cpu %6.0f us/call   alloc %6.1f KB/call   %5.0f calls/s   mean %5.2f ms   p50 %5.2f   p99 %6.2f   max %6.2f ms%s", label,
                    cpuPerCall, kbPerCall, CALLS / (wall / 1e9), mean, nanos[CALLS / 2] / 1e6, nanos[CALLS * 99 / 100] / 1e6, nanos[CALLS - 1] / 1e6,
                    received == null ? "" : "   events " + received.get());
        } finally {
            System.clearProperty("tendril.recorder.port");
        }
    }

    /** Bytes allocated so far by every live thread. */
    private static long allocated(com.sun.management.ThreadMXBean threads) {
        long sum = 0;
        for (long b : threads.getThreadAllocatedBytes(threads.getAllThreadIds())) sum += Math.max(b, 0);
        return sum;
    }

    private static void run(Api api, int calls) {
        for (int n = 0; n < calls; n++) call(api, n);
    }

    private static final String PAD = "y".repeat(24_000);

    private static void call(Api api, int n) {
        String result = switch (n % 3) {
            case 0 -> api.get(n % 50);
            case 1 -> api.post("{\"id\":" + (n % 50) + ",\"password\":\"x\",\"pad\":\"" + PAD.substring(0, n % 7 * 4000) + "\"}");
            default -> api.future(n % 50);
        };
        if (result == null || result.isEmpty()) throw new IllegalStateException("empty answer");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({Controller.class, Orders.class})
    static class Backend {
    }

    static class Orders {
        private final JdbcTemplate jdbc;

        Orders(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional(readOnly = true)
        public String touch(int id) {
            jdbc.queryForObject("select count(*) from orders where id <= ?", Integer.class, id);
            return "order " + jdbc.queryForObject("select n from orders where id = ?", Integer.class, id);
        }
    }

    @RestController
    static class Controller {
        private final Orders orders;
        private final JdbcTemplate jdbc;

        Controller(Orders orders, JdbcTemplate jdbc) {
            this.orders = orders;
            this.jdbc = jdbc;
        }

        @GetMapping("/orders/{id}")
        String get(@PathVariable("id") int id) {
            return orders.touch(id);
        }

        @PostMapping("/orders")
        String post(@RequestBody String body) {
            return "saved " + body.length() + " " + jdbc.queryForObject("select count(*) from orders", Integer.class);
        }

        @GetMapping("/future/{id}")
        CompletableFuture<String> future(@PathVariable("id") int id) {
            return CompletableFuture.supplyAsync(() -> orders.touch(id));
        }
    }
}
