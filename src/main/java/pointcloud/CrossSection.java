package pointcloud;

/** A closed XY strip with flat ends, in the source coordinate system. */
final class CrossSection implements Expression.Selection {
    private final double startX;
    private final double startY;
    private final double dx;
    private final double dy;
    private final double lengthSquared;
    private final double length;
    private final double crossLimit;

    CrossSection(double startX, double startY, double endX, double endY, double width) {
        this.startX = startX;
        this.startY = startY;
        dx = endX - startX;
        dy = endY - startY;
        lengthSquared = dx * dx + dy * dy;
        if (!(lengthSquared > 0) || !Double.isFinite(lengthSquared)) {
            throw new IllegalArgumentException("start and end must define a distinct, numerically representable axis");
        }
        length = Math.sqrt(lengthSquared);
        crossLimit = (width / 2) * length;
        if (!(crossLimit > 0) || !Double.isFinite(crossLimit)) {
            throw new IllegalArgumentException("width must be positive and numerically representable");
        }
    }

    @Override
    public boolean keep(PointBatch batch, int point) {
        double x = batch.x(point) - startX;
        double y = batch.y(point) - startY;
        // At the end point the dot product uses the same terms as lengthSquared.
        double along = dot(x, y);
        return along >= 0 && along <= lengthSquared && Math.abs(cross(x, y)) <= crossLimit;
    }

    double station(double x, double y) {
        double along = dot(x - startX, y - startY);
        return along == lengthSquared ? length : along / length;
    }

    double offset(double x, double y) {
        return cross(x - startX, y - startY) / length;
    }

    private double dot(double x, double y) {
        return x * dx + y * dy;
    }

    private double cross(double x, double y) {
        return dx * y - dy * x;
    }
}
