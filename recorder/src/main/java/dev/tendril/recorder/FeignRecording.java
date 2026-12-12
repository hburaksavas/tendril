package dev.tendril.recorder;

import feign.Capability;
import feign.Client;
import feign.Request;
import feign.Response;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records the calls of every Feign client, and answers those the IDE mocked ({@link Mocks}) without making them.
 * Feign hands the final client (after load balancing) to
 * {@link Capability#enrich(Client)}, so wrapping it there does not disturb Spring Cloud's own client handling.
 */
public final class FeignRecording implements Capability {

    @Override
    public Client enrich(Client client) {
        return new RecordingClient(client);
    }

    static final class RecordingClient implements Client {
        private final Client delegate;

        RecordingClient(Client delegate) {
            this.delegate = delegate;
        }

        /**
         * The response goes back to the caller as it came: its body is not read here but copied while the caller reads
         * it (the first bytes an event keeps), and the event is sent once the body is read to its end or closed.
         */
        @Override
        public Response execute(Request request, Request.Options options) throws IOException {
            if (!Sender.active()) {
                // nobody to record for: only mocks
                Mocks.Rule mock = mockFor(request);
                return mock != null ? answer(mock, request) : delegate.execute(request, options);
            }
            long startedAt = System.currentTimeMillis();
            long started = System.nanoTime();
            long flow = Flow.current();
            Mocks.Rule mock = mockFor(request);
            Response response;
            try {
                response = mock != null ? answer(mock, request) : delegate.execute(request, options);
            } catch (IOException | RuntimeException e) {
                recordQuietly(new Call(request, null, e.getClass().getSimpleName() + ": " + e.getMessage(), flow, startedAt, started, mock), null);
                throw e;
            }
            Call call = new Call(request, response, null, flow, startedAt, started, mock);
            if (response.body() == null) {
                recordQuietly(call, null);
                return response;
            }
            try {
                return response.toBuilder().body(new CopyingBody(response.body(), call)).build();
            } catch (RuntimeException e) {
                recordQuietly(call, null);
                return response; // recording must never affect the application
            }
        }

        /** What an event of one call needs, taken when the call returned. */
        private record Call(Request request, Response response, String error, long flow, long startedAt, long started,
                            Mocks.Rule mock) {
        }

        private static void recordQuietly(Call call, byte[] body) {
            try {
                record(call, body);
            } catch (RuntimeException ignored) {
                // recording must never affect the application
            }
        }

        private static Mocks.Rule mockFor(Request request) {
            if (Mocks.rules().isEmpty()) {
                return null; // the usual case, without reading the request's headers and body for the match
            }
            try {
                return Mocks.feign(configKey(request), request.httpMethod().name(), request.url(), request.headers(), request.body());
            } catch (RuntimeException e) {
                return null; // a broken rule must not break the call
            }
        }

        private static String configKey(Request request) {
            try {
                return request.requestTemplate() != null && request.requestTemplate().methodMetadata() != null
                        ? request.requestTemplate().methodMetadata().configKey() : null;
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** The mocked response, after its delay; a fault is thrown as the real client would. */
        static Response answer(Mocks.Rule mock, Request request) throws IOException {
            Mocks.delay(mock);
            if ("timeout".equals(mock.fault)) {
                throw new SocketTimeoutException("Read timed out (mocked by Tendril)");
            }
            if ("refused".equals(mock.fault)) {
                throw new ConnectException("Connection refused (mocked by Tendril)");
            }
            Map<String, Collection<String>> headers = new LinkedHashMap<>();
            for (String[] h : mock.responseHeaders) {
                headers.computeIfAbsent(h[0], k -> new ArrayList<>()).add(h[1]);
            }
            return Response.builder()
                    .status(mock.status)
                    .reason(Mocks.reason(mock.status))
                    .request(request)
                    .headers(headers)
                    .body(mock.body)
                    .build();
        }

        /** Leaves writing the JSON to the sender thread; [body] is the start of the response body, null for none. */
        private static void record(Call call, byte[] body) {
            Request request = call.request();
            Response response = call.response();
            long millis = (System.nanoTime() - call.started()) / 1_000_000;
            byte[] requestBody = cut(request.body());
            String method = request.httpMethod().name();
            String url = request.url();
            Map<String, Collection<String>> requestHeaders = request.headers();
            String configKey = configKey(request);
            Integer status = response == null ? null : response.status();
            Map<String, Collection<String>> responseHeaders = response == null ? null : response.headers();
            String error = call.error();
            Mocks.Rule mock = call.mock();
            long bytes = 1024 + (requestBody == null ? 0 : requestBody.length) + (body == null ? 0 : body.length);
            Sender.send(() -> {
                Json event = Json.object(bytes)
                        .str("kind", "http_out")
                        .str("project", Config.project()).str("app", Config.instance())
                        .num("time", call.startedAt())
                        .num("durationMs", millis)
                        .num("flow", call.flow())
                        .str("method", method)
                        .str("url", url)
                        .headers("headers", pairs(requestHeaders))
                        .body("body", requestBody, first(requestHeaders, "Content-Type"))
                        .str("client", configKey);
                if (status != null) {
                    event.num("status", status)
                            .headers("responseHeaders", pairs(responseHeaders))
                            .body("responseBody", body, first(responseHeaders, "Content-Type"));
                }
                if (error != null) {
                    event.str("error", error);
                }
                if (mock != null) {
                    event.str("mock", mock.label.isEmpty() ? mock.id : mock.label);
                }
                return event.build();
            }, bytes);
        }

        /** At most one byte more than an event keeps, so that it can still say the body was cut. */
        private static byte[] cut(byte[] body) {
            return body == null || body.length <= Config.MAX_BODY + 1 ? body : java.util.Arrays.copyOf(body, Config.MAX_BODY + 1);
        }

        /** A response body that keeps a copy of its first bytes as the caller reads it, and records the call once. */
        static final class CopyingBody implements Response.Body {
            private final Response.Body delegate;
            private final Call call;
            private final java.util.concurrent.atomic.AtomicBoolean recorded = new java.util.concurrent.atomic.AtomicBoolean();
            private final java.io.ByteArrayOutputStream copy = new java.io.ByteArrayOutputStream(256);
            private boolean copying;

            CopyingBody(Response.Body delegate, Call call) {
                this.delegate = delegate;
                this.call = call;
            }

            @Override
            public Integer length() {
                return delegate.length();
            }

            @Override
            public boolean isRepeatable() {
                return delegate.isRepeatable();
            }

            @Override
            public InputStream asInputStream() throws IOException {
                InputStream in = delegate.asInputStream();
                synchronized (this) {
                    if (copying || recorded.get()) {
                        return in; // a second read of a repeatable body: the first one is copied
                    }
                    copying = true;
                }
                return new java.io.FilterInputStream(in) {
                    @Override
                    public int read() throws IOException {
                        int b = super.read();
                        if (b < 0) finish();
                        else keep(new byte[]{(byte) b}, 0, 1);
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n < 0) finish();
                        else keep(b, off, n);
                        return n;
                    }

                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            finish();
                        }
                    }
                };
            }

            @Override
            public Reader asReader(Charset charset) throws IOException {
                return new java.io.InputStreamReader(asInputStream(), charset);
            }

            @Override
            public void close() throws IOException {
                try {
                    delegate.close();
                } finally {
                    finish();
                }
            }

            private void keep(byte[] b, int off, int len) {
                int room = Config.MAX_BODY + 1 - copy.size();
                if (room > 0) copy.write(b, off, Math.min(len, room));
            }

            private void finish() {
                if (recorded.compareAndSet(false, true)) {
                    recordQuietly(call, copy.size() == 0 ? null : copy.toByteArray());
                }
            }
        }

        private static List<String[]> pairs(Map<String, Collection<String>> headers) {
            List<String[]> out = new ArrayList<>();
            if (headers != null) {
                headers.forEach((name, values) -> values.forEach(value -> out.add(new String[]{name, value})));
            }
            return out;
        }

        private static String first(Map<String, Collection<String>> headers, String name) {
            if (headers == null) {
                return null;
            }
            for (Map.Entry<String, Collection<String>> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                    return e.getValue().iterator().next();
                }
            }
            return null;
        }
    }
}
