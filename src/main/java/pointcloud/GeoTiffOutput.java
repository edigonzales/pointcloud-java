package pointcloud;

import ch.so.agi.crs.CrsCatalog;

import it.geosolutions.imageio.plugins.tiff.BaselineTIFFTagSet;
import it.geosolutions.imageio.plugins.tiff.TIFFDirectory;
import it.geosolutions.imageio.plugins.tiff.TIFFField;
import it.geosolutions.imageio.plugins.tiff.TIFFTag;
import it.geosolutions.imageioimpl.plugins.tiff.TIFFImageWriterSpi;
import org.eclipse.imagen.NotAColorSpace;
import org.geotools.coverage.grid.io.imageio.geotiff.GeoTiffConstants;
import org.geotools.coverage.grid.io.imageio.geotiff.GeoTiffIIOMetadataEncoder;
import org.geotools.gce.geotiff.GeoTiffWriter;

import javax.imageio.IIOImage;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.FileImageOutputStream;
import java.awt.Transparency;
import java.awt.image.BandedSampleModel;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.DataBufferDouble;
import java.awt.image.Raster;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteOrder;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

final class GeoTiffOutput implements AutoCloseable {
    static final double NODATA = -9999;
    static final int MAX_CELLS = 1_000_000;
    private static final int PENDING_EXTRA_SAMPLES = BaselineTIFFTagSet.TAG_EXTRA_SAMPLES - 1;

    private final Path input;
    private final Path target;
    private final boolean overwrite;
    private final CrsCatalog.Identity crs;
    private Path temporary;

    GeoTiffOutput(Path input, Path target, boolean overwrite, LasHeader header, PositionalSource source)
            throws IOException {
        this.input = input;
        this.target = target.toAbsolutePath();
        this.overwrite = overwrite;
        checkTarget();
        crs = LasCrs.read(header, source, CrsCatalog.load());
        if (crs.horizontal().isEmpty()) {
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
        return crs.horizontal().orElseThrow().kind() == CrsCatalog.Kind.PROJECTED;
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
                 double[][] bands, List<String> names, double nodata, boolean deflate) throws IOException {
        var sampleModel = new BandedSampleModel(DataBuffer.TYPE_DOUBLE, width, height, bands.length);
        var data = new DataBufferDouble(bands, width * height);
        var raster = Raster.createWritableRaster(sampleModel, data, null);
        var colors = new ComponentColorModel(new NotAColorSpace(bands.length), false, false,
                Transparency.OPAQUE, DataBuffer.TYPE_DOUBLE);
        prepareImage(originX, originY, resolution, new BufferedImage(colors, raster, false, null),
                names, nodata, deflate);
    }

    void prepareSupport(double originX, double originY, double resolution, int width, int height,
                        byte[] samples, boolean deflate) throws IOException {
        var data = new DataBufferByte(samples, samples.length);
        var raster = Raster.createInterleavedRaster(data, width, height, width, 1, new int[]{0}, null);
        var gray = ImageTypeSpecifier.createFromBufferedImageType(BufferedImage.TYPE_BYTE_GRAY).getColorModel();
        prepareImage(originX, originY, resolution, new BufferedImage(gray, raster, false, null),
                List.of("support"), Double.NaN, deflate);
    }

    private void prepareImage(double originX, double originY, double resolution, BufferedImage image,
                              List<String> names, double nodata, boolean deflate) throws IOException {
        checkInterrupted();
        Files.createDirectories(target.getParent());
        temporary = Files.createTempFile(target.getParent(), ".pointcloud-", ".tif.part");
        write(temporary, crs, originX, originY, resolution, image, names, nodata, deflate);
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

    /** Encode a north-up raster backed by the caller's sample arrays. */
    private static void write(Path target, CrsCatalog.Identity crs, double originX, double originY,
                              double resolution, BufferedImage image,
                              List<String> bandNames, double nodata, boolean deflate) throws IOException {
        int extraSamples = image.getSampleModel().getNumBands() - 1;
        var encoder = new GeoTiffIIOMetadataEncoder();
        var horizontal = crs.horizontal().orElseThrow();
        boolean projected = horizontal.kind() == CrsCatalog.Kind.PROJECTED;
        encoder.addGeoShortParam(GeoTiffConstants.GTModelTypeGeoKey, projected ? 1 : 2);
        encoder.addGeoShortParam(projected ? 3072 : 2048, horizontal.epsg());
        encoder.addGeoShortParam(GeoTiffConstants.GTRasterTypeGeoKey, GeoTiffConstants.RasterPixelIsArea);
        encoder.setModelPixelScale(resolution, resolution);
        encoder.setModelTiePoint(0, 0, originX, originY + image.getHeight() * resolution);
        if (!Double.isNaN(nodata)) {
            encoder.setNoData(nodata);
        }

        // The GeoTools metadata plus explicit numeric extra-sample tags follow Hop's GeoTiffOutput.
        var writer = new TIFFImageWriterSpi().createWriterInstance();
        try (var stream = new FileImageOutputStream(target.toFile())) {
            var params = writer.getDefaultWriteParam();
            if (deflate) {
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionType("Deflate");
            }
            var metadata = GeoTiffWriter.createGeoTiffIIOMetadata(
                    writer, ImageTypeSpecifier.createFromRenderedImage(image), encoder, params);
            var directory = TIFFDirectory.createFromMetadata(metadata);
            var tags = BaselineTIFFTagSet.getInstance();
            // The first band is grayscale and the rest are independent numeric samples.
            directory.addTIFFField(new TIFFField(tags.getTag(BaselineTIFFTagSet.TAG_PHOTOMETRIC_INTERPRETATION),
                    BaselineTIFFTagSet.PHOTOMETRIC_INTERPRETATION_BLACK_IS_ZERO));
            // The TIFF writer drops ExtraSamples for opaque images. Reserve the adjacent tag
            // while writing so declaring the numeric bands preserves IFD order.
            if (extraSamples > 0) {
                var pending = new TIFFTag("PendingExtraSamples", PENDING_EXTRA_SAMPLES, 1 << TIFFTag.TIFF_SHORT);
                directory.addTIFFField(new TIFFField(pending, TIFFTag.TIFF_SHORT, extraSamples,
                        new char[extraSamples]));
            }
            directory.addTIFFField(new TIFFField(new TIFFTag("GDAL_METADATA", 42112, 1 << TIFFTag.TIFF_ASCII),
                    TIFFTag.TIFF_ASCII, 1, new String[]{bandDescriptions(bandNames)}));
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, directory.getAsMetadata()), params);
        } finally {
            writer.dispose();
        }
        if (extraSamples > 0) {
            declareExtraSamples(target, extraSamples);
        }
    }

