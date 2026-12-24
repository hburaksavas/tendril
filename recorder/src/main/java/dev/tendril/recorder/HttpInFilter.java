package dev.tendril.recorder;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Records every incoming HTTP request with its response, and answers those the IDE mocked ({@link Mocks}) without
 * calling the application. Actuator and event streams are left alone.
 */
final class HttpInFilter implements Filter {

    /**
     * Registered for the REQUEST and ASYNC dispatches only (async requests complete in a second dispatch; wrapping that
     * one too keeps the response intact). A plain filter rather than Spring's OncePerRequestFilter, which writes and
     * removes a request attribute with a freshly built name on every request: this one costs nothing while idle.
     */
    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        if (!(req instanceof HttpServletRequest request) || !(res instanceof HttpServletResponse response)) {
            chain.doFilter(req, res);
            return;
        }
        if (request.getAttribute(STATE) == null && (leftAloneWhileIdle() || leftAlone(request))) {
            chain.doFilter(request, response);
            if (request.isAsyncStarted()) {
                request.setAttribute(STATE, SKIPPED); // its async dispatch is let through too, even if the IDE is back by then
            }
            return;
        }
        filter(request, response, chain);
    }

    /** Idle: nothing to record and nothing mocked; then the request is not even looked at. */
    private static boolean leftAloneWhileIdle() {
        return !Sender.active() && Mocks.rules().isEmpty();
    }

    private static boolean leftAlone(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return request.getRequestURI().contains("/actuator") || (accept != null && accept.contains("text/event-stream"));
    }

    private void filter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Object attribute = request.getAttribute(STATE);
        if (attribute == SKIPPED) {
            chain.doFilter(request, response); // the async dispatch of a request the recorder let through
            return;
        }
        State state = (State) attribute;
        boolean first = state == null;
        if (first && !Sender.active()) {
            // nobody to record for (the IDE is away, or behind): only mocks, and no wrapping, copying or counting
            Mocks.Rule mock = mockFor(request);
            if (mock != null) {
                serve(mock, response);
                return;
            }
            chain.doFilter(request, response);
            if (request.isAsyncStarted()) {
                request.setAttribute(STATE, SKIPPED);
            }
            return;
        }
        RecordingRequest wrappedRequest;
        RecordingResponse wrappedResponse;
        if (first) {
            state = new State(Flow.begin(), SqlRecording.begin(), System.currentTimeMillis(), System.nanoTime(), mockFor(request));
            request.setAttribute(STATE, state);
            wrappedRequest = new RecordingRequest(request);
            wrappedResponse = new RecordingResponse(response);
        } else {
            // an async dispatch: the container hands back the wrappers of the first dispatch, which hold the body so far
            wrappedRequest = WebUtils.getNativeRequest(request, RecordingRequest.class);
            wrappedResponse = WebUtils.getNativeResponse(response, RecordingResponse.class);
            if (wrappedRequest == null || wrappedResponse == null) {
                chain.doFilter(request, response);
                return;
            }
            Flow.resume(state.flow);
            SqlRecording.resume(state.sql);
        }
        try {
            if (!first) {
                chain.doFilter(request, response); // already wraps the recorder's wrappers
            } else if (state.mock != null) {
                serve(state.mock, wrappedResponse);
            } else {
                chain.doFilter(wrappedRequest, wrappedResponse);
            }
        } finally {
            try {
                if (!request.isAsyncStarted()) {
                    wrappedResponse.finish();
                    try {
                        record(request, wrappedRequest, wrappedResponse, state);
                    } catch (RuntimeException ignored) {
                        // recording must never affect the application
                    }
                }
            } finally {
                SqlRecording.end();
                Flow.end();
            }
        }
    }

    /** Marks a request the recorder let through, so that its async dispatch is let through too. */
    private static final Object SKIPPED = new Object();

    private static final String STATE = HttpInFilter.class.getName() + ".state";

    /** What the first dispatch of a request started, kept for the async dispatch that completes it. */
    private record State(long flow, SqlRecording sql, long startedAt, long started, Mocks.Rule mock) {
    }

    /** Its own type, so that an async dispatch finds the recorder's wrapper and not that of another filter. */
    static final class RecordingRequest extends ContentCachingRequestWrapper {
        RecordingRequest(HttpServletRequest request) {
            super(request, Config.MAX_BODY);
        }
    }

    private static Mocks.Rule mockFor(HttpServletRequest request) {
        if (Mocks.rules().isEmpty()) {
            return null; // the usual case, without building the header lookup below
        }
        try {
            return Mocks.http(request.getMethod(), request.getRequestURI(), request.getQueryString(), request::getHeader);
        } catch (RuntimeException e) {
            return null; // a broken rule must not break the request
        }
    }

    static void serve(Mocks.Rule mock, HttpServletResponse response) throws IOException {
        Mocks.delay(mock);
        response.setStatus(mock.status);
        for (String[] h : mock.responseHeaders) {
            if (h[0].equalsIgnoreCase("Content-Type")) {
                response.setContentType(h[1]);
            } else if (!h[0].equalsIgnoreCase("Content-Length") && !h[0].equalsIgnoreCase("Transfer-Encoding")) {
                response.addHeader(h[0], h[1]);
            }
        }
        if (mock.body.length > 0) {
            response.getOutputStream().write(mock.body);
        }
    }

    /**
     * Copies what the event needs (the request objects are recycled once the request is over) and leaves writing the
     * JSON to the sender thread.
     */
    private static void record(HttpServletRequest original, ContentCachingRequestWrapper request,
                               RecordingResponse response, State state) {
        long millis = (System.nanoTime() - state.started) / 1_000_000;
        StringBuffer url = original.getRequestURL();
        if (original.getQueryString() != null) {
            url.append('?').append(original.getQueryString());
        }
        List<String[]> requestHeaders = new ArrayList<>();
        for (Enumeration<String> names = original.getHeaderNames(); names.hasMoreElements(); ) {
            String name = names.nextElement();
            for (Enumeration<String> values = original.getHeaders(name); values.hasMoreElements(); ) {
                requestHeaders.add(new String[]{name, values.nextElement()});
            }
        }
        List<String[]> responseHeaders = new ArrayList<>();
        for (String name : response.getHeaderNames()) {
            for (String value : response.getHeaders(name)) {
                responseHeaders.add(new String[]{name, value});
            }
        }
        String responseType = response.getContentType();
        if (responseType != null) {
            responseHeaders.add(new String[]{"Content-Type", responseType});
        }
        String method = original.getMethod();
        String requestType = original.getContentType();
        byte[] body = request.getContentAsByteArray();
        byte[] responseBody = response.body();
        long responseBytes = response.totalBytes();
        int status = response.getStatus();
        Object handlerAttribute = original.getAttribute("org.springframework.web.servlet.HandlerMapping.bestMatchingHandler");
        String handler = handlerAttribute instanceof HandlerMethod h
                ? h.getBeanType().getSimpleName() + "." + h.getMethod().getName() : null;
        Object patternAttribute = original.getAttribute("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern");
        String pattern = patternAttribute == null ? null : patternAttribute.toString();
        String target = url.toString();
        Mocks.Rule mock = state.mock;
        SqlRecording sql = state.sql;
        long bytes = 1024 + body.length + responseBody.length + 64L * (requestHeaders.size() + responseHeaders.size());

        Sender.send(() -> {
            Json event = Json.object(bytes)
                    .str("kind", "http_in")
                    .source()
                    .num("time", state.startedAt)
                    .num("durationMs", millis)
                    .num("flow", state.flow)
                    .str("method", method)
                    .str("url", target)
                    .headers("headers", requestHeaders)
                    .body("body", body, requestType)
                    .num("status", status)
                    .headers("responseHeaders", responseHeaders)
                    .num("responseBytes", responseBytes)
                    .body("responseBody", responseBody, responseType)
                    .str("handler", handler)
                    .str("pattern", pattern);
            sql.writeTo(event);
            if (mock != null) {
                event.str("mock", mock.label.isEmpty() ? mock.id : mock.label);
            }
            return event.build();
        }, bytes);
    }
}
