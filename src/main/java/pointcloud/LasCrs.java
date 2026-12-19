package pointcloud;

import ch.so.agi.crs.CrsCatalog;
import ch.so.agi.crs.GeoKeys;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Optional;

/** Resolves projection metadata only for operations that need coordinates in a known CRS. */
record LasCrs(CrsCatalog.Identity identity, GeoKeys keys) {
    private static final int WKT = 2112;
    private static final int MAX_BYTES = 65_535;

    Optional<String> heightUnit() throws IOException {
        if ((identity.verticalDeclared() || keys.shortValue(4098).orElse(0) != 0) && identity.vertical().isEmpty()) {
            throw new IOException("Cannot resolve LAS vertical CRS or datum");
        }
        int verticalUnit = keys.shortValue(4099).orElse(0);
        if (verticalUnit != 0 && verticalUnit != 9001) {
            throw new IOException("Unsupported LAS height unit " + verticalUnit);
        }
        return verticalUnit == 9001 || identity.vertical().isPresent() ? Optional.of("m") : Optional.empty();
    }

    static LasCrs read(LasHeader header, PositionalSource source, CrsCatalog catalog) throws IOException {
        var records = new HashMap<Integer, LasHeader.VariableRecord>();
        LasHeader.RecordVisitor visitor = record -> {
            if (!record.userId().equals("LASF_Projection")) return;
            int id = record.recordId();
            if (id == WKT || id == GeoKeys.DIRECTORY || id == GeoKeys.DOUBLES || id == GeoKeys.ASCII) {
                if (records.putIfAbsent(id, record) != null) {
                    throw new IOException("Duplicate LAS projection record " + id);
                }
            }
        };
        header.visitMetadata(source, false, visitor);
        header.visitMetadata(source, true, visitor);
        if (records.containsKey(WKT)) {
            var text = payload(source, records.get(WKT));
            trimTerminator(text);
            return new LasCrs(catalog.identify(StandardCharsets.UTF_8.newDecoder().decode(text).toString()), GeoKeys.EMPTY);
        }
        if (!records.containsKey(GeoKeys.DIRECTORY)) throw new IOException("Missing LAS CRS");
        var directory = payload(source, records.get(GeoKeys.DIRECTORY));
        var parameters = payload(source, records.get(GeoKeys.DOUBLES));
        var ascii = payload(source, records.get(GeoKeys.ASCII));
        if (directory.remaining() % Short.BYTES != 0 || parameters.remaining() % Double.BYTES != 0) {
            throw new IOException("Invalid LAS GeoKey directory or double parameter length");
        }
        short[] keys = new short[directory.remaining() / Short.BYTES];
        directory.asShortBuffer().get(keys);
        double[] doubles = new double[parameters.remaining() / Double.BYTES];
        parameters.asDoubleBuffer().get(doubles);
        trimTerminator(ascii);
        try {
            var geoKeys = GeoKeys.of(keys, doubles, StandardCharsets.US_ASCII.decode(ascii).toString());
            return new LasCrs(catalog.identify(geoKeys), geoKeys);
        } catch (IOException invalid) {
            throw new IOException("Invalid LAS GeoKey directory: " + invalid.getMessage(), invalid);
        }
    }

    private static ByteBuffer payload(PositionalSource source, LasHeader.VariableRecord record) throws IOException {
        if (record == null) return ByteBuffer.allocate(0);
        if (record.length() == 0 || record.length() > MAX_BYTES) {
            throw new IOException("Invalid size of LAS projection record " + record.recordId());
        }
        return LasHeader.read(source, record.payload(), (int) record.length());
    }

    private static void trimTerminator(ByteBuffer text) {
        while (text.hasRemaining() && text.get(text.limit() - 1) == 0) {
            text.limit(text.limit() - 1);
        }
    }
}
