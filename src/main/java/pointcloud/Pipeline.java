package pointcloud;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.CoordinateXY;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKTFileReader;
import org.locationtech.jts.io.WKTReader;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** A linear PDAL-subset pipeline. Execution state is created afresh for each run. */
public final class Pipeline {
    private static final String HAG_DEM = "filters.hag_dem";
    private static final String HAG_TIN = "filters.hag_tin";
    private static final String HAG_REQUIRED = " requires a preceding " + HAG_DEM + " or " + HAG_TIN + " stage";
    private static final String RADIUS_OUTLIER = "filters.radius_outlier";
    private static final String OUTLIER_REQUIRED = " requires a preceding " + RADIUS_OUTLIER + " stage";
    private static final String RASTER_WRITER = "writers.raster";
    private static final String DTM_WRITER = "writers.dtm";
    private static final String CROSS_SECTION = "filters.cross_section";
    private static final int MAX_HEIGHT_THRESHOLDS = 8;
    static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
            .setPrettyPrinting().serializeNulls().create();

    public record Result(long pointsRead, long pointsSelected, long pointsWritten,
                         List<StageStatistics> statistics,
                         @JsonAdapter(value = OmitNull.class, nullSafe = false) Long pointsBinned,
                         @JsonAdapter(value = OmitNull.class, nullSafe = false) TerrainStatistics dtm,
                         @JsonAdapter(value = OmitNull.class, nullSafe = false) HagTinStatistics hagTin,
                         @JsonAdapter(value = OmitNull.class, nullSafe = false) OutlierStatistics outlier) {
        public Result(long pointsRead, long pointsSelected, long pointsWritten, List<StageStatistics> statistics) {
            this(pointsRead, pointsSelected, pointsWritten, statistics, null);
        }

        public Result(long pointsRead, long pointsSelected, long pointsWritten,
                      List<StageStatistics> statistics, Long pointsBinned) {
            this(pointsRead, pointsSelected, pointsWritten, statistics, pointsBinned, null);
        }

        public Result(long pointsRead, long pointsSelected, long pointsWritten,
                      List<StageStatistics> statistics, Long pointsBinned, TerrainStatistics dtm) {
            this(pointsRead, pointsSelected, pointsWritten, statistics, pointsBinned, dtm, null);
        }

        public Result(long pointsRead, long pointsSelected, long pointsWritten, List<StageStatistics> statistics,
                      Long pointsBinned, TerrainStatistics dtm, HagTinStatistics hagTin) {
            this(pointsRead, pointsSelected, pointsWritten, statistics, pointsBinned, dtm, hagTin, null);
        }
    }

    public record HagTinStatistics(int groundPoints, int uniqueGroundPoints, long pointsWithoutSupport) {}

    public record OutlierStatistics(int pointsEvaluated, int pointsMarked) {}

    public record TerrainStatistics(int supportPoints, int cellsCovered, int cellsNoData,
                                    @JsonAdapter(value = OmitNull.class, nullSafe = false) Integer cellsFilledNearest) {
        public TerrainStatistics(int supportPoints, int cellsCovered, int cellsNoData) {
            this(supportPoints, cellsCovered, cellsNoData, null);
        }
    }

    public record StageStatistics(int stage, List<Statistics> dimensions) {}

    public record Statistics(String name, long count, Double minimum, Double maximum,
                             Double average, Double variance, Double stddev,
                             @JsonAdapter(value = OmitNull.class, nullSafe = false) Map<Integer, Long> bins) {
        public Statistics(String name, long count, Double minimum, Double maximum,
                          Double average, Double variance, Double stddev) {
            this(name, count, minimum, maximum, average, variance, stddev, null);
        }
    }

