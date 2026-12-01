package pointcloud;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ProtocolException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

/** Positional HTTP reads pinned to the revision returned by the first range request. */
final class HttpRangeSource implements PositionalSource {
    static final int MAX_RANGE_BYTES = 8 << 20;
    private static final int PROBE_BYTES = 375 + 54 + 160;
    private static final int MAX_REDIRECTS = 3;
    private static final Pattern CONTENT_RANGE = Pattern.compile("(?i)bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private static final Pattern STRONG_ETAG = Pattern.compile("\"[\\x21\\x23-\\x7e\\x80-\\xff]*\"");

    private final HttpClient client;
    private final Duration requestTimeout;
    private final URI uri;
    private final Revision revision;
    private final byte[] prefix = new byte[PROBE_BYTES];
    private final Counters metadata = new Counters();
    private final Counters points = new Counters();
    private volatile boolean closed;

    static URI validate(URI uri) {
        if (uri == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Expected an HTTP(S) URL without user information or a fragment");
        }
        return uri;
    }

    static HttpRangeSource open(URI uri) throws IOException {
        return open(uri, Duration.ofSeconds(10), Duration.ofSeconds(30));
    }

    static HttpRangeSource open(URI uri, Duration connectTimeout, Duration requestTimeout) throws IOException {
        return new HttpRangeSource(validate(uri), connectTimeout, requestTimeout);
    }

