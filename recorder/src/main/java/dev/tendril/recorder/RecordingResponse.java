package dev.tendril.recorder;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;

/**
 * Passes the response straight through to the client and keeps a copy of its first bytes for the recording. Nothing
 * is held back: a slow answer, a stream or server-sent events reach the client as the application writes them, with
 * the headers (Content-Length, chunking) the application chose.
 */
final class RecordingResponse extends HttpServletResponseWrapper {

    /** One byte more than a recording keeps, so that it can say the body was cut. */
    private final Copy copy = new Copy(Config.MAX_BODY + 1);
    private ServletOutputStream stream;
    private PrintWriter writer;

    RecordingResponse(HttpServletResponse response) {
        super(response);
    }

    /** The first bytes written, at most one more than a recording keeps. */
    long totalBytes() { return copy.total; }

    byte[] body() {
        if (writer != null) {
            writer.flush();
        }
        return copy.toByteArray();
    }

    /** Writes out what the application's writer still holds; called once the request is over. */
    void finish() {
        if (writer != null) {
            writer.flush();
        }
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        if (stream == null) {
            stream = new Tee(super.getOutputStream(), copy);
        }
        return stream;
    }

    @Override
    public PrintWriter getWriter() throws IOException {
        if (writer == null) {
            String encoding = getCharacterEncoding();
            writer = new PrintWriter(new OutputStreamWriter(getOutputStream(),
                    encoding == null ? Charset.forName("ISO-8859-1") : Charset.forName(encoding)));
        }
        return writer;
    }

    @Override
    public void flushBuffer() throws IOException {
        if (writer != null) {
            writer.flush();
        }
        super.flushBuffer();
    }

    @Override
    public void resetBuffer() {
        super.resetBuffer();
        copy.reset();
    }

    @Override
    public void reset() {
        super.reset();
        copy.reset();
    }

    /** Bytes up to a limit; the rest is not kept. */
    private static final class Copy extends ByteArrayOutputStream {
        private final int limit;
        private long total;

        @Override public synchronized void reset() {
            super.reset();
            total = 0;
        }

        Copy(int limit) {
            super(256);
            this.limit = limit;
        }

        @Override
        public synchronized void write(int b) {
            total++;
            if (count < limit) {
                super.write(b);
            }
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            total += len;
            int room = limit - count;
            if (room > 0) {
                super.write(b, off, Math.min(len, room));
            }
        }
    }

    /** Writes to the client and to the copy. */
    private static final class Tee extends ServletOutputStream {
        private final ServletOutputStream delegate;
        private final Copy copy;

        Tee(ServletOutputStream delegate, Copy copy) {
            this.delegate = delegate;
            this.copy = copy;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            copy.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            copy.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            delegate.setWriteListener(listener);
        }
    }
}
