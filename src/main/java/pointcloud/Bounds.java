package pointcloud;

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
}
