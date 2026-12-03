package pointcloud;

import com.github.mreutegg.laszip4j.laszip.LazDecoder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class CopcHttpTest {
    private static final Path FIXTURE = Path.of("src/test/resources/las/multipage.copc.laz");
    private static final String LEFT = "([2594001,2594150],[1227500,1227501])";
    private static final String EMPTY = "([0,1],[0,1])";
    private static final String SIGNATURE = "do-not-disclose-this-signature";
    private static final String ETAG = "\"revision-one\"";
    private static final String STATS = """
            {"type":"filters.stats","dimensions":"X,Z,Infrared"},
            """;
    private static final String VOXEL = STATS + """
            {"type":"filters.voxelcenternearestneighbor","cell":11},
            """ + STATS;
    private static final String HAG_TIN = STATS + """
            {"type":"filters.hag_tin","class":0},
            {"type":"filters.stats","dimensions":"HeightAboveGround"},
            """;
    private static final String OUTLIER = STATS + """
            {"type":"filters.radius_outlier","radius":1.5},
            {"type":"filters.stats","dimensions":"Outlier"},
            """;
    private static final Span HEADER = new Span(0, 589);
    // Physical chunk order in the multipage fixture. The left window skips the middle chunk.
    private static final Span LEFT_CHILD = new Span(1713, 4814);
    private static final Span ROOT_CHUNK = new Span(7906, 8781);
    private static final Span POINTS = new Span(LEFT_CHILD.start(), ROOT_CHUNK.end());

    @TempDir Path temp;

    @Test
    void invalidLibraryBatchSizeIsRejectedBeforeAnyRequest() throws IOException {
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE))) {
            var pipeline = Pipeline.parse(new StringReader(config(server.uri().toString(), LEFT, "",
                    paths("invalid-batch").las())));
            assertThrows(IllegalArgumentException.class, () -> pipeline.run(0, false));
            assertTrue(server.requests().isEmpty());
        }
    }

    @Test
    void rasterWriterReadsCrsFromTheRemoteSource() throws IOException {
        var local = temp.resolve("local.tif");
        var remote = temp.resolve("remote.tif");
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE))) {
            assertEquals(raster(FIXTURE.toString(), local), raster(server.uri().toString(), remote));
            assertEquals(-1, Files.mismatch(local, remote));
        }
    }

    private static Pipeline.Result raster(String input, Path output) throws IOException {
        String json = """
                [{"type":"readers.copc","filename":%s,"bounds":%s},
                 {"type":"writers.raster","filename":%s,"binmode":true,"output_type":"max,count",
                  "resolution":1,"origin_x":2594001,"origin_y":1227500,"width":150,"height":2}]
                """.formatted(Pipeline.JSON.toJson(input), Pipeline.JSON.toJson(LEFT),
                Pipeline.JSON.toJson(output.toString()));
        return Pipeline.parse(new StringReader(json)).run(128, false);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void indexedReadPreservesOrderMetadataAndRequestedSpans(int workers) throws Exception {
        var baseline = paths("local");
        assertSuccess(cli(FIXTURE.toString(), LEFT, STATS, baseline, 1, false));
        var laterCompleted = new CountDownLatch(workers == 4 ? 1 : 0);
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE), (origin, exchange, request) -> {
            if (request.span().equals(LEFT_CHILD) && !laterCompleted.await(5, TimeUnit.SECONDS)) {
                exchange.sendResponseHeaders(500, -1);
                return true;
            }
            if (request.span().equals(ROOT_CHUNK)) {
                origin.valid(exchange, ROOT_CHUNK);
                exchange.close();
                laterCompleted.countDown();
                return true;
            }
            return false;
        })) {
            var output = paths("http");
            var uri = server.uri();
            var parsed = Pipeline.parse(new StringReader(config(uri.toString(), LEFT, STATS, output.las())));
            assertEquals(uri, parsed.inputUri());
            assertNull(parsed.input());
            var run = cli(uri.toString(), LEFT, STATS, output, workers, false);
            assertSuccess(run);
            assertTrue(run.errors().contains("COPC bounds: chunks=2 points=874 bytes=3976"), run.errors());
            assertEquals(119, results(output).pointsWritten());
            assertSameOutput(baseline, output);
            assertEquals(List.of(LEFT_CHILD, ROOT_CHUNK), server.pointRequests());
            assertPinnedRanges(server);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void adjacentChunksAreGroupedAndEmptyWindowSkipsPoints(boolean empty) throws Exception {
        var baseline = paths("local");
        var output = paths("http");
        String bounds = empty ? EMPTY : null;
        byte[] data = Files.readAllBytes(FIXTURE);
        try (var server = new RangeServer(data, (origin, exchange, request) -> {
            if (!empty || !request.span().overlaps(POINTS)) {
                return false;
            }
            exchange.sendResponseHeaders(500, -1);
            return true;
        })) {
            assertSuccess(cli(FIXTURE.toString(), bounds, "", baseline, 4, false));
            assertSuccess(cli(server.uri().toString(), bounds, "", output, 4, false));
            assertSameOutput(baseline, output);
            assertEquals(empty ? 0 : 1600, results(output).pointsRead());
            assertEquals(empty ? List.of() : List.of(POINTS), server.pointRequests());
            assertPinnedRanges(server);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groupingAppliesEachSizeLimitIndependently(boolean compressedLimit) throws IOException {
        int recordLength = 32;
        int chunkBytes = compressedLimit ? 4 << 20 : 700;
        int chunkPoints = compressedLimit ? 1000 : (4 << 20) / recordLength;
        var chunks = List.of(new LazDecoder.Chunk(100, 100 + chunkBytes, 0, chunkPoints),
                new LazDecoder.Chunk(100 + chunkBytes, 100 + 2 * chunkBytes, chunkPoints, chunkPoints),
                new LazDecoder.Chunk(100 + 2 * chunkBytes, 100 + 2 * chunkBytes + 100, 2L * chunkPoints, 1));
        var groups = CopcReader.groupChunks(new int[]{0, 1, 2}, chunks::get, recordLength);
        assertArrayEquals(new CopcReader.ChunkGroup[]{
                new CopcReader.ChunkGroup(0, 2, 100, 100 + 2 * chunkBytes, 2L * chunkPoints),
                new CopcReader.ChunkGroup(2, 3, 100 + 2 * chunkBytes, 100 + 2 * chunkBytes + 100, 1)}, groups);
        assertTrue(Arrays.stream(groups).allMatch(group -> group.fitsParallel(recordLength)));
    }

    private enum BadResponse {
        IGNORED_RANGE, INVALID_CONTENT_RANGE, MISSING_CONTENT_RANGE, WEAK_ETAG, MISSING_ETAG, SHORT_BODY, LONG_BODY
    }

    @ParameterizedTest
    @EnumSource(BadResponse.class)
    void malformedResponseFailsWithoutPublishing(BadResponse fault) throws Exception {
        byte[] data = Files.readAllBytes(FIXTURE);
        try (var server = new RangeServer(data, (origin, exchange, request) -> {
            Span range = request.span();
            origin.headers(exchange, range);
            switch (fault) {
                case IGNORED_RANGE -> {
                    exchange.getResponseHeaders().remove("Content-Range");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                    return true;
                }
                case INVALID_CONTENT_RANGE -> exchange.getResponseHeaders().set("Content-Range",
                        new Span(range.start() + 1, range.end() + 1).contentRange(data.length));
                case MISSING_CONTENT_RANGE -> exchange.getResponseHeaders().remove("Content-Range");
                case WEAK_ETAG -> exchange.getResponseHeaders().set("ETag", "W/" + ETAG);
                case MISSING_ETAG -> exchange.getResponseHeaders().remove("ETag");
                case SHORT_BODY, LONG_BODY -> {
                    exchange.sendResponseHeaders(206, 0);
                    int length = range.length() + (fault == BadResponse.SHORT_BODY ? -1 : 1);
                    exchange.getResponseBody().write(data, range.start(), length);
                    return true;
                }
            }
            exchange.sendResponseHeaders(206, range.length());
            exchange.getResponseBody().write(data, range.start(), range.length());
            return true;
        })) {
            var output = paths("invalid");
            assertReaderFailed(cli(server.uri().toString(), LEFT, "", output, 1, false));
            assertFalse(Files.exists(output.las()));
            assertFalse(Files.exists(output.metadata()));
            assertNoStagedFiles();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initialRedirectPinsTheFinalTarget(boolean laterRedirect) throws Exception {
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE), (origin, exchange, request) -> {
            if (request.path().equals("/first") || laterRedirect && request.span().equals(LEFT_CHILD)) {
                exchange.getResponseHeaders().set("Location", origin.uri().toString());
                exchange.sendResponseHeaders(307, -1);
                return true;
            }
            return false;
        })) {
            var output = paths("redirect");
            var run = cli(server.uri().resolve("/first").toString(), LEFT, "", output, 1, false);
            var requests = server.requests();
            assertEquals("/first", requests.getFirst().path());
            assertEquals(HEADER, requests.getFirst().span());
            assertEquals("/copc", requests.get(1).path());
            assertEquals(HEADER, requests.get(1).span());
            assertNull(requests.get(1).ifMatch());
            assertTrue(requests.subList(2, requests.size()).stream().allMatch(request ->
                    request.path().equals("/copc") && ETAG.equals(request.ifMatch())
                            && SIGNATURE.equals(request.queryValue())));
            if (laterRedirect) {
                assertReaderFailed(run);
                assertFalse(Files.exists(output.las()));
                assertFalse(Files.exists(output.metadata()));
                assertEquals(List.of(LEFT_CHILD), server.pointRequests());
                assertNoStagedFiles();
            } else {
                assertSuccess(run);
                assertEquals(119, results(output).pointsWritten());
            }
        }
    }

    @Test
    void retryKeepsTheRequestedRangeAndValidator() throws Exception {
        var attempts = new AtomicInteger();
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE), (origin, exchange, request) -> {
            if (request.span().equals(LEFT_CHILD) && attempts.getAndIncrement() == 0) {
                exchange.sendResponseHeaders(503, -1);
                return true;
            }
            return false;
        })) {
            var baseline = paths("local");
            var output = paths("retry");
            assertSuccess(cli(FIXTURE.toString(), LEFT, STATS, baseline, 1, false));
            assertSuccess(cli(server.uri().toString(), LEFT, STATS, output, 1, false));
            assertSameOutput(baseline, output);
            assertEquals(2, attempts.get());
            assertEquals(List.of(LEFT_CHILD, LEFT_CHILD, ROOT_CHUNK), server.pointRequests());
            assertPinnedRanges(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"voxel,true", "voxel,false", "hag-tin,true", "hag-tin,false", "outlier,true", "outlier,false"})
    void multiPassStageUsesOneVersionAcrossBothScans(String stage, boolean changed) throws Exception {
        String filters = switch (stage) {
            case "voxel" -> VOXEL;
            case "hag-tin" -> HAG_TIN;
            case "outlier" -> OUTLIER;
            default -> throw new AssertionError(stage);
        };
        var attempts = new AtomicInteger();
        try (var server = new RangeServer(Files.readAllBytes(FIXTURE), (origin, exchange, request) -> {
            if (request.span().equals(LEFT_CHILD) && attempts.incrementAndGet() == 2 && changed) {
                exchange.getResponseHeaders().set("ETag", "\"revision-two\"");
                exchange.sendResponseHeaders(412, -1);
                return true;
            }
            return false;
        })) {
            var output = paths(stage);
            previousOutput(output);
            var run = cli(server.uri().toString(), LEFT, filters, output, 1, true);
            assertEquals(2, attempts.get());
            assertPinnedRanges(server);
            if (changed) {
                assertReaderFailed(run);
                assertPreviousOutput(output);
                assertNoStagedFiles();
            } else {
                var baseline = paths("local");
                assertSuccess(cli(FIXTURE.toString(), LEFT, filters, baseline, 1, false));
                assertSuccess(run);
                assertSameOutput(baseline, output);
            }
        }
    }

    @Test
    void corruptChunkWithinSuccessfullyFetchedGroupPreservesOutput() throws Exception {
        byte[] data = Files.readAllBytes(FIXTURE);
        // The layered point count immediately follows the uncompressed seed record.
        var header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(ROOT_CHUNK.start() + header.getChar(105), 0);
        try (var server = new RangeServer(data)) {
            var output = paths("corrupt");
            previousOutput(output);
            var run = cli(server.uri().toString(), null, "", output, 4, true);
            assertReaderFailed(run);
            assertTrue(run.errors().contains("invalid layered chunk point count"), run.errors());
            assertEquals(List.of(POINTS), server.pointRequests());
            assertPreviousOutput(output);
            assertNoStagedFiles();
        }
    }

    @Test
    void bodyDeadlineCoversBytesAfterHeaders() throws Exception {
        byte[] data = Files.readAllBytes(FIXTURE);
        var release = new CountDownLatch(1);
        var receivedBodies = new AtomicInteger();
        try (var server = new RangeServer(data, (origin, exchange, request) -> {
            if (request.span().equals(LEFT_CHILD)) {
                exchange.getResponseHeaders().set("Content-Range", LEFT_CHILD.contentRange(data.length));
                exchange.sendResponseHeaders(206, 0);
                exchange.getResponseBody().write(data, LEFT_CHILD.start(), 1);
                exchange.getResponseBody().flush();
                receivedBodies.incrementAndGet();
                release.await();
                return true;
            }
            return false;
        })) {
            try (var source = HttpRangeSource.open(server.uri(), Duration.ofSeconds(2), Duration.ofSeconds(1))) {
                assertTimeout(Duration.ofSeconds(5), () -> assertThrows(IOException.class,
                        () -> source.readPointData(LEFT_CHILD.start(), ByteBuffer.allocate(LEFT_CHILD.length()))));
                assertEquals(2, receivedBodies.get());
                assertEquals(List.of(LEFT_CHILD, LEFT_CHILD), server.pointRequests());
                assertPinnedRanges(server);
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void interruptionCancelsAnInFlightPointRead(int workers) throws Exception {
        byte[] data = Files.readAllBytes(FIXTURE);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new RangeServer(data, (origin, exchange, request) -> {
            if (request.span().equals(LEFT_CHILD)) {
                origin.headers(exchange, LEFT_CHILD);
                exchange.sendResponseHeaders(206, 0);
                exchange.getResponseBody().write(data, LEFT_CHILD.start(), 1);
                exchange.getResponseBody().flush();
                started.countDown();
                release.await();
                return true;
            }
            return false;
        })) {
            var output = paths("aborted");
            previousOutput(output);
            var task = new FutureTask<>(() -> cli(server.uri().toString(), LEFT, STATS, output, workers, true));
            Thread running = Thread.ofVirtual().start(task);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS), "The point GET never started");
                running.interrupt();
                var run = task.get(5, TimeUnit.SECONDS);
                assertReaderFailed(run);
                assertEquals(1, server.pointRequests().stream().filter(LEFT_CHILD::equals).count());
                assertPreviousOutput(output);
                assertNoStagedFiles();
            } finally {
                release.countDown();
                running.interrupt();
                running.join(Duration.ofSeconds(5));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateEvlrFailureOccursBeforeEitherOutputIsPublished(boolean overwrite) throws Exception {
        byte[] fixture = Files.readAllBytes(FIXTURE);
        byte[] payload = "forwarded opaque EVLR".getBytes(StandardCharsets.US_ASCII);
        int offset = fixture.length;
        byte[] data = Arrays.copyOf(fixture, offset + 60 + payload.length);
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(243, 2)
                .putShort(offset + 18, (short) 802)
                .putLong(offset + 20, payload.length)
                .position(offset + 2).put("fixture".getBytes(StandardCharsets.US_ASCII))
                .position(offset + 60).put(payload);
        var justBeforeResponse = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new RangeServer(data, (origin, exchange, request) -> {
            if (request.span().overlaps(new Span(offset + 60, data.length))) {
                justBeforeResponse.countDown();
                release.await();
                exchange.sendResponseHeaders(412, -1);
                return true;
            }
            return false;
        })) {
            var output = paths("late-failure");
            if (overwrite) {
                previousOutput(output);
            }
            var task = new FutureTask<>(() -> cli(server.uri().toString(), LEFT, "", output, 1, overwrite));
            Thread running = Thread.ofVirtual().start(task);
            try {
                assertTrue(justBeforeResponse.await(5, TimeUnit.SECONDS), "EVLR payload GET never started");
                assertEquals(List.of(LEFT_CHILD, ROOT_CHUNK), server.pointRequests());
                assertOriginalOutput(output, overwrite);
                release.countDown();
                var run = task.get(5, TimeUnit.SECONDS);
                assertEquals(2, run.status(), run.errors());
                assertFalse(run.errors().contains(SIGNATURE), run.errors());
                assertOriginalOutput(output, overwrite);
                assertNoStagedFiles();
            } finally {
                release.countDown();
                running.interrupt();
                running.join(Duration.ofSeconds(5));
            }
        }
    }

    private static void assertPinnedRanges(RangeServer server) {
        var requests = server.requests();
        assertEquals(HEADER, requests.getFirst().span());
        assertNull(requests.getFirst().ifMatch());
        assertTrue(requests.subList(1, requests.size()).stream().allMatch(request -> ETAG.equals(request.ifMatch())),
                requests::toString);
        assertTrue(requests.stream().allMatch(request -> SIGNATURE.equals(request.queryValue())), requests::toString);
    }

    private static void assertSuccess(CliResult run) {
        assertEquals(0, run.status(), run.errors());
        assertFalse(run.errors().contains(SIGNATURE), run.errors());
    }

    private static void assertReaderFailed(CliResult run) {
        assertEquals(2, run.status(), run.errors());
        assertTrue(run.errors().contains("Stage 1 (readers.copc)"), run.errors());
        assertFalse(run.errors().contains(SIGNATURE), run.errors());
    }

    private static Pipeline.Result results(Output output) throws IOException {
        return Pipeline.JSON.fromJson(Files.readString(output.metadata()), Pipeline.Result.class);
    }

    private static void assertSameOutput(Output expected, Output actual) throws IOException {
        assertEquals(-1, Files.mismatch(expected.las(), actual.las()));
        assertEquals(-1, Files.mismatch(expected.metadata(), actual.metadata()));
    }

    private static void previousOutput(Output output) throws IOException {
        Files.copy(LasIoTest.fixture(8, "las"), output.las());
        Files.writeString(output.metadata(), "previous metadata");
    }

    private static void assertPreviousOutput(Output output) throws IOException {
        assertEquals(-1, Files.mismatch(LasIoTest.fixture(8, "las"), output.las()));
        assertEquals("previous metadata", Files.readString(output.metadata()));
    }

    private static void assertOriginalOutput(Output output, boolean overwrite) throws IOException {
        if (overwrite) {
            assertPreviousOutput(output);
        } else {
            assertFalse(Files.exists(output.las()));
            assertFalse(Files.exists(output.metadata()));
        }
    }

    private void assertNoStagedFiles() throws IOException {
        try (var files = Files.list(temp)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private Output paths(String name) {
        return new Output(temp.resolve(name + ".las"), temp.resolve(name + ".json"));
    }

    private CliResult cli(String input, String bounds, String filters, Output output, int workers, boolean overwrite)
            throws IOException {
        Path pipeline = Files.writeString(temp.resolve("pipeline.json"), config(input, bounds, filters, output.las()));
        var args = new ArrayList<>(List.of("--diagnostics", "pipeline", pipeline.toString(), "--metadata",
                output.metadata().toString(), "--laz-workers", Integer.toString(workers), "--batch-size", "7"));
        if (overwrite) {
            args.add("--overwrite");
        }
        var errors = new ByteArrayOutputStream();
        int status = Main.run(args.toArray(String[]::new), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(errors, false, StandardCharsets.UTF_8));
        return new CliResult(status, errors.toString(StandardCharsets.UTF_8));
    }

    private static String config(String input, String bounds, String filters, Path las) {
        String boundsOption = bounds == null ? "" : ",\"bounds\":" + Pipeline.JSON.toJson(bounds);
        return """
                [{"type":"readers.copc","filename":%s%s},%s
                {"type":"writers.las","filename":%s,"forward":"all","extra_dims":"all"}]
                """.formatted(Pipeline.JSON.toJson(input), boundsOption, filters, Pipeline.JSON.toJson(las.toString()));
    }

    private record CliResult(int status, String errors) {}

    private record Output(Path las, Path metadata) {}

    private record Span(int start, int end) {
        int length() {
            return end - start;
        }

        boolean overlaps(Span other) {
            return start < other.end() && other.start() < end;
        }

        String contentRange(int objectSize) {
            return "bytes " + start + "-" + (end - 1) + "/" + objectSize;
        }
    }

    private record Request(String path, Span span, String ifMatch, String queryValue) {}

    @FunctionalInterface
    private interface Fault {
        boolean respond(RangeServer origin, HttpExchange exchange, Request request)
                throws IOException, InterruptedException;
    }

    private static final class RangeServer implements AutoCloseable {
        private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d+)");
        private final byte[] data;
        private final Fault fault;
        private final HttpServer http;
        private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
        private final List<Request> requests = new CopyOnWriteArrayList<>();

        RangeServer(byte[] data) throws IOException {
            this(data, (origin, exchange, request) -> false);
        }

        RangeServer(byte[] data, Fault fault) throws IOException {
            this.data = data;
            this.fault = fault;
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(handlers);
            http.createContext("/", this::handle);
            http.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/copc?signature=" + SIGNATURE);
        }

        List<Request> requests() {
            return List.copyOf(requests);
        }

        List<Span> pointRequests() {
            return requests.stream().map(Request::span).filter(span -> span.overlaps(POINTS))
                    .sorted(Comparator.comparingInt(Span::start)).toList();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                var range = RANGE.matcher(headers.getFirst("Range") == null ? "" : headers.getFirst("Range"));
                if (!exchange.getRequestMethod().equals("GET") || !range.matches()) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var bytes = new Span(Integer.parseInt(range.group(1)), Integer.parseInt(range.group(2)) + 1);
                if (bytes.length() <= 0 || bytes.end() > data.length) {
                    exchange.sendResponseHeaders(416, -1);
                    return;
                }
                var uri = exchange.getRequestURI();
                String query = uri.getRawQuery();
                String queryValue = query != null && query.startsWith("signature=") ? query.substring(10) : null;
                var request = new Request(uri.getPath(), bytes, headers.getFirst("If-Match"), queryValue);
                requests.add(request);
                if (!fault.respond(this, exchange, request)) {
                    valid(exchange, bytes);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        void headers(HttpExchange exchange, Span span) {
            exchange.getResponseHeaders().set("Content-Range", span.contentRange(data.length));
            exchange.getResponseHeaders().set("ETag", ETAG);
        }

        void valid(HttpExchange exchange, Span span) throws IOException {
            headers(exchange, span);
            exchange.sendResponseHeaders(206, span.length());
            exchange.getResponseBody().write(data, span.start(), span.length());
        }

        @Override
        public void close() {
            http.stop(0);
            handlers.close();
        }
    }
}
