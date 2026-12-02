package pointcloud;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CrossSectionTest {
    private static final int EAST = 2_594_100;
    private static final int NORTH = 1_227_600;
    private static final double Z_OFFSET = 700.1250000001;
    private static final double Z_SCALE = 1e-9;
    private static final String HEADER = "station,offset,x,y,z,classification,intensity,return_number,number_of_returns";
    private static final String DIAGONAL = section(EAST, NORTH, EAST + 6, NORTH + 8, 10);
    private static final String REVERSE = section(EAST + 6, NORTH + 8, EAST, NORTH, 10);

    @TempDir Path temp;

    @Test
    void includesBothSidesAndEndCapsOfAngledLv95SectionAndPreservesLasRecords() throws IOException {
        Sample[] points = boundaryPoints();
        Path source = points(points);
        Path target = temp.resolve("section.las");
        int[] selected = {0, 2, 3, 5, 6, 8, 10, 11, 12};
        var result = pipeline(source, "{\"type\":\"filters.stats\",\"dimensions\":\"Z\"}", DIAGONAL,
                "{\"type\":\"filters.stats\",\"dimensions\":\"Z\"}", las(target)).run(2, false);

        assertEquals(points.length, result.pointsRead());
        assertEquals(selected.length, result.pointsSelected());
        assertEquals(selected.length, result.pointsWritten());
        assertEquals(points.length, result.statistics().getFirst().dimensions().getFirst().count());
        assertEquals(selected.length, result.statistics().getLast().dimensions().getFirst().count());
        assertOriginalRecordsAndMetadata(source, target, selected);

        Path reversed = temp.resolve("reverse.las");
        assertEquals(selected.length, pipeline(source, REVERSE, las(reversed)).run(7, false).pointsWritten());
        assertEquals(-1, Files.mismatch(target, reversed));
    }

    @Test
    void writesStationsSignedOffsetsAndOriginalPointValuesInInputOrder() throws IOException {
        Sample[] points = boundaryPoints();
        Path source = points(points);
        Path forward = temp.resolve("forward.csv");
        Path reverse = temp.resolve("reverse.csv");
        int[] selected = {0, 2, 3, 5, 6, 8, 10, 11, 12};
        double[] stations = {10, 0, 5, 10, 5, 10, 0, 0, 5};
        double[] offsets = {0, 5, 0, -5, -5, 5, -5, 0, 0};

        var result = pipeline(source, DIAGONAL, profile(forward)).run(2, false);
        assertEquals(points.length, result.pointsRead());
        assertEquals(selected.length, result.pointsSelected());
        assertEquals(selected.length, result.pointsWritten());
        assertEquals(result, pipeline(source, REVERSE, profile(reverse)).run(3, false));

        var rows = Files.readAllLines(forward);
        var reversed = Files.readAllLines(reverse);
        assertEquals(selected.length + 1, rows.size());
        assertEquals(rows.size(), reversed.size());
        assertEquals(HEADER, rows.getFirst());
        assertEquals(HEADER, reversed.getFirst());
        for (int i = 0; i < selected.length; i++) {
            int sourceIndex = selected[i];
            Sample point = points[sourceIndex];
            String[] fields = rows.get(i + 1).split(",", -1);
            String[] reverseFields = reversed.get(i + 1).split(",", -1);
            assertEquals(9, fields.length);
            assertEquals(9, reverseFields.length);
            assertEquals(stations[i], Double.parseDouble(fields[0]), 1e-13);
            assertEquals(offsets[i], Double.parseDouble(fields[1]), 1e-13);
            assertEquals(10 - stations[i], Double.parseDouble(reverseFields[0]), 1e-13);
            assertEquals(-offsets[i], Double.parseDouble(reverseFields[1]), 1e-13);
            assertArrayEquals(Arrays.copyOfRange(fields, 2, fields.length),
                    Arrays.copyOfRange(reverseFields, 2, reverseFields.length));
            assertEquals(EAST + point.x(), Double.parseDouble(fields[2]));
            assertEquals(NORTH + point.y(), Double.parseDouble(fields[3]));
            assertEquals(z(point.rawZ()), Double.parseDouble(fields[4]));
            assertEquals(point.classification(), Integer.parseInt(fields[5]));
            assertEquals(65535 - sourceIndex, Integer.parseInt(fields[6]));
            assertEquals(2, Integer.parseInt(fields[7]));
            assertEquals(5, Integer.parseInt(fields[8]));
        }
    }

    @Test
    void leavesOnlyHeaderWhenNoPointIntersectsTheSection() throws IOException {
        Path source = points(vegetation(0, 1, 3));
        Path target = temp.resolve("empty.csv");
        String distant = section(EAST + 20, NORTH, EAST + 20, NORTH + 10, 1);
        var result = pipeline(source, distant, profile(target)).run(1, false);
        assertEquals(1, result.pointsRead());
        assertEquals(0, result.pointsSelected());
        assertEquals(0, result.pointsWritten());
        assertEquals(List.of(HEADER), Files.readAllLines(target));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void includesHeightAboveGroundAndExplicitMissingValueInEitherStageOrder(boolean hagFirst) throws IOException {
        Path source = terrainPoints();
        Path target = temp.resolve("heights.csv");
        String strip = terrainStrip();
        String hag = "{\"type\":\"filters.hag_tin\",\"nodata_hag\":-9999}";
        var result = pipeline(source, hagFirst ? hag : strip, hagFirst ? strip : hag, profile(target)).run(2, false);
        assertEquals(5, result.pointsWritten());
        assertEquals(1, result.hagTin().pointsWithoutSupport());

        var rows = Files.readAllLines(target);
        assertEquals(6, rows.size());
        assertEquals(HEADER + ",height_above_ground", rows.getFirst());
        double[] heights = {0, 0, 0, z(5) - z(0), -9999};
        int[] rawHeights = {0, 0, 0, 5, 50};
        for (int i = 0; i < heights.length; i++) {
            String[] fields = rows.get(i + 1).split(",", -1);
            assertEquals(10, fields.length);
            assertEquals(z(rawHeights[i]), Double.parseDouble(fields[4]));
            assertEquals(heights[i], Double.parseDouble(fields[9]), 1e-13);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"start\":[0,0],\"end\":[1,0]",
            "\"start\":[0,0],\"end\":[1,0],\"width\":0",
            "\"start\":[0,0],\"end\":[1,0],\"width\":-1",
            "\"start\":[0,0],\"end\":[0,0],\"width\":1",
            "\"start\":[0,0,0],\"end\":[1,0],\"width\":1",
            "\"start\":[0,0],\"end\":[\"1\",0],\"width\":1",
            "\"start\":[0,0],\"end\":[1e309,0],\"width\":1",
            "\"start\":[0,0],\"end\":[1,0],\"width\":1e309"
    })
    void rejectsInvalidSectionBeforeReadingInput(String options) {
        var error = assertThrows(IllegalArgumentException.class, () -> pipeline(temp.resolve("absent.las"),
                "{\"type\":\"filters.cross_section\"," + options + "}", "{\"type\":\"writers.null\"}")
                .run(1, false));
        assertTrue(error.getMessage().contains("Stage 2 (filters.cross_section)"), error::getMessage);
    }

    @Test
    void profileRequiresOneSectionAndACsvDestination() {
        Path absent = temp.resolve("absent.las");
        String target = profile(temp.resolve("output.csv"));
        assertThrows(IllegalArgumentException.class, () -> pipeline(absent, target).run(1, false));
        assertThrows(IllegalArgumentException.class, () -> pipeline(absent, DIAGONAL, REVERSE, target).run(1, false));
        assertThrows(IllegalArgumentException.class, () ->
                pipeline(absent, DIAGONAL, profile(temp.resolve("profile.txt"))).run(1, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latePipelineErrorNeverPublishesCsvOrMetadata(boolean overwrite) throws IOException {
        Path source = terrainPoints();
        Path target = temp.resolve("profile.csv");
        Path metadata = temp.resolve("metadata.json");
        if (overwrite) {
            Files.writeString(target, "previous CSV");
            Files.writeString(metadata, "previous metadata");
        }
        Path config = Files.writeString(temp.resolve("pipeline.json"), config(source, terrainStrip(),
                "{\"type\":\"filters.hag_tin\"}", profile(target)));
        var arguments = new ArrayList<>(List.of("pipeline", config.toString(), "--batch-size", "2",
                "--metadata", metadata.toString()));
        if (overwrite) {
            arguments.add("--overwrite");
        }
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        assertEquals(2, Main.run(arguments.toArray(String[]::new), new PrintStream(stdout), new PrintStream(stderr)),
                stderr::toString);
        assertEquals("", stdout.toString());
        assertTrue(stderr.toString().contains("no ground support"), stderr::toString);
        if (overwrite) {
            assertEquals("previous CSV", Files.readString(target));
            assertEquals("previous metadata", Files.readString(metadata));
        } else {
            assertFalse(Files.exists(target));
            assertFalse(Files.exists(metadata));
        }
        assertNoParts();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abortOrIncompleteSourceAfterFirstBatchPreservesExistingCsv(boolean interrupt) throws IOException {
        // In the abort case EOF has been verified, so incomplete input cannot mask the interrupt check.
        Path input = interrupt ? points(vegetation(0, 0, 3)) : points(vegetation(0, 0, 3), vegetation(3, 4, 4));
        Path output = Files.writeString(temp.resolve("existing.csv"), "original");
        try {
            var error = assertThrows(IOException.class, () -> pipeline(input, DIAGONAL, profile(output)).run(1, true,
                    (path, size) -> {
                        var source = Pipeline.openSequential(path, size);
                        return new Pipeline.BatchInput(source.header(), source.data(), new Pipeline.BatchReader() {
                            private boolean delivered;

                            @Override
                            public PointBatch readBatch() throws IOException {
                                if (!delivered) {
                                    delivered = true;
                                    return source.reader().readBatch();
                                }
                                if (interrupt) {
                                    Thread.currentThread().interrupt();
                                }
                                return null;
                            }
                        }, source.finished(), source);
                    }, Pipeline::publishOutput));
            if (interrupt) {
                assertInstanceOf(InterruptedIOException.class, error);
            } else {
                assertTrue(error.getMessage().contains("complete source scan"), error::getMessage);
            }
        } finally {
            Thread.interrupted();
        }
        assertEquals("original", Files.readString(output));
        assertNoParts();
    }

    @Test
    void protectsExistingProfileAndSourceAliasedByProfilePath() throws IOException {
        Path input = points(vegetation(0, 0, 3));
        Path output = Files.writeString(temp.resolve("previous.csv"), "previous");
        var run = pipeline(input, DIAGONAL, profile(output));
        assertThrows(IOException.class, () -> run.run(1, false));
        assertEquals("previous", Files.readString(output));
        assertEquals(1, run.run(1, true).pointsWritten());
        assertEquals(HEADER, Files.readAllLines(output).getFirst());

        byte[] original = Files.readAllBytes(input);
        Path alias = Files.createLink(temp.resolve("source-alias.csv"), input);
        assertThrows(IOException.class, () -> pipeline(input, DIAGONAL, profile(alias)).run(1, true));
        assertTrue(Files.isSameFile(input, alias));
        assertArrayEquals(original, Files.readAllBytes(input));
        assertNoParts();
    }

    private Path terrainPoints() throws IOException {
        return points(new Sample(0, 0, 0, 2), new Sample(8, 0, 0, 2), new Sample(0, 8, 0, 2),
                vegetation(3, 4, 5), vegetation(7, 7, 50));
    }

    private static String terrainStrip() {
        return section(EAST, NORTH + 4, EAST + 12, NORTH + 4, 10);
    }

    private static Sample[] boundaryPoints() {
        return new Sample[]{vegetation(6, 8, 1), vegetation(9, 12, 2), vegetation(-4, 3, 3),
                vegetation(3, 4, 4), vegetation(-2, 8, 5), vegetation(10, 5, 6), vegetation(7, 1, 7),
                vegetation(-3, -4, 8), vegetation(2, 11, 9), vegetation(8, 0, 10), vegetation(4, -3, 11),
                new Sample(0, 0, 12, 2), vegetation(3, 4, 13)};
    }

    private static Sample vegetation(int x, int y, int rawZ) {
        return new Sample(x, y, rawZ, 5);
    }

    private record Sample(int x, int y, int rawZ, int classification) {}

    private static double z(int rawZ) {
        return rawZ * Z_SCALE + Z_OFFSET;
    }

    private Path points(Sample... points) throws IOException {
        var template = LasIoTest.bytes(LasIoTest.fixture(8, "las"));
        int start = template.getInt(96);
        int stride = template.getChar(105);
        int oldEvlr = Math.toIntExact(template.getLong(235));
        int newEvlr = start + points.length * stride;
        var bytes = ByteBuffer.allocate(newEvlr + template.capacity() - oldEvlr).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(0, template.array(), 0, start);
        bytes.put(newEvlr, template.array(), oldEvlr, template.capacity() - oldEvlr);
        bytes.putDouble(131, 1).putDouble(139, 1).putDouble(147, Z_SCALE);
        bytes.putDouble(155, EAST).putDouble(163, NORTH).putDouble(171, Z_OFFSET);
        bytes.putLong(235, newEvlr).putLong(247, points.length);
        for (int i = 0; i < 15; i++) {
            bytes.putLong(255 + i * Long.BYTES, i == 1 ? points.length : 0);
        }
        int templateCount = Math.toIntExact(template.getLong(247));
        for (int i = 0; i < points.length; i++) {
            int offset = start + i * stride;
            bytes.put(offset, template.array(), start + i % templateCount * stride, stride);
            Sample point = points[i];
            bytes.putInt(offset, point.x()).putInt(offset + 4, point.y()).putInt(offset + 8, point.rawZ());
            bytes.putChar(offset + 12, (char) (65535 - i));
            bytes.put(offset + 14, (byte) 0x52).put(offset + 16, (byte) point.classification());
        }
        return Files.write(temp.resolve("input.las"), bytes.array());
    }

    private static void assertOriginalRecordsAndMetadata(Path input, Path output, int[] rows) throws IOException {
        ByteBuffer original = LasIoTest.bytes(input);
        ByteBuffer written = LasIoTest.bytes(output);
        int width = original.getChar(105);
        assertEquals(width, written.getChar(105));
        assertEquals(rows.length, written.getLong(247));
        int inputStart = original.getInt(96);
        int outputStart = written.getInt(96);
        assertArrayEquals(Arrays.copyOfRange(original.array(), 131, 179),
                Arrays.copyOfRange(written.array(), 131, 179));
        assertArrayEquals(Arrays.copyOfRange(original.array(), original.getChar(94), inputStart),
                Arrays.copyOfRange(written.array(), written.getChar(94), outputStart));
        for (int i = 0; i < rows.length; i++) {
            int sourceRecord = inputStart + rows[i] * width;
            int outputRecord = outputStart + i * width;
            assertArrayEquals(Arrays.copyOfRange(original.array(), sourceRecord, sourceRecord + width),
                    Arrays.copyOfRange(written.array(), outputRecord, outputRecord + width));
        }
        assertArrayEquals(Arrays.copyOfRange(original.array(), Math.toIntExact(original.getLong(235)), original.capacity()),
                Arrays.copyOfRange(written.array(), Math.toIntExact(written.getLong(235)), written.capacity()));
    }

    private void assertNoParts() throws IOException {
        try (var entries = Files.list(temp)) {
            assertFalse(entries.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private static String section(int x1, int y1, int x2, int y2, double width) {
        return """
                {"type":"filters.cross_section","start":[%d,%d],"end":[%d,%d],"width":%s}
                """.formatted(x1, y1, x2, y2, width);
    }

    private static String las(Path path) {
        return """
                {"type":"writers.las","filename":%s,"forward":"all","extra_dims":"all"}
                """.formatted(Pipeline.JSON.toJson(path.toString()));
    }

    private static String profile(Path path) {
        return """
                {"type":"writers.profile","filename":%s}
                """.formatted(Pipeline.JSON.toJson(path.toString()));
    }

    private static String config(Path source, String... stages) {
        return "[" + Pipeline.JSON.toJson(source.toString()) + "," + String.join(",", stages) + "]";
    }

    private static Pipeline pipeline(Path source, String... stages) {
        return Pipeline.parse(new StringReader(config(source, stages)));
    }
}