    private static String bandDescriptions(List<String> names) {
        var xml = new StringBuilder("<GDALMetadata>\n");
        for (int i = 0; i < names.size(); i++) {
            xml.append("  <Item name=\"DESCRIPTION\" sample=\"").append(i).append("\" role=\"description\">")
                    .append(names.get(i)).append("</Item>\n");
        }
        return xml.append("</GDALMetadata>\n").toString();
    }

    private static void declareExtraSamples(Path target, int count) throws IOException {
        try (var stream = new FileImageOutputStream(target.toFile())) {
            int byteOrder = stream.readUnsignedShort();
            if (byteOrder != 0x4949 && byteOrder != 0x4d4d) {
                throw new IOException("Invalid GeoTIFF byte order");
            }
            stream.setByteOrder(byteOrder == 0x4949 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            if (stream.readUnsignedShort() != 42) {
                throw new IOException("Expected classic TIFF for the bounded raster");
            }
            long ifdOffset = stream.readUnsignedInt();
            stream.seek(ifdOffset);
            int entries = stream.readUnsignedShort();
            for (int i = 0; i < entries; i++) {
                long position = ifdOffset + 2 + i * 12L;
                stream.seek(position);
                if (stream.readUnsignedShort() == PENDING_EXTRA_SAMPLES) {
                    if (stream.readUnsignedShort() != TIFFTag.TIFF_SHORT || stream.readUnsignedInt() != count) {
                        throw new IOException("Unexpected GeoTIFF numeric sample tag");
                    }
                    stream.seek(position);
                    stream.writeShort(BaselineTIFFTagSet.TAG_EXTRA_SAMPLES);
                    return;
                }
            }
            throw new IOException("Missing GeoTIFF numeric sample tag");
        }
    }
}
