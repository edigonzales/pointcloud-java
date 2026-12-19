package pointcloud;

import ch.so.agi.crs.CrsCatalog;
import ch.so.agi.raster.RasterGrid;
import ch.so.agi.raster.RasterMetadata;
import ch.so.agi.raster.RasterReader;
import ch.so.agi.raster.SampleType;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static ch.so.agi.crs.CrsCatalog.Compatibility.MATCH;

/** One band at native resolution, detached from the file before the first point is processed. */
final class HagDem {
    private static final int MAX_CELLS = 4_000_000;

    private final RasterGrid grid;
    private final double[] elevations;

    private HagDem(RasterGrid grid, double[] elevations) {
        this.grid = grid;
        this.elevations = elevations;
    }

    static HagDem load(Path raster, int band, LasHeader header, PositionalSource source) throws IOException {
        checkInterrupted();
        if (!Files.isRegularFile(raster)) {
            throw new IOException("DEM is not a regular file: " + raster);
        }
        try (var reader = RasterReader.open(raster)) {
            var metadata = reader.metadata();
            if ((long) metadata.width() * metadata.height() > MAX_CELLS) {
                throw new IOException("DEM exceeds " + MAX_CELLS + " cells");
            }
            if (band < 1 || band > metadata.bandCount()) {
                throw new IOException("DEM band outside available range: " + band);
            }
            var grid = RasterGrid.from(metadata);
            var selected = metadata.bands().get(band - 1);
            checkCrs(metadata, selected, header, source);

            double scale = selected.scale().orElse(1);
            double offset = selected.offset().orElse(0);
            // GDAL stores the scale and offset of a single vertical band in the GeoTIFF Z mapping.
            var ref = grid.reference();
            if (metadata.bandCount() == 1 && grid.geoKeys().verticalEpsg().isPresent()
                    && selected.scale().isEmpty() && selected.offset().isEmpty()
                    && (ref.scaleZ() != 0 || ref.offsetZ() != 0)) {
                scale = ref.scaleZ();
                offset = ref.offsetZ();
            }
            var samples = reader.readBand(band - 1, 0, 0, grid.width(), grid.height());
            double[] values = samples.type() == SampleType.Float64 ? samples.doubles() : new double[samples.size()];
            for (int i = 0; i < values.length; i++) {
                if (i % 65536 == 0) checkInterrupted();
                double raw = samples.value(i);
                if (!metadata.isValidSample(raw)) {
                    values[i] = Double.NaN;
                    continue;
                }
                double elevation = raw * scale + offset;
                if (!Double.isFinite(elevation)) throw new IOException("Nonfinite scaled DEM elevation");
                values[i] = elevation;
            }
            checkInterrupted();
            return new HagDem(grid, values);
        } catch (IllegalArgumentException e) {
            throw new IOException("Cannot read DEM " + raster + ": " + e.getMessage(), e);
        }
    }

    double elevation(double x, double y) {
        int column = grid.column(x);
        int row = grid.row(y);
        return column < 0 || row < 0 ? Double.NaN : elevations[row * grid.width() + column];
    }

    private static void checkCrs(RasterMetadata metadata, RasterMetadata.BandMetadata band,
                                 LasHeader header, PositionalSource source) throws IOException {
        var keys = metadata.geoKeys();
        if (keys.shortValue(1024).orElse(0) == 0) throw new IOException("Missing DEM model type");
        var catalog = CrsCatalog.load();
        var las = LasCrs.read(header, source, catalog);
        var dem = catalog.identify(keys);
        var comparison = las.identity().compare(dem);
        if (comparison.horizontal() != MATCH) {
            throw new IOException("DEM horizontal CRS differs from LAS horizontal CRS or is unresolved");
        }
        if (comparison.bothVerticalDeclared() && comparison.vertical() != MATCH) {
            throw new IOException("DEM vertical CRS differs from LAS vertical CRS or is unresolved");
        }
        las.heightUnit();
        if ((dem.verticalDeclared() || keys.shortValue(4098).orElse(0) != 0) && dem.vertical().isEmpty()) {
            throw new IOException("Cannot resolve DEM vertical CRS or datum");
        }
        int unit = keys.shortValue(4099).orElse(0);
        if (unit != 0 && unit != 9001) throw new IOException("Unsupported DEM height unit " + unit);
        if (band.unit().isPresent()) {
            switch (band.unit().get().strip().toLowerCase(Locale.ROOT)) {
                case "m", "metre", "metres", "meter", "meters" -> { }
                default -> throw new IOException("Unsupported DEM band unit " + band.unit().get());
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("DEM loading interrupted");
        }
    }
}
