package dev.pitayaflow.backend.credentials;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;

/**
 * A caller-owned, immutable upload file. JDK clients retain their normal publisher. Pinned connections
 * consume the file synchronously, so one scratch array is sufficient for an entire request.
 */
final class ReplayableFileBody implements HttpRequest.BodyPublisher {
    private static final int BLOCK_BYTES = 128 * 1024;
    private final Path path;
    private final HttpRequest.BodyPublisher standard;

    ReplayableFileBody(Path path) throws FileNotFoundException {
        this.path = path;
        standard = HttpRequest.BodyPublishers.ofFile(path);
    }

    @Override public long contentLength() {
        return standard.contentLength();
    }

    @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
        standard.subscribe(subscriber);
    }

    /** Reopen from byte zero on every authorized attempt. The gateway closes the output. */
    void writeTo(OutputStream output, long deadlineNanos, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        checkActive(deadlineNanos, cancelled);
        long remaining = contentLength();
        if (remaining < 0 || Files.size(path) != remaining) throw new IOException("upload size changed");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[(int) Math.min(BLOCK_BYTES, remaining)];
            while (remaining > 0) {
                checkActive(deadlineNanos, cancelled);
                int n = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (n < 0) throw new EOFException("incomplete upload source");
                remaining -= n;
                if (remaining == 0 && input.read() != -1) throw new IOException("upload size changed");
                checkActive(deadlineNanos, cancelled);
                output.write(buffer, 0, n);
            }
        }
    }

    private static void checkActive(long deadlineNanos, BooleanSupplier cancelled)
            throws InterruptedException, HttpTimeoutException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("cancelled file upload");
        }
        if (System.nanoTime() - deadlineNanos >= 0) throw new HttpTimeoutException("outbound upload timed out");
    }
}
