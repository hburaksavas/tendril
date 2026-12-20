package dev.tendril.recorder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Posts events to the IDE on a background thread. It never blocks the application: when the queue is full, holds too
 * many bytes, or the IDE is not listening, events are dropped. The recorders ask {@link #active()} first and skip all
 * of their work while it is false, and they hand over what they captured as a {@link Supplier}: the JSON is written
 * here, on this thread, not on the application's.
 */
final class Sender {

    /** Events waiting at most; a burst beyond this is dropped. */
    static final int MAX_EVENTS = 500;
    /** Bytes of captured bodies waiting at most, so that a slow IDE cannot make the application hold much memory. */
    static final long MAX_BYTES = 8L * 1024 * 1024;

    private record Event(Supplier<String> json, long bytes) {
    }

    private static final BlockingQueue<Event> QUEUE = new ArrayBlockingQueue<>(MAX_EVENTS);
    private static final AtomicLong QUEUED_BYTES = new AtomicLong();
    /** Kept apart from the queue: asking the queue its size takes its lock, which the sender thread also takes. */
    private static final java.util.concurrent.atomic.AtomicInteger QUEUED_EVENTS = new java.util.concurrent.atomic.AtomicInteger();
    private static final AtomicLong LOST = new AtomicLong();

    static Json stats(Json json) {
        return json.num("queued", QUEUE.size()).num("lost", LOST.get());
    }

    private static volatile boolean started;
    /** Whether the IDE took the last event. Optimistic at start: the first failure closes the gate. */
    private static volatile boolean connected = true;
    /** The port the last failure was on: another port is worth trying at once. */
    private static volatile String failedPort = "";

    private Sender() {
    }

    /**
     * Whether recording is worth its cost now: the recorder is on, the IDE took the last event and there is room for
     * another. While false the recorders pass requests, calls and messages straight through.
     */
    static boolean active() {
        return !paused && connected() && QUEUED_EVENTS.get() < MAX_EVENTS && QUEUED_BYTES.get() < MAX_BYTES;
    }

    /** Recording switched off from the IDE: the recorders pass everything through, as while the IDE is away. */
    private static volatile boolean paused;

    /** Whether the IDE switched recording off; mocks still answer. */
    static boolean paused() {
        return paused;
    }

    static void pause(boolean value) {
        paused = value;
    }

    /** Whether the IDE took the last event, or the port changed since it did not. */
    static boolean connected() {
        String port = Config.port();
        return !port.isEmpty() && (connected || !port.equals(failedPort));
    }

    /** Sends JSON that is already written (an announcement); sent even while the IDE is away, to find it again. */
    static void send(String json) {
        enqueue(() -> json, json.length());
    }

    /** Sends the event [json] writes, on the sender thread; [bytes] is about what the event holds in memory. */
    static void send(Supplier<String> json, long bytes) {
        enqueue(json, bytes);
    }

    private static void enqueue(Supplier<String> json, long bytes) {
        if (!Config.enabled()) {
            return;
        }
        if (!started) {
            start();
        }
        if (QUEUED_BYTES.addAndGet(bytes) > MAX_BYTES || !QUEUE.offer(new Event(json, bytes))) {
            QUEUED_BYTES.addAndGet(-bytes);
            LOST.incrementAndGet();
            return;
        }
        QUEUED_EVENTS.incrementAndGet();
    }

    private static synchronized void start() {
        if (started) {
            return;
        }
        Thread thread = new Thread(Sender::loop, "tendril-recorder-sender");
        thread.setDaemon(true);
        thread.start();
        started = true;
    }

    private static void loop() {
        while (true) {
            try {
                Event event = QUEUE.take();
                QUEUED_BYTES.addAndGet(-event.bytes());
                QUEUED_EVENTS.decrementAndGet();
                String json;
                try {
                    json = event.json().get();
                } catch (RuntimeException e) {
                    LOST.incrementAndGet();
                    continue; // an event that cannot be written is dropped, never the application's problem
                }
                String port = Config.port();
                boolean taken = post(json);
                failedPort = taken ? "" : port;
                connected = taken;
                if (!taken) {
                    drop(); // the IDE is not there: do not pile up
                    Thread.sleep(2000);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
                // never let the sender die
            }
        }
    }

    private static void drop() {
        List<Event> dropped = new ArrayList<>();
        QUEUE.drainTo(dropped);
        LOST.addAndGet(1L + dropped.size());
        long bytes = 0;
        for (Event e : dropped) {
            bytes += e.bytes();
        }
        QUEUED_BYTES.addAndGet(-bytes);
        QUEUED_EVENTS.addAndGet(-dropped.size());
    }

    /** The connection to the IDE, kept open between events; only the sender thread touches it. */
    private static java.net.Socket socket;
    private static java.io.BufferedInputStream answers;
    private static String socketPort = "";

    /**
     * Posts one event; true when the IDE took it. A small HTTP/1.1 client with Nagle off (with it on, a request
     * written in two parts waits for the IDE's delayed ACK, and the sender falls behind), and the connection kept for
     * the next event.
     */
    private static volatile boolean warned;

    private static boolean post(String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String port = Config.port();
        byte[] head = ("POST /events HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                + "X-Tendril-Token: " + Config.token() + "\r\nContent-Length: " + body.length + "\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean reused = socket != null && port.equals(socketPort);
            try {
                if (!reused) {
                    close();
                    socket = new java.net.Socket();
                    socket.setTcpNoDelay(true);
                    socket.connect(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), Integer.parseInt(port)), 500);
                    socket.setSoTimeout(2000);
                    answers = new java.io.BufferedInputStream(socket.getInputStream(), 512);
                    socketPort = port;
                }
                OutputStream out = socket.getOutputStream();
                out.write(head); // two writes, no copy: with Nagle off neither waits for the other's ACK
                out.write(body);
                out.flush();
                int status = readAnswer();
                // 403: another IDE (or token) holds the port; 404: something else listens there
                if (status == 403 && !warned) {
                    // another IDE on this port, or the token changed since the application started: say so once
                    warned = true;
                    System.err.println("[tendril] the IDE on port " + Config.port()
                            + " refused the recordings: start the application again from the IDE");
                }
                return status < 500 && status != 403 && status != 404;
            } catch (Exception e) {
                close();
                if (!reused) {
                    return false; // a fresh connection failed: the IDE is not there
                }
                // a kept connection the IDE had closed: try once more on a new one
            }
        }
        return false;
    }

    /** Reads the status line and headers, skips the body; closes the connection when it cannot be reused. */
    private static int readAnswer() throws IOException {
        String status = line();
        if (status == null || !status.startsWith("HTTP/1.") || status.length() < 12) {
            throw new IOException("not an HTTP answer");
        }
        int code = Integer.parseInt(status.substring(9, 12));
        long length = 0;
        boolean keep = status.startsWith("HTTP/1.1");
        for (String header; (header = line()) != null && !header.isEmpty(); ) {
            int colon = header.indexOf(':');
            if (colon < 0) continue;
            String name = header.substring(0, colon).trim();
            String value = header.substring(colon + 1).trim();
            if (name.equalsIgnoreCase("Content-Length")) {
                length = Long.parseLong(value);
            } else if (name.equalsIgnoreCase("Transfer-Encoding")) {
                keep = false; // not worth parsing: read nothing more and reconnect next time
            } else if (name.equalsIgnoreCase("Connection")) {
                keep = !value.equalsIgnoreCase("close") && (keep || value.equalsIgnoreCase("keep-alive"));
            }
        }
        if (keep) {
            while (length > 0) {
                long skipped = answers.skip(length);
                if (skipped <= 0) {
                    if (answers.read() < 0) break;
                    skipped = 1;
                }
                length -= skipped;
            }
        } else {
            close();
        }
        return code;
    }

    private static String line() throws IOException {
        StringBuilder sb = new StringBuilder(64);
        for (int c; (c = answers.read()) >= 0; ) {
            if (c == '\n') {
                int end = sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r' ? sb.length() - 1 : sb.length();
                return sb.substring(0, end);
            }
            if (sb.length() > 8192) throw new IOException("header line too long");
            sb.append((char) c);
        }
        if (sb.length() == 0) return null;
        throw new IOException("connection closed in the middle of the answer");
    }

    private static void close() {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
        socket = null;
        answers = null;
        socketPort = "";
    }
}
