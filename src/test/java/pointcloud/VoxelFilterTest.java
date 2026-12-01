package pointcloud;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VoxelFilterTest {
    private static final String VOXEL = """
            {"type":"filters.voxelcenternearestneighbor"}
            """;
    private static final String SINK = """
            {"type":"writers.null"}
            """;

    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void retainsOriginalWinnerRecordsInFileOrderAtVoxelBoundaries(int axis) throws IOException {
        // Cell zero starts at (-2, -2, -2). Points two and three straddle its centre equally.
        // Points zero and four lie exactly on the boundary of separate neighbouring cells.
        int[][] xyz = {{-8, -8, -8}, {-8, -8, -8}, {-7, -6, -6}, {-5, -6, -6}, {-8, -8, -8}};
        xyz[0][axis] = -4;
        xyz[4][(axis + 1) % 3] = -4;
        Path input = points(xyz);
        Path target = temp.resolve("selection.las");
        var pipeline = pipeline(input, VOXEL, las(target));
        var result = pipeline.run(2, false);
        assertEquals(5, result.pointsRead());
        assertEquals(3, result.pointsSelected());
        assertEquals(3, result.pointsWritten());
        assertRecords(input, target, 0, 2, 4);
        byte[] first = Files.readAllBytes(target);
        assertEquals(result, pipeline.run(1, true));
        assertArrayEquals(first, Files.readAllBytes(target));
    }

    @Test
    void anchorsCellsAfterCropEvenWhenHeaderBoundsAreStale() throws IOException {
        Path input = points(new int[][]{{-9, -8, -8}, {-8, -8, -8}, {-6, -6, -6}, {-5, -6, -6}, {-4, -8, -8}});
        Path target = temp.resolve("crop.las");
        var result = pipeline(input, """
                {"type":"filters.crop","bounds":"([-2,0],[-2,0])"}
                """, VOXEL, las(target)).run(3, false);
        assertEquals(5, result.pointsRead());
        assertEquals(2, result.pointsWritten());
        assertRecords(input, target, 2, 4);
    }

    @Test
    void writesAValidEmptySelection() throws IOException {
        Path input = LasIoTest.fixture(8, "las");
        Path target = temp.resolve("empty.las");
        var result = pipeline(input, """
                {"type":"filters.expression","expression":"Intensity < 0"}
                """, VOXEL, """
                {"type":"filters.stats","dimensions":"X"}
                """, las(target)).run(2, false);
        assertEquals(5, result.pointsRead());
        assertEquals(0, result.pointsSelected());
        assertEquals(0, result.pointsWritten());
        assertEquals(0, result.statistics().getFirst().dimensions().getFirst().count());
        try (var reader = new LasReader(target, 2)) {
            assertEquals(0, reader.header().pointCount());
            assertNull(reader.readBatch());
            assertTrue(reader.finished());
        }
        assertRecords(input, target);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1e400", "\"1\"", "true", "null"})
    void rejectsInvalidCellBeforeOpeningInput(String cell) {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> pipeline(temp.resolve("missing.las"), voxel(cell), SINK).run(2, false))
                .getMessage().contains("Stage 2 (filters.voxelcenternearestneighbor)"));
    }

    @Test
    void rejectsMultipleVoxelStages() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> pipeline(temp.resolve("missing.las"), VOXEL, VOXEL, SINK).run(2, false))
                .getMessage().contains("Stage 3 (filters.voxelcenternearestneighbor)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e-20", "1e200"})
    void rejectsAnUnrepresentableIndexOrDistance(String cell) throws IOException {
        Path target = temp.resolve("range.las");
        var error = assertThrows(IOException.class, () -> pipeline(LasIoTest.fixture(3, "las"), voxel(cell),
                las(target)).run(2, false));
        assertTrue(error.getMessage().contains("filters.voxelcenternearestneighbor"), error::getMessage);
        assertFalse(Files.exists(target));
        assertNoPartFiles();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void secondScanFailureOrCancellationPreservesExistingOutput(boolean cancel) throws IOException {
        Path input = LasIoTest.fixture(3, "las");
        Path target = Files.copy(LasIoTest.fixture(8, "las"), temp.resolve("prior.las"));
        var opens = new AtomicInteger();
        try {
            var error = assertThrows(IOException.class, () -> pipeline(input, VOXEL, las(target))
                    .run(2, true, (path, size) -> {
                        var source = Pipeline.openSequential(path, size);
                        if (opens.incrementAndGet() == 1) {
                            return source;
                        }
                        return new Pipeline.BatchInput(source.header(), source.channel(), () -> {
                            PointBatch batch = source.reader().readBatch();
                            if (batch == null) {
                                if (cancel) {
                                    Thread.currentThread().interrupt();
                                } else {
                                    throw new IOException("second scan failed");
                                }
                            }
                            return batch;
                        }, source.finished(), source);
                    }, Pipeline::publishOutput));
            if (cancel) {
                assertInstanceOf(InterruptedIOException.class, error);
            } else {
                assertTrue(error.getMessage().contains("second scan failed"), error::getMessage);
            }
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, opens.get());
        assertEquals(-1, Files.mismatch(LasIoTest.fixture(8, "las"), target));
        assertNoPartFiles();
    }

    @Test
    void rejectsInputChangedAfterTheFirstScan() throws IOException {
        Path input = Files.copy(LasIoTest.fixture(3, "las"), temp.resolve("modified.las"));
        Path target = temp.resolve("selection.las");
        var opened = new AtomicInteger();
        FileTime changed = FileTime.fromMillis(Files.getLastModifiedTime(input).toMillis() - 10_000);
        var error = assertThrows(IOException.class, () -> pipeline(input, VOXEL, las(target))
                .run(2, false, (path, size) -> {
                    var source = Pipeline.openSequential(path, size);
                    if (opened.incrementAndGet() != 1) {
                        return source;
                    }
                    return new Pipeline.BatchInput(source.header(), source.channel(), () -> {
                        PointBatch batch = source.reader().readBatch();
                        if (batch == null) {
                            Files.setLastModifiedTime(path, changed);
                        }
                        return batch;
                    }, source.finished(), source);
                }, Pipeline::publishOutput));
        assertTrue(error.getMessage().contains("filters.voxelcenternearestneighbor"), error::getMessage);
        assertFalse(Files.exists(target));
        assertNoPartFiles();
    }

    @Test
    void cancellationBeforePublicationPreservesExistingLas() throws IOException {
        Path previous = LasIoTest.fixture(8, "las");
        Path target = Files.copy(previous, temp.resolve("prior.las"));
        var pipeline = pipeline(LasIoTest.fixture(3, "las"), VOXEL, las(target));
        try {
            assertThrows(InterruptedIOException.class, () -> pipeline.run(2, true, Pipeline::openSequential,
                    (result, finish) -> {
                        assertTrue(result.pointsWritten() > 0);
                        assertEquals(-1, Files.mismatch(previous, target));
                        Thread.currentThread().interrupt();
                        finish.finish();
                    }));
        } finally {
            Thread.interrupted();
        }
        assertEquals(-1, Files.mismatch(previous, target));
        assertNoPartFiles();
    }

    private Path points(int[][] xyz) throws IOException {
        var las = LasIoTest.bytes(LasIoTest.fixture(8, "las"));
        las.putDouble(131, .25).putDouble(139, .25).putDouble(147, .25);
        las.putDouble(155, 0).putDouble(163, 0).putDouble(171, 0);
        int start = las.getInt(96);
        int width = las.getChar(105);
        for (int i = 0; i < xyz.length; i++) {
            int offset = start + i * width;
            las.putInt(offset, xyz[i][0]).putInt(offset + 4, xyz[i][1]).putInt(offset + 8, xyz[i][2]);
        }
        return Files.write(temp.resolve("points.las"), las.array());
    }

    private static void assertRecords(Path input, Path target, int... retained) throws IOException {
        var source = LasIoTest.bytes(input);
        var selected = LasIoTest.bytes(target);
        int width = source.getChar(105);
        int inputStart = source.getInt(96);
        int targetStart = selected.getInt(96);
        assertEquals(width, selected.getChar(105));
        assertEquals(retained.length, selected.getLong(247));
        for (int i = 0; i < retained.length; i++) {
            int from = inputStart + retained[i] * width;
            int to = targetStart + i * width;
            assertArrayEquals(Arrays.copyOfRange(source.array(), from, from + width),
                    Arrays.copyOfRange(selected.array(), to, to + width));
        }
        assertArrayEquals(Arrays.copyOfRange(source.array(), source.getChar(94), inputStart),
                Arrays.copyOfRange(selected.array(), selected.getChar(94), targetStart));
        int inputEvlr = Math.toIntExact(source.getLong(235));
        int targetEvlr = Math.toIntExact(selected.getLong(235));
        assertEquals(targetStart + retained.length * width, targetEvlr);
        assertArrayEquals(Arrays.copyOfRange(source.array(), inputEvlr, source.capacity()),
                Arrays.copyOfRange(selected.array(), targetEvlr, selected.capacity()));
    }

    private void assertNoPartFiles() throws IOException {
        try (var files = Files.list(temp)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private static Pipeline pipeline(Path input, String... stages) {
        return Pipeline.parse(new StringReader("[" + Pipeline.JSON.toJson(input.toString())
                + "," + String.join(",", stages) + "]"));
    }

    private static String voxel(String cell) {
        return """
                {"type":"filters.voxelcenternearestneighbor","cell":%s}
                """.formatted(cell);
    }

    private static String las(Path output) {
        return """
                {"type":"writers.las","filename":%s,"forward":"all","extra_dims":"all"}
                """.formatted(Pipeline.JSON.toJson(output.toString()));
    }
}
