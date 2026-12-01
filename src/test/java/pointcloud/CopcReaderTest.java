package pointcloud;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CopcReaderTest {
    private static final Path SOURCE = Path.of("src/test/resources/las/multipage.copc.laz");
    private static final String LEFT = "([2594001,2594150],[1227500,1227501])";
    private static final String STATS = """
            {"type":"filters.stats","dimensions":"X,Z,Infrared"},
            """;
    private static final int FILE_POINTS = 1600;
    private static final int LEFT_POINTS = 119;
    private static final int ROOT_OFFSET_FIELD = 375 + 54 + 40;
    private static final int ENTRY_LENGTH = 32;
    private static final int CHUNK_OFFSET_FIELD = 16;
    private static final int POINT_COUNT_FIELD = 28;

    @TempDir Path temp;

    @Test
    void indexedCropReturnsTheSameRawRecordsAsFullScanInBothWorkerModes() throws IOException {
        Path expected = temp.resolve("full-crop.las");
        var baseline = run(lasReader(SOURCE), expected, crop(LEFT) + STATS);
        assertEquals(FILE_POINTS, baseline.pointsRead());
        assertEquals(LEFT_POINTS, baseline.pointsWritten());

        String metadataOne = null;
        for (int workers : List.of(1, 4)) {
            Path output = temp.resolve("crop-" + workers + ".las");
            Path metadata = temp.resolve("crop-" + workers + ".json");
            var cli = cli(copcReader(SOURCE, LEFT), output, metadata, STATS, workers, false);
            assertEquals(0, cli.status(), cli.errors());
            assertTrue(cli.errors().contains("COPC bounds: chunks=2 points=874 bytes=3976"), cli.errors());
            assertEquals(-1, Files.mismatch(expected, output));

            String json = Files.readString(metadata);
            var result = Pipeline.JSON.fromJson(json, Pipeline.Result.class);
            assertEquals(LEFT_POINTS, result.pointsRead());
            assertEquals(LEFT_POINTS, result.pointsSelected());
            assertEquals(LEFT_POINTS, result.pointsWritten());
            assertEquals(dimensions(baseline), dimensions(result));
            if (metadataOne == null) {
                metadataOne = json;
            } else {
                assertEquals(metadataOne, json);
            }
        }

        Path output = temp.resolve("crop-4.las");
        var las = LasIoTest.bytes(output);
        assertEquals(8, las.get(104));
        assertEquals(40, las.getChar(105));
        int offset = las.getInt(96);
        for (int point = 0; point < LEFT_POINTS; point++) {
            assertEquals(4321, las.getChar(offset + point * 40 + 36));
            assertEquals(256, las.getChar(offset + point * 40 + 38));
        }
        try (var channel = PositionalSource.file(FileChannel.open(output))) {
            var header = new LasHeader(channel);
            var vlrs = new ArrayList<String>();
            header.visitMetadata(channel, false, record -> vlrs.add(record.userId() + "/" + record.recordId()));
            header.visitMetadata(channel, true, record -> vlrs.add(record.userId() + "/" + record.recordId()));
            assertEquals(List.of("LASF_Projection/2112", "LASF_Spec/4"), vlrs.stream().sorted().toList());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ([2596000,2596000],[1227501,1227501])|1
            ([2596000,2596000],[1227501,1227501],[701,701])|1
            ([2596000,2596000],[1227501,1227501],[700,700])|0
            ([0,1],[0,1])|0
            """)
    void inclusiveBoundsAlsoPermitEmptyOutputs(String bounds, long count) throws IOException {
        Path expected = temp.resolve("full-crop.las");
        Path output = temp.resolve("indexed.las");
        assertEquals(count, run(lasReader(SOURCE), expected, crop(bounds)).pointsWritten());
        var result = run(copcReader(SOURCE, bounds), output, "");
        assertEquals(count, result.pointsRead());
        assertEquals(count, result.pointsWritten());
        assertEquals(-1, Files.mismatch(expected, output));
    }

    @Test
    void quantizedPointJustBeyondItsNodeIsStillEligible() throws IOException {
        var data = LasIoTest.bytes(SOURCE);
        int centerX = 375 + 54;
        // Model a point that was assigned to its node before being rounded to the LAS scale.
        data.putDouble(centerX, data.getDouble(centerX) - 0.005);
        Path input = Files.write(temp.resolve("quantized.copc.laz"), data.array());
        String corner = "([2596000,2596000],[1227501,1227501],[701,701])";
        Path expected = temp.resolve("expected.las");
        Path output = temp.resolve("indexed.las");
        assertEquals(1, run(lasReader(input), expected, crop(corner)).pointsWritten());
        assertEquals(1, run(copcReader(input, corner), output, "").pointsWritten());
        assertEquals(-1, Files.mismatch(expected, output));
    }

    @Test
    void omittedBoundsProducesTheFullFile() throws IOException {
        Path expected = temp.resolve("expected.las");
        Path output = temp.resolve("full.las");
        assertEquals(FILE_POINTS, run(lasReader(SOURCE), expected, "").pointsWritten());
        var result = run(copcReader(SOURCE, null), output, "");
        assertEquals(FILE_POINTS, result.pointsRead());
        assertEquals(FILE_POINTS, result.pointsWritten());
        assertEquals(-1, Files.mismatch(expected, output));
    }

    @Test
    void rawBoundsUseExactlyTheScaledLasRounding() throws IOException {
        var bytes = LasIoTest.bytes(LasIoTest.fixture(8, "las"));
        bytes.putDouble(131, 0.1).putDouble(155, -100.0);
        bytes.putDouble(139, 1).putDouble(163, 1e16);
        Path file = Files.write(temp.resolve("quantization.las"), bytes.array());
        try (var channel = FileChannel.open(file)) {
            var header = new LasHeader(channel);
            double x = header.coordinate(0, -17);
            var tied = new Bounds(x, x, 1e16, 1e16, 0, 0, false).raw(header);
            assertEquals(-17, tied.minX());
            assertEquals(-17, tied.maxX());
            assertEquals(-1, tied.minY());
            assertEquals(1, tied.maxY());
            assertEquals(Integer.MIN_VALUE, tied.minZ());
            assertEquals(Integer.MAX_VALUE, tied.maxZ());

            double max = header.coordinate(0, Integer.MAX_VALUE);
            var edge = new Bounds(max, max, 1e16, 1e16, 0, 0, false).raw(header);
            assertEquals(Integer.MAX_VALUE, edge.minX());
            assertEquals(Integer.MAX_VALUE, edge.maxX());
            var empty = new Bounds(Math.nextUp(x), Math.nextUp(x), 1e16, 1e16, 0, 0, false).raw(header);
            assertTrue(empty.minX() > empty.maxX());
        }
    }

    @Test
    void voxelPipelineKeepsStatisticsAndOrderAcrossBothReaderPasses() throws IOException {
        Path expected = temp.resolve("baseline-voxel.las");
        Path output = temp.resolve("indexed-voxel.las");
        String filters = STATS + """
                {"type":"filters.voxelcenternearestneighbor","cell":11},
                """ + STATS;
        var baseline = run(lasReader(SOURCE), expected, crop(LEFT) + filters);
        var result = run(copcReader(SOURCE, LEFT), output, filters);
        assertEquals(LEFT_POINTS, result.pointsRead());
        assertEquals(LEFT_POINTS, result.statistics().getFirst().dimensions().getFirst().count());
        assertTrue(baseline.pointsWritten() > 1 && baseline.pointsWritten() < LEFT_POINTS);
        assertEquals(baseline.pointsSelected(), result.pointsSelected());
        assertEquals(baseline.pointsWritten(), result.pointsWritten());
        assertEquals(dimensions(baseline), dimensions(result));
        assertEquals(-1, Files.mismatch(expected, output));
    }

    private enum HierarchyError { CYCLIC_PAGE, OUT_OF_RANGE_PAGE, WRONG_CHUNK_COUNT, MISPLACED_CHILD }

    @ParameterizedTest
    @EnumSource(HierarchyError.class)
    void invalidHierarchyFailsWithoutWritingOutput(HierarchyError error) throws IOException {
        var bytes = LasIoTest.bytes(SOURCE);
        int root = root(bytes);
        int child = Math.toIntExact(bytes.getLong(root + CHUNK_OFFSET_FIELD));
        switch (error) {
            case CYCLIC_PAGE -> bytes.putLong(root + CHUNK_OFFSET_FIELD, root);
            case OUT_OF_RANGE_PAGE -> bytes.putLong(root + CHUNK_OFFSET_FIELD, Long.MAX_VALUE);
            case WRONG_CHUNK_COUNT -> bytes.putInt(child + POINT_COUNT_FIELD, bytes.getInt(child + POINT_COUNT_FIELD) + 1);
            case MISPLACED_CHILD -> bytes.putInt(child + 4, 1);
        }

        Path input = Files.write(temp.resolve("bad-hierarchy.copc.laz"), bytes.array());
        Path target = temp.resolve("out.las");
        var failure = assertThrows(IOException.class, () -> run(copcReader(input, LEFT), target, ""));
        assertTrue(failure.getMessage().contains("Stage 1 (readers.copc)"), failure::getMessage);
        assertFalse(Files.exists(target));
        assertNoStagedFiles();
    }

    @Test
    void ordinaryLazIsRejectedByTheCopcStage() throws IOException {
        Path target = temp.resolve("out.las");
        var failure = assertThrows(IOException.class,
                () -> run(copcReader(LasIoTest.fixture(8, "laz"), LEFT), target, ""));
        assertTrue(failure.getMessage().contains("Stage 1 (readers.copc)"), failure::getMessage);
        assertFalse(Files.exists(target));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void damagedUnselectedChunkIsSkipped(int workers) throws IOException {
        Path expected = temp.resolve("clean.las");
        assertEquals(LEFT_POINTS, run(lasReader(SOURCE), expected, crop(LEFT)).pointsWritten());

        Path input = damagedChunk("skipped.copc.laz", 2);
        Path output = temp.resolve("selected.las");
        var cli = cli(copcReader(input, LEFT), output, temp.resolve("selected.json"), "", workers, false);
        assertEquals(0, cli.status(), cli.errors());
        assertEquals(-1, Files.mismatch(expected, output));
        assertThrows(IOException.class, () -> run(lasReader(input), temp.resolve("full.las"), ""));
        assertNoStagedFiles();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void failureInLaterSelectedChunkPreservesLasAndJson(int workers) throws IOException {
        Path input = damagedChunk("selected.copc.laz", 1);
        Path target = Files.copy(LasIoTest.fixture(8, "las"), temp.resolve("existing.las"));
        Path metadata = Files.writeString(temp.resolve("existing.json"), "previous metadata");
        var cli = cli(copcReader(input, LEFT), target, metadata, "", workers, true);
        assertEquals(2, cli.status(), cli.errors());
        assertTrue(cli.errors().contains("Stage 1 (readers.copc)"), cli.errors());
        assertTrue(cli.errors().contains("invalid layered chunk point count"), cli.errors());
        assertEquals(-1, Files.mismatch(LasIoTest.fixture(8, "las"), target));
        assertEquals("previous metadata", Files.readString(metadata));
        assertNoStagedFiles();
    }

    @Test
    void cancellationBeforeCopcPublicationPreservesExistingLas() throws IOException {
        Path previous = LasIoTest.fixture(8, "las");
        Path target = Files.copy(previous, temp.resolve("existing.las"));
        var pipeline = Pipeline.parse(new StringReader(config(copcReader(SOURCE, LEFT), target, "")));
        try {
            assertThrows(InterruptedIOException.class, () -> pipeline.run(7, true, Pipeline::openSequential,
                    (result, finish) -> {
                        assertEquals(LEFT_POINTS, result.pointsWritten());
                        assertEquals(-1, Files.mismatch(previous, target));
                        Thread.currentThread().interrupt();
                        finish.finish();
                    }));
        } finally {
            Thread.interrupted();
        }
        assertEquals(-1, Files.mismatch(previous, target));
        assertNoStagedFiles();
    }

    private static int root(ByteBuffer data) {
        return Math.toIntExact(data.getLong(ROOT_OFFSET_FIELD));
    }

    private Path damagedChunk(String filename, int rootEntry) throws IOException {
        var data = LasIoTest.bytes(SOURCE);
        int node = root(data) + rootEntry * ENTRY_LENGTH;
        int chunk = Math.toIntExact(data.getLong(node + CHUNK_OFFSET_FIELD));
        // A layered chunk starts with one raw record then its declared point count.
        data.putInt(chunk + data.getChar(105), 0);
        return Files.write(temp.resolve(filename), data.array());
    }

    private static List<List<Pipeline.Statistics>> dimensions(Pipeline.Result result) {
        return result.statistics().stream().map(Pipeline.StageStatistics::dimensions).toList();
    }

    private void assertNoStagedFiles() throws IOException {
        try (var files = Files.list(temp)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private CliResult cli(String reader, Path target, Path metadata, String filters, int workers, boolean overwrite)
            throws IOException {
        Path pipeline = Files.writeString(temp.resolve("config.json"), config(reader, target, filters));
        var args = new ArrayList<>(List.of("--diagnostics", "pipeline", pipeline.toString(), "--metadata",
                metadata.toString(), "--laz-workers", Integer.toString(workers), "--batch-size", "7"));
        if (overwrite) {
            args.add("--overwrite");
        }
        var errors = new ByteArrayOutputStream();
        int status = Main.run(args.toArray(String[]::new), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(errors));
        return new CliResult(status, errors.toString());
    }

    private record CliResult(int status, String errors) {}

    private static Pipeline.Result run(String reader, Path target, String filters) throws IOException {
        return Pipeline.parse(new StringReader(config(reader, target, filters))).run(7, false);
    }

    private static String config(String reader, Path target, String filters) {
        return """
                [%s,%s{"type":"writers.las","filename":%s,"forward":"all","extra_dims":"all"}]
                """.formatted(reader, filters, quote(target.toString()));
    }

    private static String lasReader(Path input) {
        return "{\"type\":\"readers.las\",\"filename\":" + quote(input.toString()) + "}";
    }

    private static String copcReader(Path input, String bounds) {
        return "{\"type\":\"readers.copc\",\"filename\":" + quote(input.toString())
                + (bounds == null ? "" : ",\"bounds\":" + quote(bounds)) + "}";
    }

    private static String crop(String bounds) {
        return "{\"type\":\"filters.crop\",\"bounds\":" + quote(bounds) + "},";
    }

    private static String quote(String value) {
        return Pipeline.JSON.toJson(value);
    }
}
