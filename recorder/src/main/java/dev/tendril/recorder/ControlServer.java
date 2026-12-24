package dev.tendril.recorder;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.context.ApplicationContext;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Lets the IDE act inside the application: it switches recording on and off, republishes a recorded message through the application's own
 * RabbitTemplate / KafkaTemplate, sends new messages written in the IDE, runs a {@code @Scheduled} method now
 * ({@link ScheduledRun}), sets the mocked responses ({@link Mocks}), and queries the
 * application's database ({@link SqlConsole}, {@link JpqlConsole}) and Redis ({@link RedisBrowser}). It listens on the loopback interface only and every call needs the shared token.
 */
final class ControlServer {

    private final HttpServer server;
    private final ApplicationContext context;
    private final ScheduledExecutorService hello = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tendril-recorder-hello");
        t.setDaemon(true);
        return t;
    });

    ControlServer(ApplicationContext context) throws IOException {
        this.context = context;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/replay", this::replay);
        this.server.createContext("/mocks", this::mocks);
        this.server.createContext("/recording", this::recording);
        this.server.createContext("/send", this::send);
        this.server.createContext("/run-scheduled", this::runScheduled);
        this.server.createContext("/sql", exchange -> answer(exchange, "a JDBC DataSource", form -> SqlConsole.run(context, form)));
        this.server.createContext("/schema", exchange -> answer(exchange, "a JDBC DataSource", form -> SqlConsole.schema(context, form)));
        this.server.createContext("/jpql", exchange -> answer(exchange, "JPA", form -> JpqlConsole.run(context, form)));
        this.server.createContext("/redis", exchange -> answer(exchange, "Spring Data Redis", form -> RedisBrowser.handle(context, form)));
        this.server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tendril-recorder-control");
            t.setDaemon(true);
            return t;
        }));
        this.server.start();
        int port = server.getAddress().getPort();
        String name = applicationName(context);
        Config.control(port, name);
        // the IDE may start after the application: keep announcing where to reach us, and which application we are;
        // every 15 seconds while the IDE takes the events, every 3 while it does not (recording waits for it).
        // A failure must not end the announcements (a scheduled task that throws never runs again).
        long[] last = {0};
        hello.scheduleWithFixedDelay(() -> {
            try {
                long now = System.nanoTime();
                if (Sender.connected() && now - last[0] < TimeUnit.SECONDS.toNanos(15) && last[0] != 0) {
                    return;
                }
                last[0] = now;
                Sender.send(Sender.stats(Json.object().str("kind", "hello").source())
                        .num("pid", ProcessHandle.current().pid()).num("httpPort", httpPort(context))
                        .str("messageHooks", MessageHooks.describe(context))
                        .str("mocks", Mocks.version()).bool("recording", !Sender.paused()).build());
            } catch (Throwable ignored) {
                // announce again next time
            }
        }, 0, 3, TimeUnit.SECONDS);
    }

    /** {@code spring.application.name}, else the simple name of the main class, else "application". */
    static String applicationName(ApplicationContext context) {
        try {
            String name = context.getEnvironment().getProperty("spring.application.name");
            if (name != null && !name.isBlank()) {
                return name.strip();
            }
        } catch (RuntimeException ignored) {
            // an environment that cannot resolve the property
        }
        String command = System.getProperty("sun.java.command", "").strip();
        String main = command.isEmpty() ? "" : command.split("\\s+")[0];
        if (main.endsWith(".jar")) {
            main = main.substring(Math.max(main.lastIndexOf('/'), main.lastIndexOf('\\')) + 1);
        } else if (main.contains(".")) {
            main = main.substring(main.lastIndexOf('.') + 1);
        }
        return main.isEmpty() ? "application" : main;
    }

    /** The port the web server listens on, read now (it is known only once the server has started); 0 when none. */
    private static long httpPort(ApplicationContext context) {
        try {
            Integer port = context.getEnvironment().getProperty("local.server.port", Integer.class);
            return port == null ? 0 : port;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    void stop() {
        hello.shutdownNow();
        // events sent after the context closed must not send the IDE to a port nothing answers any more
        Config.forgetControl(server.getAddress().getPort());
        server.stop(0);
    }

    private static boolean authorized(HttpExchange exchange) throws IOException {
        String sent = exchange.getRequestHeaders().getFirst("X-Tendril-Token");
        if (sent == null || !MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8),
                Config.token().getBytes(StandardCharsets.UTF_8))) {
            respond(exchange, 403, "forbidden");
            return false;
        }
        return true;
    }

    /** Replaces every mocked response at once; an empty set turns mocking off. */
    private void mocks(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Mocks.replace(Mocks.forApplication(Mocks.parse(form), handlers(context)), form.get("version"));
            respond(exchange, 200, "ok");
        } catch (Throwable t) {
            respond(exchange, 400, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * {@code Class.method} of every controller method of this application, as recordings name them; null when it has
     * no Spring MVC or the mappings cannot be read.
     */
    static java.util.Set<String> handlers(ApplicationContext context) {
        try {
            Class<?> type = Class.forName("org.springframework.web.servlet.handler.AbstractHandlerMethodMapping", false,
                    context.getClassLoader());
            java.util.Set<String> out = new java.util.HashSet<>();
            for (Object mapping : context.getBeansOfType(type).values()) {
                Object methods = type.getMethod("getHandlerMethods").invoke(mapping);
                for (Object handler : ((Map<?, ?>) methods).values()) {
                    if (handler instanceof org.springframework.web.method.HandlerMethod method) {
                        out.add(method.getBeanType().getSimpleName() + "." + method.getMethod().getName());
                    }
                }
            }
            return out.isEmpty() ? null : out;
        } catch (Throwable e) {
            return null;
        }
    }

    /** Switches recording on ({@code on=true}) or off ({@code on=false}); answers the state it is in now. */
    private void recording(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String on = form.get("on");
            if ("true".equals(on) || "false".equals(on)) {
                Sender.pause(!Boolean.parseBoolean(on));
            } else if (on != null) {
                throw new IllegalArgumentException("on must be true or false");
            }
            respond(exchange, 200, Sender.paused() ? "off" : "on");
        } catch (Throwable t) {
            respond(exchange, 400, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

        /** Sends a new message written in the IDE to a topic or queue; answers with where it went. */
    private void send(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String transport = form.getOrDefault("transport", "");
            String result = switch (transport) {
                case "rabbit" -> RabbitSend.send(context, form);
                case "kafka" -> KafkaSend.send(context, form);
                default -> throw new IllegalArgumentException("unknown transport '" + transport + "'");
            };
            respond(exchange, 200, result);
        } catch (Throwable t) {
            Throwable cause = t instanceof java.util.concurrent.ExecutionException && t.getCause() != null ? t.getCause() : t;
            respond(exchange, 500, cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    interface Handler {
        String handle(Map<String, String> form) throws Exception;
    }

    /**
     * Runs [handler] on the form and answers its JSON; a failure answers 500 with the reason. [library] names what the
     * application lacks when a class of it is missing.
     */
    private static void answer(HttpExchange exchange, String library, Handler handler) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, handler.handle(form));
        } catch (NoClassDefFoundError e) {
            respond(exchange, 500, "The application does not use " + library);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause
                    && (cause instanceof java.lang.reflect.UndeclaredThrowableException || cause.getMessage() == null)) {
                cause = cause.getCause();
            }
            respond(exchange, 500, cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        }
    }

    /** Runs a {@code @Scheduled} method now; answers how it went (500 with the reason when it failed). */
    private void runScheduled(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, ScheduledRun.run(context, form));
        } catch (ScheduledRun.Failed failed) {
            respond(exchange, 500, failed.getMessage());
        } catch (Throwable t) {
            respond(exchange, 500, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void replay(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                return;
            }
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String transport = form.getOrDefault("transport", "");
            switch (transport) {
                case "rabbit" -> RabbitReplay.send(context, form);
                case "kafka" -> KafkaReplay.send(context, form);
                default -> throw new IllegalArgumentException("unknown transport '" + transport + "'");
            }
            respond(exchange, 200, "ok");
        } catch (Throwable t) {
            respond(exchange, 500, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** application/x-www-form-urlencoded into a map. */
    static Map<String, String> parse(String form) {
        Map<String, String> out = new HashMap<>();
        if (form.isEmpty()) {
            return out;
        }
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    static byte[] body(Map<String, String> form) {
        String body = form.getOrDefault("body", "");
        return "base64".equals(form.get("bodyEncoding")) ? Base64.getDecoder().decode(body)
                : body.getBytes(StandardCharsets.UTF_8);
    }
}