    private HttpRangeSource(URI uri, Duration connectTimeout, Duration requestTimeout) throws IOException {
        this.requestTimeout = requestTimeout;
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(connectTimeout).build();
        try {
            var response = fetch(uri, null, 0, ByteBuffer.wrap(prefix), metadata);
            this.uri = response.uri();
            revision = response.revision();
        } catch (IOException | RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    @Override
    public long size() {
        return revision.size();
    }

    @Override
    public void readFully(long offset, ByteBuffer target) throws IOException {
        checkOpen();
        int length = target.remaining();
        if (offset >= 0 && offset <= prefix.length - length) {
            target.put(prefix, (int) offset, length);
        } else {
            read(offset, target, metadata);
        }
    }

    void readPointData(long offset, ByteBuffer target) throws IOException {
        checkOpen();
        read(offset, target, points);
    }

    private void read(long offset, ByteBuffer target, Counters counters) throws IOException {
        if (offset < 0 || offset > size() - target.remaining()) {
            throw new EOFException("HTTP read exceeds object at byte " + offset);
        }
        while (target.hasRemaining()) {
            int length = Math.min(target.remaining(), MAX_RANGE_BYTES);
            fetch(uri, revision, offset, target.slice(target.position(), length), counters);
            target.position(target.position() + length);
            offset += length;
        }
    }

    private Response fetch(URI location, Revision expected, long start, ByteBuffer target, Counters counters)
            throws IOException {
        long end = start + target.remaining() - 1;
        boolean retried = false;
        int redirects = 0;
        while (true) {
            checkOpen();
            Response response;
            try {
                response = request(location, expected, start, end, target.duplicate(), counters);
            } catch (ProtocolException | InterruptedIOException failure) {
                throw failure;
            } catch (IOException failure) {
                if (retried) {
                    throw failure;
                }
                retried = true;
                counters.retries.increment();
                continue;
            }
            if (response.revision() != null) {
                return response;
            }
            if (++redirects > MAX_REDIRECTS) {
                throw new ProtocolException("HTTP range probe exceeded three redirects");
            }
            location = response.uri();
        }
    }

    private Response request(URI location, Revision expected, long start, long end, ByteBuffer target,
                             Counters counters) throws IOException {
        var request = HttpRequest.newBuilder(location).timeout(requestTimeout)
                .header("Range", "bytes=" + start + "-" + end).header("Accept-Encoding", "identity");
        if (expected != null) {
            request.header("If-Match", expected.etag());
        }
        var body = new RangeBody(target, counters.bytes);
        counters.requests.increment();
        var pending = client.sendAsync(request.GET().build(), headers -> {
            try {
                body.response = checkHeaders(location, expected, start, end, headers);
            } catch (IOException failure) {
                body.rejected = failure;
            }
            return body;
        });
        try {
            var response = pending.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS).body();
            checkOpen();
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HTTP range reading cancelled");
        } catch (TimeoutException timeout) {
            throw new HttpTimeoutException("HTTP range timed out at byte " + start);
        } catch (ExecutionException failure) {
            // The JDK or server can include the full request URI in exception messages.
            for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof IOException checked && (checked == body.rejected || checked == body.bodyFailure)) {
                    throw checked;
                }
                if (cause instanceof HttpTimeoutException) {
                    throw new HttpTimeoutException("HTTP range timed out at byte " + start);
                }
            }
            throw new IOException("HTTP range transport failed at byte " + start);
        } catch (CancellationException cancelled) {
            throw new InterruptedIOException("HTTP range reading cancelled");
        } finally {
            body.cancel();
            pending.cancel(true);
        }
    }

    private static Response checkHeaders(URI location, Revision expected, long start, long end,
                                         HttpResponse.ResponseInfo response) throws IOException {
        var headers = response.headers();
        switch (response.statusCode()) {
            case 301, 302, 303, 307, 308 -> {
                if (expected != null) {
                    throw new ProtocolException("Unexpected redirect after the HTTP range probe");
                }
                return new Response(redirect(location, header(headers, "Location")), null);
            }
            case 206 -> { }
            case 412 -> throw new ProtocolException("HTTP object changed during reading (status 412)");
            case 502, 503, 504 -> throw new IOException("HTTP range request returned status " + response.statusCode());
            default -> throw new ProtocolException("HTTP range request requires status 206, received "
                    + response.statusCode());
        }
        String encoding = header(headers, "Content-Encoding");
        if (encoding != null && !encoding.equalsIgnoreCase("identity")) {
            throw new ProtocolException("HTTP range response requires identity Content-Encoding");
        }
        String type = header(headers, "Content-Type");
        if (type != null && "multipart/byteranges".equalsIgnoreCase(type.split(";", 2)[0].strip())) {
            throw new ProtocolException("HTTP range response must contain a single range");
        }
        String range = header(headers, "Content-Range");
        long size = rangeSize(range, start, end);
        if (expected != null && size != expected.size()) {
            throw new ProtocolException("HTTP object size changed during reading");
        }
        String length = header(headers, "Content-Length");
        if (length != null && positiveLong(length) != end - start + 1) {
            throw new ProtocolException("HTTP Content-Length does not match the requested range");
        }
        String etag = header(headers, "ETag");
        if (expected == null && (etag == null || !STRONG_ETAG.matcher(etag).matches())) {
            throw new ProtocolException("HTTP range probe requires a strong ETag");
        }
        if (expected != null && etag != null && !etag.equals(expected.etag())) {
            throw new ProtocolException("HTTP object ETag changed during reading");
        }
        return new Response(location, expected == null ? new Revision(size, etag) : expected);
    }

    private static URI redirect(URI location, String destination) throws IOException {
        if (destination == null) {
            throw new ProtocolException("HTTP range redirect requires a Location");
        }
        URI resolved;
        try {
            if (destination.startsWith("?")) {
                // Resolving a query-only reference must keep the whole path, including its last segment.
                String base = location.toString();
                int query = base.indexOf('?');
                String resource = query < 0 ? base : base.substring(0, query);
                resolved = validate(URI.create(resource + destination));
            } else {
                resolved = validate(location.resolve(destination));
            }
        } catch (IllegalArgumentException failure) {
            throw new ProtocolException("Invalid HTTP range redirect Location");
        }
        if ("https".equalsIgnoreCase(location.getScheme()) && "http".equalsIgnoreCase(resolved.getScheme())) {
            throw new ProtocolException("HTTPS range redirect cannot downgrade to HTTP");
        }
        return resolved;
    }

    private static String header(HttpHeaders headers, String name) throws IOException {
        var values = headers.allValues(name);
        if (values.size() > 1) {
            throw new ProtocolException("Repeated HTTP " + name + " header");
        }
        return values.isEmpty() ? null : values.getFirst();
    }

    private static long rangeSize(String range, long start, long end) throws IOException {
        if (range != null) {
            var fields = CONTENT_RANGE.matcher(range);
            if (fields.matches() && positiveLong(fields.group(1)) == start && positiveLong(fields.group(2)) == end) {
                long size = positiveLong(fields.group(3));
                if (size > end) {
                    return size;
                }
            }
        }
        throw new ProtocolException("HTTP Content-Range does not match the requested range");
    }

    private static long positiveLong(String text) {
        try {
            if (!text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return Long.parseLong(text);
            }
        } catch (NumberFormatException tooLarge) {
            return -1;
        }
        return -1;
    }

    private void checkOpen() throws IOException {
        if (closed || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("HTTP range reading cancelled");
        }
    }

    String diagnostics() {
        return "COPC HTTP: requests=" + (metadata.requests.sum() + points.requests.sum())
                + " metadataRequests=" + metadata.requests.sum() + " pointRequests=" + points.requests.sum()
                + " metadataBytes=" + metadata.bytes.sum() + " pointBytes=" + points.bytes.sum()
                + " retries=" + (metadata.retries.sum() + points.retries.sum()) + " pointRetries=" + points.retries.sum();
    }

    @Override
    public void close() {
        closed = true;
        client.shutdownNow();
    }

    private record Revision(long size, String etag) {}
    private record Response(URI uri, Revision revision) {}

    private static final class Counters {
        final LongAdder requests = new LongAdder();
        final LongAdder bytes = new LongAdder();
        final LongAdder retries = new LongAdder();
    }

    /** Receives exactly one range into caller-owned storage, with no intermediate response array. */
    private static final class RangeBody implements HttpResponse.BodySubscriber<Response> {
        private final ByteBuffer target;
        private final LongAdder bytes;
        private final CompletableFuture<Response> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private volatile Response response;
        private volatile IOException rejected;
        private volatile ProtocolException bodyFailure;

        RangeBody(ByteBuffer target, LongAdder bytes) {
            this.target = target;
            this.bytes = bytes;
        }

        @Override
        public CompletionStage<Response> getBody() {
            return result;
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (result.isDone()) {
                subscription.cancel();
            } else if (rejected != null) {
                result.completeExceptionally(rejected);
                subscription.cancel();
            } else if (response.revision() == null) {
                result.complete(response);
                subscription.cancel();
            } else {
                subscription.request(1);
            }
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> buffers) {
            if (!result.isDone()) {
                for (var buffer : buffers) {
                    bytes.add(buffer.remaining());
                    if (buffer.remaining() > target.remaining()) {
                        fail("body is longer than the requested range");
                        subscription.cancel();
                        return;
                    }
                    target.put(buffer);
                }
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public synchronized void onComplete() {
            if (!result.isDone()) {
                if (target.hasRemaining()) {
                    fail("body is shorter than the requested range");
                } else {
                    result.complete(response);
                }
            }
        }

        private void fail(String message) {
            bodyFailure = new ProtocolException("HTTP range " + message);
            result.completeExceptionally(bodyFailure);
        }

        synchronized void cancel() {
            result.cancel(false);
            if (result.isCancelled() && subscription != null) {
                subscription.cancel();
            }
        }
    }
}
