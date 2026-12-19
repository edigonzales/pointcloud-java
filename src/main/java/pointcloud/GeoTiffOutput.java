package pointcloud;

import ch.so.agi.crs.CrsCatalog;
import ch.so.agi.crs.GeoKeys;
import ch.so.agi.raster.RasterGrid;
import ch.so.agi.raster.RasterMetadata;
import ch.so.agi.raster.RasterSamples;
import ch.so.agi.raster.RasterWriter;
import ch.so.agi.raster.SampleType;
import ch.so.agi.raster.TiffCompression;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

final class GeoTiffOutput implements AutoCloseable {
    static final double NODATA = -9999;
    static final int MAX_CELLS = 1_000_000;

    private final Path input;
    private final Path target;
    private final boolean overwrite;
    private final LasCrs crs;
    private Path temporary;

    GeoTiffOutput(Path input, Path target, boolean overwrite, LasHeader header, PositionalSource source)
            throws IOException {
        this.input = input;
        this.target = target.toAbsolutePath();
        this.overwrite = overwrite;
        checkTarget();
        crs = LasCrs.read(header, source, CrsCatalog.load());
        if (crs.identity().horizontal().isEmpty()) {
            throw new IOException("Cannot resolve LAS CRS: no supported horizontal EPSG code or definition");
        }
    }

    GeoTiffOutput(GeoTiffOutput elevation, Path target) throws IOException {
        this.input = elevation.input;
        this.target = target.toAbsolutePath();
        this.overwrite = elevation.overwrite;
        this.crs = elevation.crs;
        checkTarget();
    }

    boolean isProjected() {
        return crs.identity().horizontal().orElseThrow().kind() == CrsCatalog.Kind.PROJECTED;
    }

    static void validateGrid(double originX, double originY, double resolution, int width, int height) {
        if (resolution <= 0 || width <= 0 || height <= 0 || (long) width * height > MAX_CELLS) {
            throw new IllegalArgumentException("grid requires positive resolution and dimensions, with at most "
                    + MAX_CELLS + " cells");
        }
        if (!Double.isFinite(originX + width * resolution) || !Double.isFinite(originY + height * resolution)
                || originX + resolution <= originX || originY + resolution <= originY) {
            throw new IllegalArgumentException("grid extent and cell size must be representable");
        }
    }

    void prepare(double originX, double originY, double resolution, int width, int height,
                 double[][] bands, List<RasterMetadata.BandMetadata> descriptions, boolean absoluteHeight,
                 double nodata, boolean deflate) throws IOException {
        var grid = grid(originX, originY, resolution, width, height, absoluteHeight);
        var metadata = RasterMetadata.numeric(grid, SampleType.Float64,
                Double.isNaN(nodata) ? OptionalDouble.empty() : OptionalDouble.of(nodata),
                descriptions);
        stage(metadata, deflate, (x, y, w, h) -> {
            var tile = new RasterSamples(SampleType.Float64, w * h * bands.length);
            double[] values = tile.doubles();
            int index = 0;
            for (int row = y; row < y + h; row++) {
                int start = row * width + x;
                for (int cell = start; cell < start + w; cell++) {
                    for (double[] band : bands) values[index++] = band[cell];
                }
            }
            return tile;
        });
    }

    void prepareSupport(double originX, double originY, double resolution, int width, int height,
                        byte[] samples, boolean deflate) throws IOException {
        var metadata = RasterMetadata.numeric(grid(originX, originY, resolution, width, height, false),
                SampleType.UInt8, OptionalDouble.empty(), List.of(unitlessBand("support")));
        stage(metadata, deflate, (x, y, w, h) -> {
            var tile = new RasterSamples(SampleType.UInt8, w * h);
            for (int row = 0; row < h; row++) {
                System.arraycopy(samples, (y + row) * width + x, tile.bytes(), row * w, w);
            }
            return tile;
        });
    }

    private RasterGrid grid(double originX, double originY, double resolution, int width, int height,
                            boolean absoluteHeight)
            throws IOException {
        int epsg = crs.identity().horizontal().orElseThrow().epsg();
        var vertical = OptionalInt.empty();
        if (absoluteHeight && crs.identity().vertical().isPresent()) {
            vertical = OptionalInt.of(crs.identity().vertical().get().epsg());
        }
        var keys = isProjected() ? GeoKeys.projected(epsg, vertical) : GeoKeys.geographic(epsg, vertical);
        return RasterGrid.of(width, height, originX, originY + height * resolution, resolution, -resolution, keys);
    }

    RasterMetadata.BandMetadata valueBand(String name, Dimension dimension) throws IOException {
        return band(name, dimension == Dimension.Intensity ? Optional.empty() : crs.heightUnit());
    }

    static RasterMetadata.BandMetadata unitlessBand(String name) {
        return band(name, Optional.of("1"));
    }

    private static RasterMetadata.BandMetadata band(String name, Optional<String> unit) {
        return new RasterMetadata.BandMetadata(Optional.of(name), OptionalDouble.empty(), OptionalDouble.empty(),
                unit, Optional.empty());
    }

    private static int tileSize(int size) {
        // TIFF pads edge tiles to their full size, even for a single row or column.
        return Math.min(256, Math.ceilDiv(size, 16) * 16);
    }

    // The pipeline publishes this file only after it has also prepared the other outputs.
    private void stage(RasterMetadata metadata, boolean deflate, RasterWriter.Tiles tiles) throws IOException {
        checkInterrupted();
        Files.createDirectories(target.getParent());
        temporary = Files.createTempFile(target.getParent(), ".pointcloud-", ".tif.part");
        var options = new RasterWriter.Options(RasterWriter.Container.AUTO, false,
                deflate ? TiffCompression.DEFLATE : TiffCompression.NONE, 1,
                tileSize(metadata.width()), tileSize(metadata.height()),
                RasterWriter.Overview.NEAREST, true);
        RasterWriter.write(temporary, metadata, options, tiles);
        checkInterrupted();
    }

    void finish() throws IOException {
        publishPrepared();
        discardTemporary();
    }

    Path target() {
        return target;
    }

    Path temporary() {
        return temporary;
    }

    boolean overwrite() {
        return overwrite;
    }

    void publishPrepared() throws IOException {
        checkInterrupted();
        checkTarget();
        if (overwrite) {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            temporary = null;
        } else {
            Files.createLink(target, temporary);
        }
    }

    private void checkTarget() throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (input != null && Files.exists(target) && Files.isSameFile(input, target)) {
                throw new IOException("Point input and GeoTIFF output refer to the same file");
            }
            if (!overwrite) {
                throw new FileAlreadyExistsException(target.toString());
            }
        }
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("GeoTIFF output cancelled");
        }
    }

    @Override
    public void close() throws IOException {
        discardTemporary();
    }

    private void discardTemporary() throws IOException {
        if (temporary != null) {
            Files.deleteIfExists(temporary);
            temporary = null;
        }
    }
}
