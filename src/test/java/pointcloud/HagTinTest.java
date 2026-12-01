package pointcloud;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HagTinTest {
    private static final String SINK = "{\"type\":\"writers.null\"}";
    private static final String HAG = "{\"type\":\"filters.hag_tin\"}";
    private static final String VOXEL = "{\"type\":\"filters.voxelcenternearestneighbor\"}";
    private static final String STATS = "{\"type\":\"filters.stats\",\"dimensions\":\"HeightAboveGround\"}";
    private static final double NODATA = -9999;

    @TempDir Path temp;

    @Test
    void evaluatesPlaneAndExactSupportXyWithUnequalScalesAndDoubleZ() throws IOException {
        double nanometre = 1e-9;
        Path input = points(.03, .05, nanometre,
                new Point(0, 0, 1000, 2, true),
                new Point(0, 0, 0, 2), new Point(104, 0, 208, 2), new Point(0, 100, 300, 2),
                new Point(0, 0, 500, 2), new Point(26, 25, 110, 3),
                new Point(52, 50, 264, 3), new Point(0, 0, 34, 3));
        Path target = temp.resolve("plane.las");
        var result = pipeline(input, HAG, STATS, las(target)).run(2, false);
        assertEquals(8, result.pointsRead());
        assertEquals(8, result.pointsWritten());
        assertSupport(result, 4, 3, 0);
        var stats = result.statistics().getFirst().dimensions().getFirst();
        assertEquals(8, stats.count());
        assertEquals(-17 * nanometre, stats.minimum(), 5e-13);
        assertEquals(1000 * nanometre, stats.maximum(), 5e-13);
        assertHagRecords(input, target, 5e-13,
                new double[]{1000 * nanometre, 0, 0, 0, 0, -17 * nanometre, 10 * nanometre, 34 * nanometre},
                0, 1, 2, 3, 4, 5, 6, 7);
    }

    @Test
    void keepsAnEligibleSharedEdgeAndDistinguishesWeakAndExteriorSupport() throws IOException {
        Path input = points(1, 1, 1,
                new Point(0, 0, 0, 2), new Point(8, 0, 16, 2), new Point(0, 6, 18, 2),
                new Point(16, 10, 62, 2), new Point(6, 6, 35, 3), new Point(4, 3, 20, 3),
                new Point(3, 3, 14, 3), new Point(4, 3, 20, 3), new Point(0, -1, 2, 3),
                new Point(16, 10, 67, 3));
        // Only the shorter triangle passes the inclusive limit. Queries on the same shared edge
        // follow points in both adjacent faces, so the answer cannot depend on the previous search.
        Path target = temp.resolve("edge-limit.las");
        var result = pipeline(input, hag(",\"max_triangle_edge_length\":10,\"nodata_hag\":-9999"), las(target))
                .run(3, false);
        assertSupport(result, 4, 4, 2);
        assertHagRecords(input, target, 1e-12, new double[]{0, 0, 0, 0, NODATA, 3, -1, 3, NODATA, 5},
                0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
    }

    @Test
    void appliesTheSamePrefixTwiceButCollectsStatisticsOnlyOnce() throws IOException {
        Path input = points(1, 1, 1,
                new Point(0, 0, 100, 6), new Point(12, 12, 144, 6), new Point(8, 0, 116, 6),
                new Point(12, 3, 133, 6), new Point(0, 8, 124, 6), new Point(13, 0, 123, 6),
                new Point(1, 1, 109, 3), new Point(15, 12, 200, 6), new Point(2, 1, 108, 3));
        Path target = temp.resolve("prefix.las");
        var result = pipeline(input, "{\"type\":\"filters.stats\",\"dimensions\":\"Intensity\"}",
                "{\"type\":\"filters.decimation\",\"step\":2}", hag(",\"class\":6"), STATS,
                "{\"type\":\"filters.expression\",\"expression\":\"HeightAboveGround >= 2\"}", las(target))
                .run(2, false);
        assertEquals(9, result.pointsRead());
        assertEquals(1, result.pointsSelected());
        assertEquals(1, result.pointsWritten());
        assertEquals(2, result.statistics().size());
        assertEquals(9, result.statistics().getFirst().dimensions().getFirst().count());
        assertEquals(5, result.statistics().getLast().dimensions().getFirst().count());
        assertSupport(result, 3, 3, 0);
        assertHagRecords(input, target, 1e-12, new double[]{4}, 6);
    }

    @Test
    void lateUnsupportedPointPreservesLasAndMetadata() throws IOException {
        Path input = points(1, 1, 1, new Point(0, 0, 100, 2), new Point(8, 0, 116, 2),
                new Point(0, 8, 124, 2), new Point(1, 1, 109, 3), new Point(30, 30, 120, 3));
        Path previous = LasIoTest.fixture(3, "las");
        Path target = Files.copy(previous, temp.resolve("old.las"));
        Path metadata = Files.writeString(temp.resolve("old.json"), "previous metadata");
        Path config = Files.writeString(temp.resolve("config.json"), config(input, HAG, las(target)));
        var stderr = new ByteArrayOutputStream();
        var stdout = new ByteArrayOutputStream();
        int exit = Main.run(new String[]{"pipeline", config.toString(), "--batch-size", "2", "--overwrite",
                "--metadata", metadata.toString()}, new PrintStream(stdout), new PrintStream(stderr));
        assertEquals(2, exit, stderr::toString);
        assertTrue(stderr.toString().contains("Stage 2 (filters.hag_tin)"), stderr::toString);
        assertEquals("", stdout.toString());
        assertEquals(-1, Files.mismatch(previous, target));
        assertEquals("previous metadata", Files.readString(metadata));
        assertNoPartFiles();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void rejectsSentinelCollidingWithAValidHeight(int marker) throws IOException {
        Path input = points(1, 1, 1, new Point(0, 0, 100, 2), new Point(8, 0, 116, 2),
                new Point(0, 8, 124, 2), new Point(0, 0, 99, 3));
        var error = assertThrows(IOException.class, () -> pipeline(input, hag(",\"nodata_hag\":" + marker), SINK)
                .run(2, false));
        assertTrue(error.getMessage().contains("Stage 2 (filters.hag_tin)"), error::getMessage);
        assertTrue(error.getMessage().contains("nodata_hag"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requiresThreeNonCollinearSupportPointsEvenWithASentinel(boolean tooFew) throws IOException {
        Path input = points(1, 1, 1, new Point(0, 0, 100, 2), new Point(2, 2, 110, 2),
                new Point(4, 4, 120, tooFew ? 3 : 2), new Point(1, 0, 109, 3));
        Path target = temp.resolve("degenerate.las");
        var error = assertThrows(IOException.class,
                () -> pipeline(input, hag(",\"nodata_hag\":-9999"), las(target)).run(2, false));
        assertTrue(error.getMessage().contains("Stage 2 (filters.hag_tin)"), error::getMessage);
        assertFalse(Files.exists(target));
        assertNoPartFiles();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changedLocalInputFailsBeforePublishing(boolean afterFirstScan) throws IOException {
        Path input = points(1, 1, 1, new Point(0, 0, 100, 2), new Point(8, 0, 116, 2),
                new Point(0, 8, 124, 2), new Point(1, 1, 109, 3));
        Path previous = LasIoTest.fixture(3, "las");
        Path target = Files.copy(previous, temp.resolve("old.las"));
        FileTime changed = FileTime.fromMillis(Files.getLastModifiedTime(input).toMillis() - 10_000);
        var opens = new AtomicInteger();
        var error = assertThrows(IOException.class, () -> pipeline(input, HAG, las(target))
                .run(2, true, (path, size) -> {
                    var source = Pipeline.openSequential(path, size);
                    int scan = opens.incrementAndGet();
                    return new Pipeline.BatchInput(source.header(), source.data(), () -> {
                        PointBatch batch = source.reader().readBatch();
                        if (batch == null && scan == (afterFirstScan ? 1 : 2)) {
                            Files.setLastModifiedTime(path, changed);
                        }
                        return batch;
                    }, source.finished(), source);
                }, Pipeline::publishOutput));
        assertTrue(error.getMessage().contains("filters.hag_tin"), error::getMessage);
        assertTrue(error.getMessage().contains("changed"), error::getMessage);
        assertEquals(afterFirstScan ? 1 : 2, opens.get());
        assertEquals(-1, Files.mismatch(previous, target));
        assertNoPartFiles();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOrInterruptedSecondScanPreservesExistingLas(boolean interrupted) throws IOException {
        Path input = points(1, 1, 1, new Point(0, 0, 100, 2), new Point(8, 0, 116, 2),
                new Point(0, 8, 124, 2), new Point(1, 1, 109, 3));
        Path previous = LasIoTest.fixture(3, "las");
        Path target = Files.copy(previous, temp.resolve("old.las"));
        var opens = new AtomicInteger();
        try {
            var error = assertThrows(IOException.class, () -> pipeline(input, HAG, las(target))
                    .run(2, true, (path, size) -> {
                        var source = Pipeline.openSequential(path, size);
                        if (opens.incrementAndGet() == 1) {
                            return source;
                        }
                        return new Pipeline.BatchInput(source.header(), source.data(), () -> {
                            PointBatch batch = source.reader().readBatch();
                            if (batch == null) {
                                if (!interrupted) {
                                    throw new IOException("second scan failed");
                                }
                                Thread.currentThread().interrupt();
                            }
                            return batch;
                        }, source.finished(), source);
                    }, Pipeline::publishOutput));
            if (interrupted) {
                assertInstanceOf(InterruptedIOException.class, error);
            } else {
                assertTrue(error.getMessage().contains("second scan failed"), error::getMessage);
            }
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, opens.get());
        assertEquals(-1, Files.mismatch(previous, target));
        assertNoPartFiles();
    }

    @ParameterizedTest
    @ValueSource(strings = {",\"max_triangle_edge_length\":0", ",\"max_triangle_edge_length\":1e400",
            ",\"class\":-1", ",\"class\":256", ",\"nodata_hag\":\"-9999\"", ",\"allow_extrapolation\":true"})
    void rejectsInvalidOptionsBeforeReadingInput(String options) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> pipeline(temp.resolve("missing.las"), hag(options), SINK).run(2, false));
        assertTrue(error.getMessage().contains("Stage 2 (filters.hag_tin)"), error::getMessage);
    }

    @Test
    void rejectsOtherHagAndVoxelCombinationsAndAnEarlyHeightReference() {
        Path input = temp.resolve("missing.las");
        String dem = "{\"type\":\"filters.hag_dem\",\"raster\":\"missing.tif\"}";
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, HAG, HAG, SINK));
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, HAG, dem, SINK));
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, dem, HAG, SINK));
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, VOXEL, HAG, SINK));
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, HAG, VOXEL, SINK));
        var error = assertThrows(IllegalArgumentException.class, () -> pipeline(input, STATS, HAG, SINK).run(2, false));
        assertTrue(error.getMessage().contains("HeightAboveGround"), error::getMessage);
    }

    private record Point(int x, int y, int z, int classification, boolean withheld) {
        Point(int x, int y, int z, int classification) {
            this(x, y, z, classification, false);
        }
    }

    private Path points(double scaleX, double scaleY, double scaleZ, Point... points) throws IOException {
        var template = LasIoTest.bytes(LasIoTest.fixture(8, "las"));
        int start = template.getInt(96);
        int width = template.getChar(105);
        int oldEvlr = Math.toIntExact(template.getLong(235));
        int newEvlr = start + points.length * width;
        var bytes = ByteBuffer.allocate(newEvlr + template.capacity() - oldEvlr).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(0, template.array(), 0, start);
        bytes.put(newEvlr, template.array(), oldEvlr, template.capacity() - oldEvlr);
        bytes.putDouble(131, scaleX).putDouble(139, scaleY).putDouble(147, scaleZ);
        bytes.putDouble(155, 2594100).putDouble(163, 1227600).putDouble(171, 700.1250000001);
        bytes.putLong(235, newEvlr).putLong(247, points.length);
        for (int i = 0; i < 15; i++) {
            bytes.putLong(255 + i * Long.BYTES, i == 0 ? points.length : 0);
        }
        for (int i = 0; i < points.length; i++) {
            int offset = start + i * width;
            int exemplar = start + i % Math.toIntExact(template.getLong(247)) * width;
            bytes.put(offset, template.array(), exemplar, width);
            Point point = points[i];
            bytes.putInt(offset, point.x()).putInt(offset + 4, point.y()).putInt(offset + 8, point.z());
            bytes.putChar(offset + 12, (char) (i + 1)).put(offset + 14, (byte) 0x11);
            bytes.put(offset + 15, (byte) (point.withheld() ? 4 : 0));
            bytes.put(offset + 16, (byte) point.classification());
        }
        return Files.write(temp.resolve("input.las"), bytes.array());
    }

    private static void assertSupport(Pipeline.Result result, int ground, int unique, long unsupported) {
        JsonObject support = Pipeline.JSON.toJsonTree(result).getAsJsonObject().getAsJsonObject("hagTin");
        assertNotNull(support);
        assertEquals(ground, support.get("groundPoints").getAsInt());
        assertEquals(unique, support.get("uniqueGroundPoints").getAsInt());
        assertEquals(unsupported, support.get("pointsWithoutSupport").getAsLong());
    }

    private static void assertHagRecords(Path input, Path output, double tolerance, double[] heights, int... rows)
            throws IOException {
        var before = LasIoTest.bytes(input);
        var after = LasIoTest.bytes(output);
        int sourceWidth = before.getChar(105);
        int targetWidth = after.getChar(105);
        assertEquals(sourceWidth + Double.BYTES, targetWidth);
        assertEquals(rows.length, after.getLong(247));
        for (int i = 0; i < rows.length; i++) {
            int from = before.getInt(96) + rows[i] * sourceWidth;
            int to = after.getInt(96) + i * targetWidth;
            assertArrayEquals(Arrays.copyOfRange(before.array(), from, from + sourceWidth),
                    Arrays.copyOfRange(after.array(), to, to + sourceWidth));
            assertEquals(heights[i], after.getDouble(to + sourceWidth), tolerance, "HAG at record " + rows[i]);
        }
    }

    private void assertNoPartFiles() throws IOException {
        try (var files = Files.list(temp)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private static String hag(String options) {
        return "{\"type\":\"filters.hag_tin\"" + options + "}";
    }

    private static String las(Path target) {
        return """
                {"type":"writers.las","filename":%s,"forward":"all","extra_dims":"HeightAboveGround=double"}
                """.formatted(Pipeline.JSON.toJson(target.toString()));
    }

    private static String config(Path input, String... stages) {
        return "[" + Pipeline.JSON.toJson(input.toString()) + "," + String.join(",", stages) + "]";
    }

    private static Pipeline pipeline(Path input, String... stages) {
        return Pipeline.parse(new StringReader(config(input, stages)));
    }
}