    /** Omit unrequested metadata without hiding null values of requested statistics. */
    static final class OmitNull implements TypeAdapterFactory {
        @Override
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            TypeAdapter<T> delegate = gson.getAdapter(type);
            return new TypeAdapter<>() {
                @Override
                public T read(JsonReader in) throws IOException {
                    return delegate.read(in);
                }

                @Override
                public void write(JsonWriter out, T value) throws IOException {
                    if (value != null) {
                        delegate.write(out, value);
                        return;
                    }
                    boolean serializeNulls = out.getSerializeNulls();
                    out.setSerializeNulls(false);
                    try {
                        out.nullValue();
                    } finally {
                        out.setSerializeNulls(serializeNulls);
                    }
                }
            };
        }
    }

    private final Path input;
    private final URI remoteInput;
    private final boolean copc;
    private final Bounds copcBounds;
    private final Path output;
    private final Path supportOutput;
    private final HagStage hag;
    private final VoxelStage voxel;
    private final OutlierStage outlier;
    private final boolean appendHeightAboveGround;
    private final boolean appendOutlier;
    private final GroundGridWriter.Grid rasterGrid;
    private final TerrainWriter.Grid terrainGrid;
    private final int profileSectionStage;
    private final JsonArray stages;

    private Pipeline(JsonArray stages) {
        if (stages.size() < 2) {
            throw new IllegalArgumentException("a pipeline requires a reader and a terminal writer");
        }
        this.stages = stages;
        JsonElement first = stages.get(0);
        if (first.isJsonPrimitive() && first.getAsJsonPrimitive().isString()) {
            input = filename(first.getAsString(), true);
            remoteInput = null;
            copc = false;
            copcBounds = null;
        } else {
            JsonObject stage = stageObject(first, 1);
            String type = type(stage, 1);
            try {
                copc = type.equals(CopcReader.TYPE);
                if (copc) {
                    options(stage, "filename", "bounds");
                } else if (type.equals("readers.las")) {
                    options(stage, "filename");
                } else {
                    throw new IllegalArgumentException("the first stage must be readers.las or " + CopcReader.TYPE);
                }
                String source = string(stage, "filename");
                if (copc && source.contains("://")) {
                    try {
                        remoteInput = HttpRangeSource.validate(URI.create(source));
                    } catch (IllegalArgumentException invalid) {
                        throw new IllegalArgumentException("filename must be a valid HTTP(S) URI or local COPC path");
                    }
                    input = null;
                } else {
                    remoteInput = null;
                    input = filename(source, true);
                }
                copcBounds = copc && stage.has("bounds") ? Bounds.parse(string(stage, "bounds")) : null;
            } catch (IllegalArgumentException e) {
                throw atStage(1, type, e.getMessage());
            }
        }
        int position = stages.size();
        JsonObject writer = stageObject(stages.get(position - 1), position);
        String type = type(writer, position);
        boolean appendHeight = false;
        boolean appendOutlierFlag = false;
        try {
            rasterGrid = type.equals(RASTER_WRITER) ? parseRasterGrid(writer) : null;
            terrainGrid = type.equals(DTM_WRITER) ? parseTerrainGrid(writer) : null;
            supportOutput = terrainGrid != null && writer.has("support_filename")
                    ? tiffFilename(writer, "support_filename") : null;
            output = switch (type) {
                case "writers.las" -> {
                    options(writer, "filename", "forward", "compression", "extra_dims");
                    exact(writer, "forward", "all");
                    switch (string(writer, "extra_dims")) {
                        case "all" -> { }
                        case "HeightAboveGround=double", "HeightAboveGround=float64" -> appendHeight = true;
                        case "Outlier=uint8" -> appendOutlierFlag = true;
                        default -> throw new IllegalArgumentException(
                                "extra_dims must be 'all', 'HeightAboveGround=double', 'HeightAboveGround=float64' or 'Outlier=uint8'");
                    }
                    if (bool(writer, "compression", false)) {
                        throw new IllegalArgumentException("compression must be false");
                    }
                    yield filename(string(writer, "filename"), false);
                }
                case RASTER_WRITER, DTM_WRITER -> tiffFilename(writer, "filename");
                case ProfileCsvOutput.TYPE -> {
                    options(writer, "filename");
                    String name = string(writer, "filename");
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".csv")) {
                        throw new IllegalArgumentException("filename must end in .csv");
                    }
                    yield Path.of(name);
                }
                case "writers.null" -> {
                    options(writer);
                    yield null;
                }
                case "writers.gdal" -> throw new IllegalArgumentException("change the stage type to " + RASTER_WRITER);
                default -> throw new IllegalArgumentException(
                        "expected writers.las, " + RASTER_WRITER + ", " + DTM_WRITER + ", "
                                + ProfileCsvOutput.TYPE + " or writers.null");
            };
        } catch (IllegalArgumentException e) {
            throw atStage(position, type, e.getMessage());
        }
        HagStage foundHag = null;
        VoxelStage foundVoxel = null;
        OutlierStage foundOutlier = null;
        int sectionStage = 0;
        boolean profile = type.equals(ProfileCsvOutput.TYPE);
        for (int i = 1; i < position - 1; i++) {
            if (stages.get(i) instanceof JsonObject stage) {
                String filter = type(stage, i + 1);
                if (HAG_DEM.equals(filter) || HAG_TIN.equals(filter)) {
                    if (foundHag != null) {
                        throw atStage(i + 1, filter, "only one HeightAboveGround stage is supported");
                    }
                    foundHag = HAG_DEM.equals(filter) ? parseHagDem(stage, i + 1) : parseHagTin(stage, i + 1);
                } else if (profile && CROSS_SECTION.equals(filter)) {
                    if (sectionStage != 0) {
                        throw atStage(position, type, "requires exactly one preceding " + CROSS_SECTION + " stage");
                    }
                    sectionStage = i + 1;
                } else if (RADIUS_OUTLIER.equals(filter)) {
                    if (foundOutlier != null) {
                        throw atStage(i + 1, filter, "only one " + filter + " stage is supported");
                    }
                    foundOutlier = parseOutlier(stage, i + 1);
                } else if (VoxelSelection.TYPE.equals(filter)) {
                    if (foundVoxel != null) {
                        throw atStage(i + 1, filter, "only one " + filter + " stage is supported");
                    }
                    try {
                        options(stage, "cell");
                        double cell = stage.has("cell") ? number(stage, "cell") : 1.0;
                        if (cell <= 0) {
                            throw new IllegalArgumentException("cell must be positive");
                        }
                        foundVoxel = new VoxelStage(i + 1, cell);
                    } catch (IllegalArgumentException e) {
                        throw atStage(i + 1, filter, e.getMessage());
                    }
                }
            }
        }
        if (profile && sectionStage == 0) {
            throw atStage(position, type, "requires exactly one preceding " + CROSS_SECTION + " stage");
        }
        profileSectionStage = sectionStage;
        hag = foundHag;
        voxel = foundVoxel;
        outlier = foundOutlier;
        if (hag instanceof HagTinStage tin && voxel != null) {
            throw atStage(tin.position(), HAG_TIN, "cannot be combined with " + VoxelSelection.TYPE);
        }
        if (outlier != null && (voxel != null || hag instanceof HagTinStage)) {
            String other = voxel != null ? VoxelSelection.TYPE : HAG_TIN;
            throw atStage(outlier.position(), RADIUS_OUTLIER, "cannot be combined with " + other);
        }
        if (appendHeight && hag == null) {
            throw atStage(position, type, "HeightAboveGround export" + HAG_REQUIRED);
        }
        if (appendOutlierFlag && outlier == null) {
            throw atStage(position, type, "Outlier export" + OUTLIER_REQUIRED);
        }
        if (rasterGrid != null && rasterGrid.dimension() == Dimension.HeightAboveGround) {
            if (hag == null) {
                throw atStage(position, type, "HeightAboveGround" + HAG_REQUIRED);
            }
            if (Double.isFinite(hag.missing())) {
                if (rasterGrid.heightThresholds().length > 0) {
                    throw atStage(position, type, "height_thresholds cannot be used with nodata_hag");
                }
                if (!rasterGrid.percentiles().isEmpty()) {
                    throw atStage(position, type, "percentile bands cannot be used with nodata_hag");
                }
            }
        }
        appendHeightAboveGround = appendHeight;
        appendOutlier = appendOutlierFlag;
    }

    public static Pipeline read(Path path) throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            return parse(reader);
        }
    }

    public static Pipeline parse(Reader reader) {
        JsonElement root = JSON.fromJson(reader, JsonElement.class);
        if (root != null && root.isJsonObject() && root.getAsJsonObject().size() == 1) {
            root = root.getAsJsonObject().get("pipeline");
        }
        if (root == null || !root.isJsonArray()) {
            throw new IllegalArgumentException("expected a pipeline array or an object containing only 'pipeline'");
        }
        return new Pipeline(root.getAsJsonArray());
    }

    /** The local input path, or null for an HTTP(S) COPC input. */
    public Path input() {
        return input;
    }

    /** The input URI, including a file URI for a local input. */
    public URI inputUri() {
        return remoteInput == null ? input.toUri() : remoteInput;
    }

    public Path output() {
        return output;
    }

    Path supportOutput() {
        return supportOutput;
    }

    Path demInput() {
        return hag instanceof HagDemStage dem ? dem.raster() : null;
    }

    public Result run(int batchSize, boolean overwrite) throws IOException {
        return run(batchSize, overwrite, Pipeline::openSequential, Pipeline::publishOutput);
    }

    @FunctionalInterface
    interface ResultOutput {
        void publish(Result result, OutputFinish output) throws IOException;
    }

    @FunctionalInterface
    interface OutputFinish {
        void finish() throws IOException;
    }

    @FunctionalInterface
    interface BatchReader {
        PointBatch readBatch() throws IOException;
    }

    @FunctionalInterface
    interface InputFactory {
        BatchInput open(Path path, int batchSize) throws IOException;
    }

    record BatchInput(LasHeader header, PositionalSource data, BatchReader reader, BooleanSupplier finished,
                      Closeable source, LongSupplier pointsRead) implements Closeable {
        BatchInput(LasHeader header, PositionalSource data, BatchReader reader, BooleanSupplier finished,
                   Closeable source) {
            this(header, data, reader, finished, source, header::pointCount);
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }

    static BatchInput openSequential(Path path, int batchSize) throws IOException {
        var reader = new LasReader(path, batchSize);
        return new BatchInput(reader.header(), reader.data, reader::readBatch, reader::finished, reader::close);
    }

    static void publishOutput(Result result, OutputFinish output) throws IOException {
        if (output != null) {
            output.finish();
        }
    }

    private GeoTiffOutput openTiff(BatchInput reader, boolean overwrite) throws IOException {
        if (rasterGrid == null && terrainGrid == null) {
            return null;
        }
        String type = terrainGrid == null ? RASTER_WRITER : DTM_WRITER;
        try {
            return new GeoTiffOutput(input, output, overwrite, reader.header(), reader.data());
        } catch (IOException e) {
            throw new IOException("Stage " + stages.size() + " (" + type + "): " + e.getMessage(), e);
        }
    }

    private GeoTiffOutput openSupportTiff(GeoTiffOutput elevation) throws IOException {
        if (supportOutput == null) {
            return null;
        }
        try {
            return new GeoTiffOutput(elevation, supportOutput);
        } catch (IOException e) {
            throw new IOException("Stage " + stages.size() + " (" + DTM_WRITER + "): support_filename: "
                    + e.getMessage(), e);
        }
    }

    Result run(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput) throws IOException {
        return run(batchSize, overwrite, inputs, resultOutput, null, 1);
    }

    Result run(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput,
               Consumer<String> diagnostics, int workers) throws IOException {
        var filters = new Filter[stages.size() - 2];
        for (int i = 0; i < filters.length; i++) {
            if (voxel != null && i + 2 == voxel.position) {
                continue;
            }
            var filter = compile(i + 2);
            if (filter.dimensions.contains(Dimension.HeightAboveGround)
                    && (hag == null || filter.stage < hag.position())) {
                throw atStage(filter.stage, filter.type, "HeightAboveGround" + HAG_REQUIRED);
            }
            if (filter.dimensions.contains(Dimension.Outlier)
                    && (outlier == null || filter.stage < outlier.position())) {
                throw atStage(filter.stage, filter.type, "Outlier" + OUTLIER_REQUIRED);
            }
            filters[i] = filter;
        }
        checkDemOutputAlias();
        checkSupportDestinations();
        if (remoteInput != null) {
            if (batchSize < 1) {
                throw new IllegalArgumentException("Batch size must be positive");
            }
            HttpRangeSource source;
            try {
                source = HttpRangeSource.open(remoteInput);
            } catch (IOException failure) {
                throw CopcReader.stageError(failure);
            }
            try (source) {
                var remote = CopcReader.remote(source, copcBounds, diagnostics);
                return runInput(batchSize, overwrite, (path, size) -> remote.open(size, workers),
                        resultOutput, filters, diagnostics);
            } finally {
                if (diagnostics != null) {
                    diagnostics.accept(source.diagnostics());
                }
            }
        }
        if (copc) {
            inputs = (path, size) -> CopcReader.open(path, size, workers, copcBounds, diagnostics);
        }
        return runInput(batchSize, overwrite, inputs, resultOutput, filters, diagnostics);
    }

    private Result runInput(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput,
                            Filter[] filters, Consumer<String> diagnostics) throws IOException {
        if (voxel != null) {
            return runVoxel(batchSize, overwrite, inputs, resultOutput, filters, diagnostics);
        }
        if (hag instanceof HagTinStage stage) {
            return runHagTin(batchSize, overwrite, inputs, resultOutput, filters, diagnostics, stage);
        }
        if (outlier != null) {
            return runOutlier(batchSize, overwrite, inputs, resultOutput, filters, diagnostics);
        }
        try (var reader = inputs.open(input, batchSize)) {
            bindFilters(filters, reader);
            return write(reader, reader.reader(), filters, 0, overwrite, resultOutput);
        }
    }

    private void bindFilters(Filter[] filters, BatchInput reader) throws IOException {
        validateDimensions(filters, reader.header());
        if (hag instanceof HagDemStage dem) {
            bindSelection(filters, dem.position(), dem.open(reader));
        }
    }

    private static void validateDimensions(Filter[] filters, LasHeader header) {
        for (var filter : filters) {
            if (filter == null) {
                continue;
            }
            for (var dimension : filter.dimensions) {
                if (!dimension.available(header.pointFormat())) {
                    throw atStage(filter.stage, filter.type,
                            "dimension " + dimension + " is absent from point format " + header.pointFormat());
                }
            }
        }
    }

    private static void bindSelection(Filter[] filters, int position, Expression.Selection selection) {
        int index = position - 2;
        var filter = filters[index];
        filters[index] = new Filter(filter.stage, filter.type, filter.dimensions, selection, null);
    }

    private Filter[] preliminaryFilters(Filter[] filters, int end) {
        var prefix = new ArrayList<Filter>(end);
        for (int i = 0; i < end; i++) {
            var filter = filters[i];
            if (filter.stats == null) {
                // The preliminary scan has its own input ordinal for each decimation.
                prefix.add(filter.type.equals("filters.decimation") ? compile(i + 2) : filter);
            }
        }
        return prefix.toArray(Filter[]::new);
    }

    private Result runHagTin(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput,
                             Filter[] filters, Consumer<String> diagnostics, HagTinStage stage) throws IOException {
        long start = System.nanoTime();
        stage.checkInterrupted();
        var stamp = inputStamp(stage::failure);
        LasHeader header;
        HagTin ground;
        try (var reader = inputs.open(input, batchSize)) {
            header = reader.header();
            validateDimensions(filters, header);
            var prefix = preliminaryFilters(filters, stage.position() - 2);
            ground = new HagTin(header, stage.maxEdge());
            for (var batch = reader.reader().readBatch(); batch != null; batch = reader.reader().readBatch()) {
                for (int point = 0; point < batch.size(); point++) {
                    if ((point & 4095) == 0) {
                        stage.checkInterrupted();
                    }
                    if (keeps(prefix, 0, prefix.length, batch, point) && stage.isGround(batch, point)) {
                        ground.add(batch, point);
                    }
                }
            }
            if (!reader.finished().getAsBoolean()) {
                throw new IOException("TIN requires a complete ground point scan");
            }
        } catch (IOException failure) {
            throw stage.failure(failure.getMessage(), failure);
        }
        try (ground) {
            checkInputStamp(stamp, stage::failure, "height above ground calculation");
            long groundEnd = System.nanoTime();
            try {
                ground.prepare();
            } catch (IOException failure) {
                throw stage.failure(failure.getMessage(), failure);
            }
            long tinEnd = System.nanoTime();
            checkInputStamp(stamp, stage::failure, "height above ground calculation");
            bindSelection(filters, stage.position(), new HagTinEvaluation(stage, ground));
            try (var reader = inputs.open(input, batchSize)) {
                if (!reader.header().copyHeader().equals(header.copyHeader())) {
                    throw stage.failure("input LAS header changed between scans", null);
                }
                var result = write(reader, reader.reader(), filters, 0, overwrite, (metadata, finish) -> {
                    stage.checkInterrupted();
                    if (!reader.finished().getAsBoolean()) {
                        throw stage.failure("TIN requires a complete second scan", null);
                    }
                    checkInputStamp(stamp, stage::failure, "height above ground calculation");
                    resultOutput.publish(metadata, finish);
                });
                if (diagnostics != null) {
                    diagnostics.accept("HAG TIN phase times (ns): ground=" + (groundEnd - start)
                            + " tin=" + (tinEnd - groundEnd) + " query=" + (System.nanoTime() - tinEnd));
                }
                return result;
            }
        }
    }

    private Result runOutlier(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput,
                              Filter[] filters, Consumer<String> diagnostics) throws IOException {
        long start = System.nanoTime();
        outlier.checkInterrupted();
        var stamp = inputStamp(outlier::failure);
        LasHeader header;
        RadiusOutliers points;
        boolean prefixHag = hag != null && hag.position() < outlier.position();
        try (var reader = inputs.open(input, batchSize)) {
            header = reader.header();
            validateDimensions(filters, header);
            if (prefixHag && hag instanceof HagDemStage dem) {
                bindSelection(filters, dem.position(), dem.open(reader));
            }
            var prefix = preliminaryFilters(filters, outlier.position() - 2);
            points = new RadiusOutliers(header, outlier.radius(), outlier.minK());
            collectOutlierPoints(reader, prefix, points, prefixHag);
        } catch (IOException failure) {
            throw outlier.failure(failure.getMessage(), failure);
        }
        checkInputStamp(stamp, outlier::failure, "outlier detection");
        long collectEnd = System.nanoTime();
        long indexTime;
        try {
            indexTime = points.prepare();
        } catch (IOException failure) {
            throw outlier.failure(failure.getMessage(), failure);
        }
        long markEnd = System.nanoTime();
        checkInputStamp(stamp, outlier::failure, "outlier detection");
        var replay = new OutlierReplay(outlier, points);
        bindSelection(filters, outlier.position(), replay);
        try (var reader = inputs.open(input, batchSize)) {
            if (!reader.header().copyHeader().equals(header.copyHeader())) {
                throw outlier.failure("input LAS header changed between scans", null);
            }
            if (!prefixHag && hag instanceof HagDemStage dem) {
                bindSelection(filters, dem.position(), dem.open(reader));
            }
            var result = write(reader, reader.reader(), filters, 0, overwrite, (metadata, finish) -> {
                outlier.checkInterrupted();
                if (!reader.finished().getAsBoolean()) {
                    throw outlier.failure("outlier detection requires a complete second scan", null);
                }
                replay.checkComplete();
                checkInputStamp(stamp, outlier::failure, "outlier detection");
                resultOutput.publish(metadata, finish);
            });
            if (diagnostics != null) {
                diagnostics.accept("Outlier phase times (ns): collect=" + (collectEnd - start)
                        + " index=" + indexTime + " mark=" + (markEnd - collectEnd - indexTime)
                        + " replay=" + (System.nanoTime() - markEnd));
            }
            return result;
        }
    }

    private void collectOutlierPoints(BatchInput reader, Filter[] prefix, RadiusOutliers points,
                                      boolean prefixHag) throws IOException {
        double[] heights = null;
        for (var batch = reader.reader().readBatch(); batch != null; batch = reader.reader().readBatch()) {
            if (prefixHag) {
                heights = bindHeights(batch, heights);
            }
            try {
                for (int point = 0; point < batch.size(); point++) {
                    if ((point & 4095) == 0) {
                        outlier.checkInterrupted();
                    }
                    if (keeps(prefix, 0, prefix.length, batch, point)) {
                        points.add(batch, point);
                    }
                }
            } finally {
                batch.heightAboveGround = null;
            }
        }
        if (!reader.finished().getAsBoolean()) {
            throw new IOException("outlier detection requires a complete first scan");
        }
    }

    private record VoxelStage(int position, double cell) {}

    private Result runVoxel(int batchSize, boolean overwrite, InputFactory inputs, ResultOutput resultOutput,
                            Filter[] filters, Consumer<String> diagnostics) throws IOException {
        long start = System.nanoTime();
        int split = voxel.position - 2;
        boolean prefixHag = hag != null && hag.position() < voxel.position;
        var selection = new VoxelSelection(voxel.position, voxel.cell, prefixHag);
        selection.checkInterrupted();
        var stamp = inputStamp(selection::failure);
        LasHeader header;
        try (var reader = openVoxelInput(inputs, batchSize, selection)) {
            header = reader.header();
            bindFilters(filters, reader);
            var boundsFilters = preliminaryFilters(filters, split);
            scanVoxel(reader, selection, boundsFilters, boundsFilters.length, prefixHag, true);
        }
        checkInputStamp(stamp, selection::failure, "voxel selection");
        long boundsEnd = System.nanoTime();
        try (var reader = openVoxelInput(inputs, batchSize, selection)) {
            if (!reader.header().copyHeader().equals(header.copyHeader())) {
                throw selection.failure("input LAS header changed between scans", null);
            }
            scanVoxel(reader, selection, filters, split, prefixHag, false);
            checkInputStamp(stamp, selection::failure, "voxel selection");
            var batches = selection.orderedBatches(reader.header(), batchSize);
            long selectionEnd = System.nanoTime();
            var result = write(reader, batches, filters, split + 1, overwrite, (metadata, finish) -> {
                selection.checkInterrupted();
                checkInputStamp(stamp, selection::failure, "voxel selection");
                resultOutput.publish(metadata, finish);
            });
            if (diagnostics != null) {
                diagnostics.accept("voxel phase times (ns): minima=" + (boundsEnd - start)
                        + " selection=" + (selectionEnd - boundsEnd) + " output=" + (System.nanoTime() - selectionEnd));
            }
            return result;
        }
    }

    private BatchInput openVoxelInput(InputFactory inputs, int batchSize, VoxelSelection selection) throws IOException {
        try {
            return inputs.open(input, batchSize);
        } catch (IOException e) {
            throw selection.failure(e.getMessage(), e);
        }
    }

    private BasicFileAttributes inputStamp(BiFunction<String, IOException, IOException> failure) throws IOException {
        try {
            return input == null ? null : Files.readAttributes(input, BasicFileAttributes.class);
        } catch (IOException e) {
            throw failure.apply(e.getMessage(), e);
        }
    }

    private void checkInputStamp(BasicFileAttributes before, BiFunction<String, IOException, IOException> failure,
                                 String operation) throws IOException {
        if (before == null) {
            // Each range of a remote scan is conditional on the session's original ETag.
            return;
        }
        var now = inputStamp(failure);
        if (before.size() != now.size() || !before.lastModifiedTime().equals(now.lastModifiedTime())
                || !Objects.equals(before.fileKey(), now.fileKey())) {
            throw failure.apply("input changed during " + operation, null);
        }
    }

    private static void scanVoxel(BatchInput reader, VoxelSelection selection, Filter[] filters,
                                  int end, boolean prefixHag, boolean boundsOnly) throws IOException {
        double[] heights = null;
        long ordinal = 0;
        while (true) {
            selection.checkInterrupted();
            PointBatch batch;
            try {
                batch = reader.reader().readBatch();
            } catch (IOException e) {
                throw selection.failure(e.getMessage(), e);
            }
            if (batch == null) {
                break;
            }
            if (prefixHag) {
                heights = bindHeights(batch, heights);
            }
            for (int point = 0; point < batch.size(); point++, ordinal++) {
                if (keeps(filters, 0, end, batch, point)) {
                    if (boundsOnly) {
                        selection.includeInBounds(batch, point);
                    } else {
                        selection.add(batch, point, ordinal);
                    }
                }
            }
            batch.heightAboveGround = null;
        }
        if (!reader.finished().getAsBoolean()) {
            throw selection.failure("voxel selection requires a complete source scan", null);
        }
    }

    private static double[] bindHeights(PointBatch batch, double[] heights) {
        if (heights == null || heights.length < batch.size()) {
            heights = new double[batch.capacity()];
        }
        batch.heightAboveGround = heights;
        return heights;
    }

    private static boolean keeps(Filter[] filters, int start, int end, PointBatch batch, int point) throws IOException {
        for (int i = start; i < end; i++) {
            if (!filters[i].selection.keep(batch, point)) {
                return false;
            }
        }
        return true;
    }

    private Result write(BatchInput reader, BatchReader batches, Filter[] filters, int firstFilter,
                         boolean overwrite, ResultOutput resultOutput) throws IOException {
        try (var tiff = openTiff(reader, overwrite);
             var support = openSupportTiff(tiff);
             var csv = profileSectionStage == 0 ? null : new ProfileCsvOutput(input, output, overwrite,
                     (CrossSection) filters[profileSectionStage - 2].selection, hag != null);
             var writer = output == null || tiff != null || csv != null ? null
                     : new LasWriter(input, reader.data(), reader.header(), reader.finished(), output,
                           overwrite, appendHeightAboveGround, appendOutlier)) {
            if (csv != null) {
                csv.writeHeader();
            }
            var raster = rasterGrid == null ? null : new GroundGridWriter(tiff, rasterGrid);
            var terrain = terrainGrid == null ? null : new TerrainWriter(tiff, terrainGrid, reader.header());
            long selected = 0;
            double[] heights = null;
            byte[] outlierFlags = null;
            for (var batch = batches.readBatch(); batch != null; batch = batches.readBatch()) {
                if (hag != null) {
                    hag.checkInterrupted();
                    if (batch.heightAboveGround == null) {
                        heights = bindHeights(batch, heights);
                    }
                }
                if (outlier != null) {
                    if (outlierFlags == null || outlierFlags.length < batch.size()) {
                        outlierFlags = new byte[batch.capacity()];
                    }
                    batch.outlier = outlierFlags;
                }
                try {
                    for (int point = 0; point < batch.size(); point++) {
                        if (!keeps(filters, firstFilter, filters.length, batch, point)) {
                            continue;
                        }
                        selected++;
                        if (writer != null) {
                            writer.write(batch, point);
                        } else if (csv != null) {
                            csv.write(batch, point);
                        } else if (raster != null) {
                            raster.add(batch, point);
                        } else if (terrain != null) {
                            terrain.add(batch, point);
                        }
                    }
                } finally {
                    batch.heightAboveGround = null;
                    batch.outlier = null;
                }
            }
            if (hag != null) {
                hag.checkInterrupted();
            }
            var results = new ArrayList<StageStatistics>();
            for (var filter : filters) {
                if (filter != null && filter.stats != null) {
                    results.add(new StageStatistics(filter.stage,
                            filter.stats.stream().map(Accumulator::result).toList()));
                }
            }
            Long pointsBinned = null;
            if (raster != null) {
                raster.prepare(reader.finished().getAsBoolean());
                pointsBinned = raster.pointsBinned();
            }
            var dtm = terrain == null ? null : terrain.prepare(reader.finished().getAsBoolean(), support);
            if (writer != null) {
                writer.prepare();
            }
            OutputFinish finish = tiff != null ? tiff::finish : writer != null ? writer::publishPrepared : null;
            if (csv != null) {
                csv.prepare(reader.finished().getAsBoolean());
                finish = csv::publishPrepared;
            }
            if (support != null) {
                finish = () -> {
                    checkSupportDestinations();
                    SupportRasterOutput.finish(support, () -> {
                        // A newly published mask makes aliases on case-insensitive filesystems visible.
                        checkSupportDestinations();
                        tiff.publishPrepared();
                    });
                };
            }
            if (hag instanceof HagDemStage && finish != null) {
                OutputFinish publish = finish;
                finish = () -> {
                    checkDemOutputAlias();
                    publish.finish();
                };
            }
            HagTinStatistics hagTin = null;
            if (hag instanceof HagTinStage tin) {
                var evaluation = (HagTinEvaluation) filters[tin.position() - 2].selection;
                hagTin = evaluation.result();
            }
            OutlierStatistics outlierStats = null;
            if (outlier != null) {
                var replay = (OutlierReplay) filters[outlier.position() - 2].selection;
                outlierStats = replay.result();
            }
            long written = csv != null ? selected : writer != null ? writer.pointCount() : 0;
            var result = new Result(reader.pointsRead().getAsLong(), selected, written,
                    List.copyOf(results), pointsBinned, dtm, hagTin, outlierStats);
            resultOutput.publish(result, finish);
            return result;
        }
    }

    private void checkDemOutputAlias() throws IOException {
        if (hag instanceof HagDemStage dem && output != null
                && (dem.raster().toAbsolutePath().normalize().equals(output.toAbsolutePath().normalize())
                    || Files.exists(dem.raster()) && Files.exists(output) && Files.isSameFile(dem.raster(), output))) {
            throw dem.failure("output destination aliases the input DEM: " + output, null);
        }
    }

    private void checkSupportDestinations() throws IOException {
        if (supportOutput == null) {
            return;
        }
        for (Path path : new Path[]{input, output, demInput()}) {
            if (path != null && destinationsOverlap(supportOutput, path)) {
                throw new IOException("Stage " + stages.size() + " (" + DTM_WRITER
                        + "): support_filename must be separate from " + path + ": " + supportOutput);
            }
        }
    }

    static boolean destinationsOverlap(Path first, Path second) throws IOException {
        if (Files.exists(first) && Files.exists(second) && Files.isSameFile(first, second)) {
            return true;
        }
        Path a = destinationLocation(first);
        Path b = destinationLocation(second);
        return a.startsWith(b) || b.startsWith(a);
    }

    private static Path destinationLocation(Path path) throws IOException {
        Path absolute = path.toAbsolutePath();
        Path parent = absolute.getParent();
        while (parent != null && !Files.exists(parent)) {
            parent = parent.getParent();
        }
        return parent == null ? absolute.normalize()
                : parent.toRealPath().resolve(parent.relativize(absolute)).normalize();
    }

    private Filter compile(int position) {
        JsonObject stage = stageObject(stages.get(position - 1), position);
        String type = type(stage, position);
        var dimensions = EnumSet.noneOf(Dimension.class);
        try {
            switch (type) {
                case HAG_DEM, HAG_TIN, RADIUS_OUTLIER -> {
                    // Bound to run-specific state before the stage processes any points.
                    return new Filter(position, type, dimensions, null, null);
                }
                case "filters.crop" -> {
                    options(stage, "bounds", "polygon", "outside");
                    return new Filter(position, type, dimensions, crop(stage), null);
                }
                case CROSS_SECTION -> {
                    options(stage, "start", "end", "width");
                    var start = xyPair(stage, "start");
                    var end = xyPair(stage, "end");
                    var section = new CrossSection(number(start.get(0), "start x"), number(start.get(1), "start y"),
                            number(end.get(0), "end x"), number(end.get(1), "end y"), number(stage, "width"));
                    return new Filter(position, type, dimensions, section, null);
                }
                case "filters.expression" -> {
                    options(stage, "expression");
                    var selection = Expression.parse(string(stage, "expression"), dimensions);
                    return new Filter(position, type, dimensions, selection, null);
                }
                case "filters.decimation" -> {
                    options(stage, "step", "offset", "limit");
                    long step = integer(stage, "step", 1);
                    if (step == 0) {
                        throw new IllegalArgumentException("step must be at least 1");
                    }
                    long offset = integer(stage, "offset", 0);
                    long limit = integer(stage, "limit", Long.MAX_VALUE);
                    return new Filter(position, type, dimensions, new Expression.Selection() {
                        private long index;

                        @Override
                        public boolean keep(PointBatch batch, int point) {
                            long current = index++;
                            return current >= offset && current < limit && (current - offset) % step == 0;
                        }
                    }, null);
                }
                case "filters.stats" -> {
                    options(stage, "dimensions", "count");
                    boolean countClassification = stage.has("count");
                    if (countClassification) {
                        exact(stage, "count", "Classification");
                    }
                    var list = new ArrayList<Accumulator>();
                    for (String name : string(stage, "dimensions").split(",", -1)) {
                        var dimension = Dimension.parse(name.strip());
                        if (!dimensions.add(dimension)) {
                            throw new IllegalArgumentException("duplicate statistics dimension " + dimension);
                        }
                        list.add(new Accumulator(dimension, countClassification && dimension == Dimension.Classification));
                    }
                    var accumulators = list.toArray(Accumulator[]::new);
                    return new Filter(position, type, dimensions, (batch, point) -> {
                        for (var accumulator : accumulators) {
                            accumulator.add(accumulator.dimension.value(batch, point));
                        }
                        return true;
                    }, list);
                }
                default -> throw new IllegalArgumentException("unsupported filter type");
            }
        } catch (IllegalArgumentException e) {
            throw atStage(position, type, e.getMessage());
        }
    }

    private static HagDemStage parseHagDem(JsonObject stage, int position) {
        try {
            options(stage, "raster", "band", "zero_ground", "class", "min_clamp", "max_clamp", "nodata_hag");
            var raster = Path.of(string(stage, "raster"));
            long band = integer(stage, "band", 1);
            if (band < 1 || band > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("band must be a positive 32-bit integer");
            }
            int groundClass = groundClass(stage);
            double minimum = stage.has("min_clamp") ? number(stage, "min_clamp") : Double.NEGATIVE_INFINITY;
            double maximum = stage.has("max_clamp") ? number(stage, "max_clamp") : Double.POSITIVE_INFINITY;
            if (minimum > maximum) {
                throw new IllegalArgumentException("min_clamp must not exceed max_clamp");
            }
            double missing = stage.has("nodata_hag") ? number(stage, "nodata_hag") : Double.NaN;
            return new HagDemStage(position, raster, (int) band, bool(stage, "zero_ground", true),
                    groundClass, minimum, maximum, missing);
        } catch (IllegalArgumentException e) {
            throw atStage(position, HAG_DEM, e.getMessage());
        }
    }

    private static HagTinStage parseHagTin(JsonObject stage, int position) {
        try {
            options(stage, "class", "max_triangle_edge_length", "nodata_hag");
            double maxEdge = stage.has("max_triangle_edge_length") ? number(stage, "max_triangle_edge_length")
                    : Double.POSITIVE_INFINITY;
            if (maxEdge <= 0) {
                throw new IllegalArgumentException("max_triangle_edge_length must be positive");
            }
            double missing = stage.has("nodata_hag") ? number(stage, "nodata_hag") : Double.NaN;
            return new HagTinStage(position, groundClass(stage), maxEdge, missing);
        } catch (IllegalArgumentException e) {
            throw atStage(position, HAG_TIN, e.getMessage());
        }
    }

    private static OutlierStage parseOutlier(JsonObject stage, int position) {
        try {
            options(stage, "radius", "min_k");
            double radius = stage.has("radius") ? number(stage, "radius") : 1.0;
            if (radius <= 0) {
                throw new IllegalArgumentException("radius must be positive");
            }
            long minK = integer(stage, "min_k", 2);
            if (minK > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("min_k must be a non-negative 32-bit integer");
            }
            return new OutlierStage(position, radius, (int) minK);
        } catch (IllegalArgumentException e) {
            throw atStage(position, RADIUS_OUTLIER, e.getMessage());
        }
    }

    private static int groundClass(JsonObject stage) {
        long groundClass = integer(stage, "class", 2);
        if (groundClass > 255) {
            throw new IllegalArgumentException("class must be in [0, 255]");
        }
        return (int) groundClass;
    }

    private sealed interface HagStage permits HagDemStage, HagTinStage {
        int position();

        String type();

        double missing();

        default IOException failure(String message, Throwable cause) {
            return stageFailure(position(), type(), message, cause);
        }

        default void checkInterrupted() throws InterruptedIOException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Stage " + position() + " (" + type() + "): processing cancelled");
            }
        }
    }

    private record HagDemStage(int position, Path raster, int band, boolean zeroGround, int groundClass,
                               double minimum, double maximum, double missing) implements HagStage {
        @Override
        public String type() {
            return HAG_DEM;
        }

        Expression.Selection open(BatchInput input) throws IOException {
            HagDem dem;
            try {
                dem = HagDem.load(raster, band, input.header(), input.data());
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                throw failure(e.getMessage(), e);
            }
            return (batch, point) -> {
                double value = 0;
                if (!zeroGround || Dimension.Classification.value(batch, point) != groundClass) {
                    double x = batch.x(point);
                    double y = batch.y(point);
                    double elevation = dem.elevation(x, y);
                    if (Double.isNaN(elevation)) {
                        if (Double.isNaN(missing)) {
                            throw failure("no DEM elevation at XY (" + x + ", " + y + ")", null);
                        }
                        value = missing;
                    } else {
                        double difference = batch.z(point) - elevation;
                        if (!Double.isFinite(difference)) {
                            throw failure("nonfinite height above ground at XY (" + x + ", " + y + ")", null);
                        }
                        value = Math.clamp(difference, minimum, maximum);
                    }
                }
                batch.heightAboveGround[point] = value;
                return true;
            };
        }
    }

    private record HagTinStage(int position, int groundClass, double maxEdge, double missing) implements HagStage {
        @Override
        public String type() {
            return HAG_TIN;
        }

        boolean isGround(PointBatch batch, int point) {
            return Dimension.Classification.value(batch, point) == groundClass
                    && Dimension.Withheld.value(batch, point) == 0;
        }
    }

    private static final class HagTinEvaluation implements Expression.Selection {
        private final HagTinStage stage;
        private final HagTin ground;
        private long unsupported;
        private int visited;

        HagTinEvaluation(HagTinStage stage, HagTin ground) {
            this.stage = stage;
            this.ground = ground;
        }

        @Override
        public boolean keep(PointBatch batch, int point) throws IOException {
            if ((visited++ & 4095) == 0) {
                stage.checkInterrupted();
            }
            double value = 0;
            if (!stage.isGround(batch, point)) {
                double elevation;
                try {
                    elevation = ground.elevation(batch, point);
                } catch (IOException failure) {
                    throw stage.failure(failure.getMessage(), failure);
                }
                if (Double.isNaN(elevation)) {
                    if (Double.isNaN(stage.missing())) {
                        throw stage.failure("no ground support at XY (" + batch.x(point) + ", " + batch.y(point) + ")", null);
                    }
                    batch.heightAboveGround[point] = stage.missing();
                    unsupported++;
                    return true;
                }
                value = batch.z(point) - elevation;
                if (!Double.isFinite(value)) {
                    throw stage.failure("nonfinite height above ground at XY (" + batch.x(point) + ", " + batch.y(point) + ")", null);
                }
            }
            if (value == stage.missing()) {
                throw stage.failure("nodata_hag collides with a valid height above ground", null);
            }
            batch.heightAboveGround[point] = value;
            return true;
        }

        HagTinStatistics result() {
            return new HagTinStatistics(ground.supportPoints(), ground.uniqueSupportPoints(), unsupported);
        }
    }

    private record OutlierStage(int position, double radius, int minK) {
        IOException failure(String message, Throwable cause) {
            return stageFailure(position, RADIUS_OUTLIER, message, cause);
        }

        void checkInterrupted() throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                throw failure("processing cancelled", null);
            }
        }
    }

    private static final class OutlierReplay implements Expression.Selection {
        private final OutlierStage stage;
        private final RadiusOutliers points;
        private int next;

        OutlierReplay(OutlierStage stage, RadiusOutliers points) {
            this.stage = stage;
            this.points = points;
        }

        @Override
        public boolean keep(PointBatch batch, int point) throws IOException {
            if ((next & 4095) == 0) {
                stage.checkInterrupted();
            }
            try {
                batch.outlier[point] = (byte) (points.marked(next, batch, point) ? 1 : 0);
            } catch (IOException failure) {
                throw stage.failure(failure.getMessage(), failure);
            }
            next++;
            return true;
        }

        void checkComplete() throws IOException {
            if (next != points.size()) {
                throw stage.failure("outlier input point count changed between scans", null);
            }
        }

        OutlierStatistics result() {
            return new OutlierStatistics(points.size(), points.markedCount());
        }
    }

    private static Expression.Selection crop(JsonObject stage) {
        boolean hasPolygon = stage.has("polygon");
        if (stage.has("bounds") == hasPolygon) {
            throw new IllegalArgumentException("specify exactly one of bounds or polygon");
        }
        if (hasPolygon) {
            return polygonCrop(string(stage, "polygon"), bool(stage, "outside", false));
        }
        Bounds bounds = Bounds.parse(string(stage, "bounds"));
        boolean outside = bool(stage, "outside", false);
        return (batch, point) -> bounds.contains(batch, point) != outside;
    }

    private static Expression.Selection polygonCrop(String wkt, boolean outside) {
        var reader = new WKTReader();
        reader.setIsOldJtsCoordinateSyntaxAllowed(false);
        // Reading a second item also detects trailing input after the first geometry.
        var input = new WKTFileReader(new StringReader(wkt), reader);
        input.setLimit(2);
        List<?> geometries;
        try {
            geometries = input.read();
        } catch (IOException | ParseException e) {
            throw new IllegalArgumentException("invalid polygon WKT: " + e.getMessage(), e);
        }
        if (geometries.size() != 1 || !(geometries.getFirst() instanceof Polygon polygon)
                || polygon.isEmpty() || polygon.getExteriorRing().getCoordinateSequence().getDimension() != 2
                || !polygon.isValid()) {
            throw new IllegalArgumentException("polygon must be one valid nonempty 2D WKT POLYGON");
        }

        var locator = new IndexedPointInAreaLocator(polygon);
        var coordinate = new CoordinateXY();
        return (batch, point) -> {
            coordinate.x = batch.x(point);
            coordinate.y = batch.y(point);
            return (locator.locate(coordinate) != Location.EXTERIOR) != outside;
        };
    }

    private record Filter(int stage, String type, EnumSet<Dimension> dimensions,
                          Expression.Selection selection, List<Accumulator> stats) {}

    private static final class Accumulator {
        private final Dimension dimension;
        private final long[] bins;
        private long count;
        private double min = Double.MAX_VALUE;
        private double max = -Double.MAX_VALUE;
        private double mean;
        private double m2;

        Accumulator(Dimension dimension, boolean countClassification) {
            this.dimension = dimension;
            this.bins = countClassification ? new long[256] : null;
        }

        void add(double value) {
            if (bins != null) {
                bins[(int) value]++;
            }
            if (value < min) {
                min = value;
            }
            if (value > max) {
                max = value;
            }
            long previous = count++;
            double delta = value - mean;
            double step = delta / count;
            mean += step;
            m2 += delta * step * previous;
        }

        Statistics result() {
            Double variance = count > 1 ? finiteOrNull(m2 / (count - 1)) : null;
            return new Statistics(dimension.name(), count,
                    count == 0 ? null : finiteOrNull(min), count == 0 ? null : finiteOrNull(max),
                    count == 0 ? null : finiteOrNull(mean), variance,
                    variance == null ? null : Math.sqrt(variance), binCounts());
        }

        private Map<Integer, Long> binCounts() {
            if (bins == null) {
                return null;
            }
            var counts = new LinkedHashMap<Integer, Long>();
            for (int code = 0; code < bins.length; code++) {
                if (bins[code] != 0) {
                    counts.put(code, bins[code]);
                }
            }
            return Collections.unmodifiableMap(counts);
        }
    }

    private static Double finiteOrNull(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static GroundGridWriter.Grid parseRasterGrid(JsonObject stage) {
        options(stage, "filename", "binmode", "resolution", "origin_x", "origin_y", "width", "height",
                "output_type", "dimension", "data_type", "nodata", "window_size", "compression", "height_thresholds");
        if (!bool(stage, "binmode", false)) {
            throw new IllegalArgumentException("binmode must be true");
        }
        var bands = EnumSet.of(GroundGridWriter.Band.MIN, GroundGridWriter.Band.MAX,
                GroundGridWriter.Band.MEAN, GroundGridWriter.Band.COUNT);
        var percentiles = new ArrayList<Integer>(2);
        if (stage.has("output_type")) {
            bands.clear();
            for (String type : string(stage, "output_type").split(",", -1)) {
                String name = type.strip();
                if (name.equals("p50") || name.equals("p90")) {
                    int percentile = name.equals("p50") ? 50 : 90;
                    if (percentiles.contains(percentile)) {
                        throw new IllegalArgumentException("duplicate output_type: " + type);
                    }
                    percentiles.add(percentile);
                    continue;
                }
                var band = switch (name) {
                    case "min" -> GroundGridWriter.Band.MIN;
                    case "max" -> GroundGridWriter.Band.MAX;
                    case "mean" -> GroundGridWriter.Band.MEAN;
                    case "count" -> GroundGridWriter.Band.COUNT;
                    case "stdev" -> GroundGridWriter.Band.STDEV;
                    default -> throw new IllegalArgumentException("unsupported output_type: " + type);
                };
                if (!bands.add(band)) {
                    throw new IllegalArgumentException("duplicate output_type: " + type);
                }
            }
        }
        var dimension = switch (stage.has("dimension") ? string(stage, "dimension") : "Z") {
            case "Z" -> Dimension.Z;
            case "Intensity" -> Dimension.Intensity;
            case "HeightAboveGround" -> Dimension.HeightAboveGround;
            default -> throw new IllegalArgumentException("dimension must be 'Z', 'Intensity' or 'HeightAboveGround'");
        };
        double[] heightThresholds = parseHeightThresholds(stage.get("height_thresholds"));
        if (heightThresholds.length > 0) {
            if (dimension != Dimension.HeightAboveGround) {
                throw new IllegalArgumentException("height_thresholds requires dimension 'HeightAboveGround'");
            }
            if (!bands.contains(GroundGridWriter.Band.COUNT)) {
                throw new IllegalArgumentException("height_thresholds requires the 'count' band");
            }
        }
        if (stage.has("data_type")) {
            exact(stage, "data_type", "double");
        }
        double nodata = nodata(stage);
        if (nodata == 0 && bands.contains(GroundGridWriter.Band.COUNT)) {
            throw new IllegalArgumentException("nodata must be nonzero when count is selected");
        }
        long windowSize = integer(stage, "window_size", 0);
        int width = gridDimension(stage, "width");
        int height = gridDimension(stage, "height");
        int effectiveWindow = (int) Math.min(windowSize, Math.max(width, height) - 1);
        return new GroundGridWriter.Grid(number(stage, "origin_x"), number(stage, "origin_y"),
                number(stage, "resolution"), width, height, effectiveWindow, bands, dimension, nodata,
                deflate(stage), heightThresholds, percentiles);
    }

    private static double[] parseHeightThresholds(JsonElement value) {
        if (value == null) {
            return new double[0];
        }
        if (!(value instanceof JsonArray values) || values.isEmpty() || values.size() > MAX_HEIGHT_THRESHOLDS) {
            throw new IllegalArgumentException("height_thresholds must be an array with 1 to "
                    + MAX_HEIGHT_THRESHOLDS + " numbers");
        }
        var thresholds = new double[values.size()];
        double previous = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < thresholds.length; i++) {
            double threshold = number(values.get(i), "height_thresholds[" + i + "]");
            if (threshold <= previous) {
                throw new IllegalArgumentException("height_thresholds must be strictly increasing");
            }
            thresholds[i] = threshold == 0 ? 0 : threshold;
            previous = threshold;
        }
        return thresholds;
    }

    private static TerrainWriter.Grid parseTerrainGrid(JsonObject stage) {
        options(stage, "filename", "resolution", "origin_x", "origin_y", "width", "height",
                "max_triangle_edge_length", "nodata", "compression", "fill_nodata", "support_filename");
        if (stage.has("fill_nodata")) {
            exact(stage, "fill_nodata", "nearest");
        }
        double maxEdge = stage.has("max_triangle_edge_length") ? number(stage, "max_triangle_edge_length")
                : Double.POSITIVE_INFINITY;
        return new TerrainWriter.Grid(number(stage, "origin_x"), number(stage, "origin_y"),
                number(stage, "resolution"), gridDimension(stage, "width"), gridDimension(stage, "height"),
                maxEdge, nodata(stage), deflate(stage), stage.has("fill_nodata"));
    }

    private static Path tiffFilename(JsonObject stage, String key) {
        String name = string(stage, key);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".tif") && !lower.endsWith(".tiff")) {
            throw new IllegalArgumentException(key + " must end in .tif or .tiff");
        }
        return Path.of(name);
    }

    private static int gridDimension(JsonObject stage, String key) {
        long value = integer(stage, key, 0);
        if (value > GeoTiffOutput.MAX_CELLS) {
            throw new IllegalArgumentException("grid may have at most " + GeoTiffOutput.MAX_CELLS + " cells");
        }
        return (int) value;
    }

    private static double nodata(JsonObject stage) {
        return stage.has("nodata") ? number(stage, "nodata") : GeoTiffOutput.NODATA;
    }

    private static boolean deflate(JsonObject stage) {
        return switch (stage.has("compression") ? string(stage, "compression") : "none") {
            case "none" -> false;
            case "deflate" -> true;
            default -> throw new IllegalArgumentException("compression must be 'none' or 'deflate'");
        };
    }

    private static double number(JsonObject stage, String key) {
        return number(stage.get(key), key);
    }

    private static double number(JsonElement value, String key) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !Double.isFinite(value.getAsDouble())) {
            throw new IllegalArgumentException(key + " must be a finite number");
        }
        return value.getAsDouble();
    }

    private static JsonArray xyPair(JsonObject stage, String key) {
        var value = stage.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 2) {
            throw new IllegalArgumentException(key + " must be an array with two coordinates");
        }
        return value.getAsJsonArray();
    }

    private static JsonObject stageObject(JsonElement value, int position) {
        if (!value.isJsonObject()) {
            throw atStage(position, "unknown", "expected a stage object");
        }
        return value.getAsJsonObject();
    }

    private static String type(JsonObject stage, int position) {
        try {
            return string(stage, "type");
        } catch (IllegalArgumentException e) {
            throw atStage(position, "unknown", e.getMessage());
        }
    }

    private static void options(JsonObject stage, String... allowed) {
        Set<String> names = Set.of(allowed);
        for (String option : stage.keySet()) {
            if (!option.equals("type") && !names.contains(option)) {
                throw new IllegalArgumentException("unsupported option " + option);
            }
        }
    }

    private static String string(JsonObject stage, String key) {
        JsonElement value = stage.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank()) {
            throw new IllegalArgumentException(key + " must be a nonempty string");
        }
        return value.getAsString();
    }

    private static void exact(JsonObject stage, String key, String expected) {
        if (!string(stage, key).equals(expected)) {
            throw new IllegalArgumentException(key + " must be '" + expected + "'");
        }
    }

    private static boolean bool(JsonObject stage, String key, boolean fallback) {
        if (!stage.has(key)) {
            return fallback;
        }
        JsonElement value = stage.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " must be a boolean");
        }
        return value.getAsBoolean();
    }

    private static long integer(JsonObject stage, String key, long fallback) {
        if (!stage.has(key)) {
            return fallback;
        }
        JsonElement value = stage.get(key);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() && value.getAsString().matches("[0-9]+")) {
            try {
                return Long.parseLong(value.getAsString());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " exceeds signed 64-bit range");
            }
        }
        throw new IllegalArgumentException(key + " must be a nonnegative integer");
    }

    private static Path filename(String name, boolean source) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".las") || source && lower.endsWith(".laz"))) {
            throw new IllegalArgumentException("filename must end in " + (source ? ".las or .laz" : ".las"));
        }
        return Path.of(name);
    }

    private static IllegalArgumentException atStage(int position, String type, String error) {
        return new IllegalArgumentException("Stage " + position + " (" + type + "): " + error);
    }

    private static IOException stageFailure(int position, String type, String message, Throwable cause) {
        String detail = "Stage " + position + " (" + type + "): " + message;
        if (cause instanceof InterruptedIOException || Thread.currentThread().isInterrupted()) {
            var cancelled = new InterruptedIOException(detail);
            cancelled.initCause(cause);
            return cancelled;
        }
        return new IOException(detail, cause);
    }
}
