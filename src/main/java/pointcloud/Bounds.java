package pointcloud;

import com.github.mreutegg.laszip4j.laszip.LazDecoder;

import java.util.regex.Pattern;

/** One inclusive box in the point coordinates of the source. */
record Bounds(double minX, double maxX, double minY, double maxY, double minZ, double maxZ, boolean hasZ) {
    private static final String INTERVAL = "\\s*\\[\\s*(" + Expression.NUMBER + ")\\s*,\\s*("
            + Expression.NUMBER + ")\\s*]\\s*";
    private static final Pattern BOX = Pattern.compile("\\s*\\(" + INTERVAL + "," + INTERVAL
            + "(?:," + INTERVAL + ")?\\)\\s*");

    static Bounds parse(String value) {
        var box = BOX.matcher(value);
        if (!box.matches()) {
            throw new IllegalArgumentException("bounds must be one PDAL 2D or 3D box");
        }
        double minX = Expression.finite(box.group(1));
        double maxX = Expression.finite(box.group(2));
        double minY = Expression.finite(box.group(3));
        double maxY = Expression.finite(box.group(4));
        boolean hasZ = box.group(5) != null;
        double minZ = hasZ ? Expression.finite(box.group(5)) : 0;
        double maxZ = hasZ ? Expression.finite(box.group(6)) : 0;
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("bounds minimum exceeds maximum");
        }
        return new Bounds(minX, maxX, minY, maxY, minZ, maxZ, hasZ);
    }

    boolean contains(PointBatch batch, int point) {
        double x = batch.x(point);
        double y = batch.y(point);
        if (!(minX <= x && x <= maxX && minY <= y && y <= maxY)) {
            return false;
        }
        if (!hasZ) {
            return true;
        }
        double z = batch.z(point);
        return minZ <= z && z <= maxZ;
    }

    boolean intersects(double lowX, double highX, double lowY, double highY, double lowZ, double highZ) {
        return lowX <= maxX && minX <= highX && lowY <= maxY && minY <= highY
                && (!hasZ || lowZ <= maxZ && minZ <= highZ);
    }

    LazDecoder.RawBounds raw(LasHeader header) {
        long x0 = rawBoundary(header, 0, minX, false);
        long x1 = rawBoundary(header, 0, maxX, true) - 1;
        long y0 = rawBoundary(header, 1, minY, false);
        long y1 = rawBoundary(header, 1, maxY, true) - 1;
        long z0 = hasZ ? rawBoundary(header, 2, minZ, false) : Integer.MIN_VALUE;
        long z1 = hasZ ? rawBoundary(header, 2, maxZ, true) - 1 : Integer.MAX_VALUE;
        if (x0 > x1 || y0 > y1 || z0 > z1) {
            return new LazDecoder.RawBounds(1, 0, 0, 0, 0, 0);
        }
        return new LazDecoder.RawBounds((int) x0, (int) x1, (int) y0, (int) y1, (int) z0, (int) z1);
    }

    private static long rawBoundary(LasHeader header, int axis, double limit, boolean exclusive) {
        // Search the exact monotone LAS transform, including rounding and repeated doubles.
        long low = Integer.MIN_VALUE;
        long high = (long) Integer.MAX_VALUE + 1;
        while (low < high) {
            long middle = low + ((high - low) >>> 1);
            double value = header.coordinate(axis, (int) middle);
            if (value < limit || exclusive && value == limit) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }
}
