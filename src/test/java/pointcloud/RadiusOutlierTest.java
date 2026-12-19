package pointcloud;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RadiusOutlierTest {
    private static final String RADIUS = radius("");
    private static final String SINK = "{\"type\":\"writers.null\"}";
    private static final String STATS = "{\"type\":\"filters.stats\",\"dimensions\":\"Outlier\"}";
    private static final double[] UNIT_SCALE = {1, 1, 1};
    private static final double[] LOCAL_OFFSET = {2594100, 1227600, 700};
    private static final int DESCRIPTOR_BYTES = 192;

    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(ints = {3, 8})
    void radiusIsStrictInThreeDimensionsAndPreservesOriginalRecords(int format) throws IOException {
        Path input = points(format, new double[]{.5, .25, .125}, LOCAL_OFFSET,
                new Point(-2, 0, 0), new Point(0, 0, 0), new Point(0, 0, 0), new Point(0, 0, 0),
                new Point(0, 0, 8), new Point(0, 0, 7), new Point(33, -5, 11));
        Path target = temp.resolve("marked.las");
        var result = pipeline(input, RADIUS, STATS, las(target, "Outlier=uint8")).run(2, false);
        assertEquals(7, result.pointsRead());
        assertEquals(7, result.pointsWritten());
        assertCounts(result, 7, 3);
        var stats = result.statistics().getFirst().dimensions().getFirst();
        assertEquals("Outlier", stats.name());
        assertEquals(3.0 / 7, stats.average(), 1e-15);
        assertRecords(input, target, new int[]{1, 0, 0, 0, 1, 0, 1}, 0, 1, 2, 3, 4, 5, 6);

        var original = LasIoTest.bytes(input);
        var written = LasIoTest.bytes(target);
        assertEquals(format == 8 ? 4 : 2, written.get(25));
        byte[] oldDescriptors = descriptors(original);
        byte[] newDescriptors = descriptors(written);
        assertEquals(oldDescriptors.length + DESCRIPTOR_BYTES, newDescriptors.length);
        assertArrayEquals(oldDescriptors, Arrays.copyOf(newDescriptors, oldDescriptors.length));
        assertEquals(1, newDescriptors[oldDescriptors.length + 2]);
        assertEquals(0, newDescriptors[oldDescriptors.length + 3]);
        assertEquals("Outlier", new String(newDescriptors, oldDescriptors.length + 4, 7,
                StandardCharsets.US_ASCII));
        if (format == 8) {
            assertEquals(written.getInt(96) + 7L * written.getChar(105), written.getLong(235));
            assertArrayEquals(Arrays.copyOfRange(original.array(), Math.toIntExact(original.getLong(235)),
                            original.capacity()),
                    Arrays.copyOfRange(written.array(), Math.toIntExact(written.getLong(235)), written.capacity()));
        }

        Path forwarded = temp.resolve("forwarded.las");
        var copy = pipeline(target, las(forwarded, "all")).run(3, false);
        assertEquals(-1, Files.mismatch(target, forwarded));
        assertFalse(Pipeline.JSON.toJsonTree(copy).getAsJsonObject().has("outlier"));
    }

    @Test
    void matchesCompleteSearchWithUnequalScalesAndLargeOffsets() throws IOException {
        var random = new Random(258);
        double[] scale = {.125, .25, .5};
        Point[] cloud = new Point[320];
        for (int i = 0; i < cloud.length; i++) {
            int anchor = switch (i % 4) {
                case 0 -> Integer.MIN_VALUE + 19;
                case 1 -> Integer.MAX_VALUE - 19;
                default -> 0;
            };
            cloud[i] = new Point(anchor + random.nextInt(-16, 17), random.nextInt(-12, 13),
                    random.nextInt(-12, 13));
        }
        double radius = 1.25;
        int minK = 4;
        int[] expected = new int[cloud.length];
        for (int i = 0; i < cloud.length; i++) {
            int count = 0;
            for (int j = 0; j < cloud.length; j++) {
                Point a = cloud[i];
                Point b = cloud[j];
                double dx = ((long) a.x - b.x) * scale[0];
                double dy = ((long) a.y - b.y) * scale[1];
                double dz = ((long) a.z - b.z) * scale[2];
                if (i != j && Math.hypot(Math.hypot(dx, dy), dz) < radius) {
                    count++;
                }
            }
            expected[i] = count < minK ? 1 : 0;
        }
        Path input = points(3, scale, new double[]{2e16, -2e16, 1e16}, cloud);
        Path target = temp.resolve("brute-force.las");
        var result = pipeline(input, radius(",\"radius\":1.25,\"min_k\":4"), las(target, "Outlier=uint8"))
                .run(13, false);
        int marked = Arrays.stream(expected).sum();
        assertTrue(marked > 0 && marked < cloud.length);
        assertCounts(result, cloud.length, marked);
        assertRecords(input, target, expected, java.util.stream.IntStream.range(0, cloud.length).toArray());
    }

    @ParameterizedTest
    @ValueSource(doubles = {1e-200, 1e200})
    void radiusCanBeComparedWhenSquaringItUnderflowsOrOverflows(double scale) throws IOException {
        Path input = points(3, new double[]{scale, scale, scale}, new double[3],
                new Point(0, 0, 0), new Point(1, 0, 0), new Point(3, 0, 0));
        Path target = temp.resolve("extreme.las");
        var result = pipeline(input, radius(",\"radius\":" + (2 * scale) + ",\"min_k\":1"),
                las(target, "Outlier=uint8")).run(1, false);
        assertCounts(result, 3, 1);
        assertRecords(input, target, new int[]{0, 0, 1}, 0, 1, 2);
    }

    @Test
    void prefixIsReplayedAndOnlyItsPointsCanSupportTheNeighborhood() throws IOException {
        Path input = points(3, new double[]{.25, .25, .25}, LOCAL_OFFSET,
                new Point(0, 0, 0), new Point(100, 0, 0), new Point(1, 0, 0), new Point(101, 0, 0),
                new Point(2, 0, 0), new Point(102, 0, 0), new Point(100, 0, 0), new Point(103, 0, 0),
                new Point(200, 0, 0));
        Path target = temp.resolve("filtered.las");
        var result = pipeline(input, "{\"type\":\"filters.stats\",\"dimensions\":\"Intensity\"}",
                "{\"type\":\"filters.decimation\",\"step\":2}", RADIUS, STATS,
                expression("Outlier == 0"), las(target, "Outlier=uint8")).run(2, false);
        assertEquals(9, result.pointsRead());
        assertEquals(3, result.pointsSelected());
        assertEquals(3, result.pointsWritten());
        assertEquals(9, result.statistics().getFirst().dimensions().getFirst().count());
        assertEquals(5, result.statistics().getLast().dimensions().getFirst().count());
        assertEquals(.4, result.statistics().getLast().dimensions().getFirst().average(), 1e-15);
        assertCounts(result, 5, 2);
        assertRecords(input, target, new int[]{0, 0, 0}, 0, 2, 4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void combinesWithHeightAboveGroundFromDem(boolean demFirst) throws IOException {
        Path input = withLv95(points(3, new double[]{.25, .25, .25}, LOCAL_OFFSET,
                new Point(2, 2, 0), new Point(2, 2, 4), new Point(3, 2, 4), new Point(4, 2, 4)));
        Path dem = temp.resolve("dem.tif");
        try (var source = Pipeline.openSequential(input, 2);
             var writer = new GeoTiffOutput(input, dem, false, source.header(), source.data())) {
            writer.prepare(LOCAL_OFFSET[0], LOCAL_OFFSET[1], 1, 2, 2,
                    new double[][]{{700, 700, 700, 700}}, List.of(writer.valueBand("elevation", Dimension.Z)), true,
                    -9999, false);
            writer.finish();
        }
        String demFilter = "{\"type\":\"filters.hag_dem\",\"zero_ground\":false,\"raster\":"
                + Pipeline.JSON.toJson(dem.toString()) + "}";
        String query = expression("HeightAboveGround > 0");
        String stage = radius(",\"radius\":0.7");
        Path target = temp.resolve("with-dem.las");
        String output = las(target, "Outlier=uint8");
        var result = (demFirst ? pipeline(input, demFilter, query, stage, output)
                : pipeline(input, stage, demFilter, query, output)).run(2, false);
        assertEquals(4, result.pointsRead());
        assertCounts(result, demFirst ? 3 : 4, demFirst ? 0 : 1);
        assertRecords(input, target, new int[]{0, 0, 0}, 1, 2, 3);
    }

    @Test
    void supportsBothEmptyAndFullyMarkedSelections() throws IOException {
        Path input = points(3, UNIT_SCALE, LOCAL_OFFSET, new Point(0, 0, 0), new Point(4, 0, 0));
        var result = pipeline(input, expression("Intensity > 9999"), RADIUS, SINK).run(1, false);
        assertEquals(2, result.pointsRead());
        assertCounts(result, 0, 0);
        Path target = temp.resolve("all-marked.las");
        assertCounts(pipeline(input, RADIUS, las(target, "Outlier=uint8")).run(1, false), 2, 2);
        assertRecords(input, target, new int[]{1, 1}, 0, 1);
        assertCounts(pipeline(input, radius(",\"min_k\":0"), SINK).run(1, false), 2, 0);
        Path empty = points(3, UNIT_SCALE, LOCAL_OFFSET);
        var noPoints = pipeline(empty, RADIUS, SINK).run(1, false);
        assertEquals(0, noPoints.pointsRead());
        assertCounts(noPoints, 0, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"coordinate", "read", "cancel", "revision"})
    void replayFailurePreservesExistingOutput(String fault) throws IOException {
        Path input = points(3, UNIT_SCALE, LOCAL_OFFSET,
                new Point(0, 0, 0), new Point(0, 0, 0), new Point(8, 0, 0));
        Path previous = LasIoTest.fixture(3, "las");
        Path target = Files.copy(previous, temp.resolve("previous.las"));
        var opens = new AtomicInteger();
        var replayBatches = new AtomicInteger();
        var publishCalls = new AtomicInteger();
        try {
            var failure = assertThrows(IOException.class,
                    () -> pipeline(input, RADIUS, las(target, "Outlier=uint8")).run(2, true, (path, size) -> {
                        var source = Pipeline.openSequential(path, size);
                        if (opens.incrementAndGet() == 1) {
                            return source;
                        }
                        return new Pipeline.BatchInput(source.header(), source.data(), () -> {
                            PointBatch batch = source.reader().readBatch();
                            if (replayBatches.incrementAndGet() == 2) {
                                switch (fault) {
                                    case "coordinate" -> batch.records.putInt(0, 9);
                                    case "read" -> throw new IOException("second scan failed");
                                    case "cancel" -> Thread.currentThread().interrupt();
                                    case "revision" -> Files.setLastModifiedTime(path,
                                            FileTime.fromMillis(Files.getLastModifiedTime(path).toMillis() - 10_000));
                                    default -> throw new AssertionError(fault);
                                }
                            }
                            return batch;
                        }, source.finished(), source);
                    }, (metadata, finish) -> {
                        publishCalls.incrementAndGet();
                        Pipeline.publishOutput(metadata, finish);
                    }));
            if (fault.equals("cancel")) {
                assertInstanceOf(InterruptedIOException.class, failure);
            }
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, opens.get());
        assertEquals(0, publishCalls.get());
        assertEquals(-1, Files.mismatch(previous, target));
        try (var files = Files.list(temp)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {",\"radius\":0", ",\"radius\":1e400", ",\"min_k\":-1", ",\"min_k\":2.5",
            ",\"min_k\":2147483648", ",\"class\":7"})
    void invalidOptionsAreRejectedBeforeSourceOpen(String options) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> pipeline(temp.resolve("missing.las"), radius(options), SINK).run(2, false));
        assertTrue(error.getMessage().contains("filters.radius_outlier"), error::getMessage);
    }

    @Test
    void rejectsIncompatibleStagesAndEarlyOutlierReferences() {
        Path input = temp.resolve("missing.las");
        String voxel = "{\"type\":\"filters.voxelcenternearestneighbor\"}";
        String tin = "{\"type\":\"filters.hag_tin\"}";
        assertThrows(IllegalArgumentException.class, () -> pipeline(input, RADIUS, RADIUS, SINK));
        for (String other : List.of(voxel, tin)) {
            assertThrows(IllegalArgumentException.class, () -> pipeline(input, RADIUS, other, SINK));
            assertThrows(IllegalArgumentException.class, () -> pipeline(input, other, RADIUS, SINK));
        }
        var error = assertThrows(IllegalArgumentException.class,
                () -> pipeline(input, STATS, RADIUS, SINK).run(2, false));
        assertTrue(error.getMessage().contains("Outlier"), error::getMessage);
        assertThrows(IllegalArgumentException.class,
                () -> pipeline(input, las(temp.resolve("early.las"), "Outlier=uint8")));
    }

    @Test
    void refusesASecondOutlierDescriptorBeforePublication() throws IOException {
        Path input = points(8, UNIT_SCALE, LOCAL_OFFSET, new Point(1, 2, 3));
        Path marked = temp.resolve("first.las");
        pipeline(input, RADIUS, las(marked, "Outlier=uint8")).run(2, false);
        Path destination = temp.resolve("duplicate.las");
        var error = assertThrows(IOException.class,
                () -> pipeline(marked, RADIUS, las(destination, "Outlier=uint8")).run(2, false));
        assertTrue(error.getMessage().contains("Outlier"), error::getMessage);
        assertFalse(Files.exists(destination));
    }

    private record Point(int x, int y, int z) {}

    private Path points(int format, double[] scales, double[] offsets, Point... points) throws IOException {
        var template = LasIoTest.bytes(LasIoTest.fixture(format, "las"));
        int start = template.getInt(96);
        int width = template.getChar(105);
        boolean modern = format >= 6;
        int oldCount = modern ? Math.toIntExact(template.getLong(247)) : template.getInt(107);
        int oldEnd = start + oldCount * width;
        int newEnd = start + points.length * width;
        var bytes = ByteBuffer.allocate(newEnd + template.capacity() - oldEnd).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(0, template.array(), 0, start);
        bytes.put(newEnd, template.array(), oldEnd, template.capacity() - oldEnd);
        for (int axis = 0; axis < 3; axis++) {
            bytes.putDouble(131 + axis * Double.BYTES, scales[axis]);
            bytes.putDouble(155 + axis * Double.BYTES, offsets[axis]);
        }
        if (modern) {
            if (template.getInt(243) != 0) {
                bytes.putLong(235, newEnd);
            }
            bytes.putLong(247, points.length);
        } else {
            bytes.putInt(107, points.length);
        }
        for (int i = 0; i < points.length; i++) {
            int offset = start + i * width;
            bytes.put(offset, template.array(), start + (i % oldCount) * width, width);
            Point point = points[i];
            bytes.putInt(offset, point.x).putInt(offset + 4, point.y).putInt(offset + 8, point.z);
            bytes.putChar(offset + 12, (char) (i + 1));
        }
        return Files.write(temp.resolve("input.las"), bytes.array());
    }

    private static byte[] descriptors(ByteBuffer las) {
        int offset = las.getChar(94);
        for (int i = 0; i < las.getInt(100); i++) {
            int count = las.getChar(offset + 20);
            if (las.getChar(offset + 18) == 4
                    && new String(las.array(), offset + 2, 16, StandardCharsets.US_ASCII).trim().equals("LASF_Spec")) {
                return Arrays.copyOfRange(las.array(), offset + 54, offset + 54 + count);
            }
            offset += 54 + count;
        }
        return new byte[0];
    }

    private Path withLv95(Path input) throws IOException {
        var las = LasIoTest.bytes(input);
        var vlr = ByteBuffer.allocate(54 + 24).order(ByteOrder.LITTLE_ENDIAN);
        vlr.position(2).put("LASF_Projection".getBytes(StandardCharsets.US_ASCII));
        vlr.putChar(18, (char) 34735).putChar(20, (char) 24).position(54);
        for (int value : new int[]{1, 1, 0, 2, 1024, 0, 1, 1, 3072, 0, 1, 2056}) {
            vlr.putChar((char) value);
        }
        int start = las.getInt(96);
        las.putInt(96, start + vlr.capacity()).putInt(100, las.getInt(100) + 1);
        byte[] withCrs = ByteBuffer.allocate(las.capacity() + vlr.capacity())
                .put(las.array(), 0, start).put(vlr.array()).put(las.array(), start, las.capacity() - start).array();
        return Files.write(temp.resolve("input-lv95.las"), withCrs);
    }

    private static void assertRecords(Path input, Path output, int[] marks, int... rows) throws IOException {
        var before = LasIoTest.bytes(input);
        var after = LasIoTest.bytes(output);
        int stride = before.getChar(105);
        assertEquals(stride + 1, after.getChar(105));
        assertEquals(rows.length, after.get(25) == 4 ? after.getLong(247) : after.getInt(107));
        for (int i = 0; i < rows.length; i++) {
            int from = before.getInt(96) + rows[i] * stride;
            int to = after.getInt(96) + i * (stride + 1);
            assertArrayEquals(Arrays.copyOfRange(before.array(), from, from + stride),
                    Arrays.copyOfRange(after.array(), to, to + stride));
            assertEquals(marks[i], after.get(to + stride), "Outlier at original record " + rows[i]);
        }
    }

    private static void assertCounts(Pipeline.Result result, int evaluated, int marked) {
        var outlier = Pipeline.JSON.toJsonTree(result).getAsJsonObject().getAsJsonObject("outlier");
        assertNotNull(outlier);
        assertEquals(evaluated, outlier.get("pointsEvaluated").getAsInt());
        assertEquals(marked, outlier.get("pointsMarked").getAsInt());
    }

    private static String radius(String options) {
        return "{\"type\":\"filters.radius_outlier\"" + options + "}";
    }

    private static String expression(String filter) {
        return "{\"type\":\"filters.expression\",\"expression\":" + Pipeline.JSON.toJson(filter) + "}";
    }

    private static String las(Path target, String extras) {
        return """
                {"type":"writers.las","filename":%s,"forward":"all","extra_dims":%s}
                """.formatted(Pipeline.JSON.toJson(target.toString()), Pipeline.JSON.toJson(extras));
    }

    private static Pipeline pipeline(Path input, String... stages) {
        return Pipeline.parse(new StringReader("[" + Pipeline.JSON.toJson(input.toString()) + ","
                + String.join(",", stages) + "]"));
    }
}
