package pointcloud;

import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.AbstractNode;
import org.locationtech.jts.index.strtree.Boundable;
import org.locationtech.jts.index.strtree.ItemBoundable;
import org.locationtech.jts.index.strtree.STRtree;
import org.tinfour.common.GeometricOperations;
import org.tinfour.common.Thresholds;
import org.tinfour.common.Vertex;
import org.tinfour.semivirtual.SemiVirtualIncrementalTin;

import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

import static pointcloud.GeoTiffOutput.checkInterrupted;

/** Builds an XY Delaunay mesh over selected LAS points and samples it at pixel centres. */
final class TerrainWriter {
    private static final byte TIN_SUPPORT = 1;
    private static final byte NEAREST_SUPPORT = 2;

    record Grid(double originX, double originY, double resolution, int width, int height,
                double maxEdge, double nodata, boolean deflate, boolean fillNearest) {
        Grid(double originX, double originY, double resolution, int width, int height,
             double maxEdge, double nodata, boolean deflate) {
            this(originX, originY, resolution, width, height, maxEdge, nodata, deflate, false);
        }

        Grid {
            GeoTiffOutput.validateGrid(originX, originY, resolution, width, height);
            if (maxEdge <= 0) {
                throw new IllegalArgumentException("max_triangle_edge_length must be positive");
            }
        }
    }

    private final GeoTiffOutput output;
    private final Grid grid;
    private final TinSupport points;

    TerrainWriter(GeoTiffOutput output, Grid grid, LasHeader header) throws IOException {
        if (!output.isProjected()) {
            throw new IOException("DTM requires a projected horizontal LAS CRS");
        }
        this.output = output;
        this.grid = grid;
        points = new TinSupport(header, "DTM", false);
    }

    void add(PointBatch batch, int point) throws IOException {
        points.add(batch, point);
    }

    Pipeline.TerrainStatistics prepare(boolean sourceFinished, GeoTiffOutput support) throws IOException {
        if (!sourceFinished) {
            throw new IOException("GeoTIFF output requires a complete source scan");
        }
        checkInterrupted();
        if (grid.fillNearest && points.vertices().isEmpty()) {
            throw new IOException("fill_nodata requires at least one selected support point");
        }
        double nodata = grid.fillNearest ? Double.NaN : grid.nodata;
        var samples = new double[grid.width * grid.height];
        Arrays.fill(samples, nodata);
        rasterize(samples);
        byte[] supportSamples = support == null ? null : new byte[samples.length];
        Integer filledNearest = null;
        int covered = 0;
        if (grid.fillNearest) {
            filledNearest = fillNearest(samples, supportSamples);
            covered = samples.length;
        } else {
            for (int cell = 0; cell < samples.length; cell++) {
                if (samples[cell] != nodata) {
                    covered++;
                    if (supportSamples != null) {
                        supportSamples[cell] = TIN_SUPPORT;
                    }
                }
            }
        }
        output.prepare(grid.originX, grid.originY, grid.resolution, grid.width, grid.height,
                new double[][]{samples}, List.of(output.valueBand("elevation", Dimension.Z)), true,
                nodata, grid.deflate);
        if (support != null) {
            support.prepareSupport(grid.originX, grid.originY, grid.resolution, grid.width, grid.height,
                    supportSamples, grid.deflate);
        }
        return new Pipeline.TerrainStatistics(points.vertices().size(), covered, samples.length - covered, filledNearest);
    }

    private void rasterize(double[] samples) throws IOException {
        double centerX = localX(grid.originX) + grid.resolution / 2;
        double centerY = localY(grid.originY) + grid.resolution / 2;
        if (!Double.isFinite(centerX) || !Double.isFinite(centerY)) {
            throw new IOException("Nonfinite local DTM raster origin");
        }
        var visited = new BitSet(points.vertices().size());
        var raw = triangulateRaw();
        if (raw != null) {
            points.discardRawCoordinates();
            if (raw.edges == 0) {
                return;
            }
            var geometry = new GeometricOperations(new Thresholds(tinSpacing()));
            for (int edge = 0; edge < raw.edges; edge += 3) {
                if ((edge & 4095) == 0) {
                    checkInterrupted();
                }
                rasterizeFace(visited, vertex(raw.triangles[edge]), vertex(raw.triangles[edge + 1]),
                        vertex(raw.triangles[edge + 2]), centerX, centerY, geometry, samples);
            }
        } else {
            var tin = points.triangulate(grid.fillNearest, false);
            if (tin == null) {
                return;
            }
            try {
                var geometry = new GeometricOperations(tin.getThresholds());
                int faces = 0;
                for (var triangle : tin.triangles()) {
                    if ((++faces & 4095) == 0) {
                        checkInterrupted();
                    }
                    rasterizeFace(visited, triangle.getVertexA(), triangle.getVertexB(), triangle.getVertexC(),
                            centerX, centerY, geometry, samples);
                }
            } finally {
                tin.dispose();
            }
        }
        if (visited.cardinality() != points.vertices().size()) {
            throw new IOException("Triangulation merged distinct LAS XY coordinates");
        }
    }

    private void rasterizeFace(BitSet visited, Vertex a, Vertex b, Vertex c, double centerX, double centerY,
                               GeometricOperations geometry, double[] samples) throws IOException {
        markSupport(visited, a);
        markSupport(visited, b);
        markSupport(visited, c);
        sampleTriangle(a, b, c, centerX, centerY, geometry, samples);
    }

    RawDelaunay triangulateRaw() throws IOException {
        return points.triangulateRaw(grid.fillNearest);
    }

    Vertex vertex(int index) {
        return points.vertices().get(index);
    }

    private int fillNearest(double[] samples, byte[] supportSamples) throws IOException {
        NearestGround nearest = null;
        double centerX = localX(grid.originX) + grid.resolution / 2;
        double centerY = localY(grid.originY) + grid.resolution / 2;
        int filled = 0;
        for (int cell = 0; cell < samples.length; cell++) {
            if ((cell & 4095) == 0) {
                checkInterrupted();
            }
            boolean missing = Double.isNaN(samples[cell]);
            if (missing) {
                double x = Math.fma(cell % grid.width, grid.resolution, centerX);
                double y = Math.fma(grid.height - 1 - cell / grid.width, grid.resolution, centerY);
                if (!Double.isFinite(x) || !Double.isFinite(y)) {
                    throw new IOException("Nonfinite local DTM raster cell " + cell);
                }
                if (nearest == null) {
                    nearest = new NearestGround(points.vertices());
                }
                samples[cell] = height(nearest.find(x, y));
                filled++;
            }
            if (!Double.isFinite(samples[cell])) {
                throw new IOException("Nonfinite DTM height at raster cell " + cell);
            }
            if (supportSamples != null) {
                supportSamples[cell] = missing ? NEAREST_SUPPORT : TIN_SUPPORT;
            }
        }
        return filled;
    }

    /** Searches the packed tree, preserving file order when two support points are equally near. */
    private static final class NearestGround {
        private static final double SAFE_COORDINATE = Double.MAX_VALUE / 4;
        private final AbstractNode root;
        private final boolean wideIndex;
        private Vertex best;
        private double bestDistance;
        private double x;
        private double y;
        private double scale;
        private int visited;

        NearestGround(List<Vertex> vertices) throws IOException {
            var index = new STRtree();
            int count = 0;
            for (var vertex : vertices) {
                if ((count++ & 4095) == 0) {
                    checkInterrupted();
                }
                index.insert(new Envelope(vertex.x, vertex.x, vertex.y, vertex.y), vertex);
            }
            root = index.getRoot();
            checkInterrupted();
            var bounds = (Envelope) root.getBounds();
            wideIndex = Math.max(Math.abs(bounds.getMinX()), Math.abs(bounds.getMaxX())) > SAFE_COORDINATE
                    || Math.max(Math.abs(bounds.getMinY()), Math.abs(bounds.getMaxY())) > SAFE_COORDINATE;
        }

        Vertex find(double centerX, double centerY) throws IOException {
            // A common power-of-two scale keeps subtraction and hypot finite for extreme inputs.
            scale = wideIndex || Math.abs(centerX) > SAFE_COORDINATE || Math.abs(centerY) > SAFE_COORDINATE ? 0.25 : 1;
            x = centerX * scale;
            y = centerY * scale;
            // Nearby cells often share a donor. Use the previous one as an initial upper bound.
            bestDistance = best == null ? Double.POSITIVE_INFINITY : Math.hypot(best.x * scale - x, best.y * scale - y);
            search(root);
            return best;
        }

        private void search(Boundable boundable) throws IOException {
            if ((++visited & 4095) == 0) {
                checkInterrupted();
            }
            var bounds = (Envelope) boundable.getBounds();
            double dx = Math.max(0, Math.max(bounds.getMinX() * scale - x, x - bounds.getMaxX() * scale));
            double dy = Math.max(0, Math.max(bounds.getMinY() * scale - y, y - bounds.getMaxY() * scale));
            double distance = Math.hypot(dx, dy);
            if (distance > bestDistance) {
                return;
            }
            if (boundable instanceof ItemBoundable item) {
                var vertex = (Vertex) item.getItem();
                if (best == null || distance < bestDistance || vertex.getIndex() < best.getIndex()) {
                    best = vertex;
                    bestDistance = distance;
                }
            } else {
                for (Object child : ((AbstractNode) boundable).getChildBoundables()) {
                    search((Boundable) child);
                }
            }
        }
    }

    private void markSupport(BitSet visited, Vertex vertex) throws IOException {
        int index = vertex.getIndex();
        if (index < 0 || index >= points.vertices().size() || vertex(index) != vertex) {
            throw new IOException("Triangulation merged distinct LAS XY coordinates");
        }
        visited.set(index);
    }

    SemiVirtualIncrementalTin triangulate() throws IOException {
        return points.triangulate(false, true);
    }

    double tinSpacing() {
        return points.tinSpacing();
    }

    double localX(double x) {
        return points.localX(x);
    }

    double localY(double y) {
        return points.localY(y);
    }

    double height(Vertex vertex) {
        return points.height(vertex);
    }

    private void sampleTriangle(Vertex a, Vertex b, Vertex c, double centerX, double centerY,
                                GeometricOperations geometry, double[] samples) throws IOException {
        double minX = Math.min(a.x, Math.min(b.x, c.x));
        double maxX = Math.max(a.x, Math.max(b.x, c.x));
        double minY = Math.min(a.y, Math.min(b.y, c.y));
        double maxY = Math.max(a.y, Math.max(b.y, c.y));
        double resolution = grid.resolution;
        if (maxX < centerX || minX > Math.fma(grid.width - 1, resolution, centerX)) {
            return;
        }
        int bottom = Math.max(0, (int) Math.ceil(Math.nextDown((minY - centerY) / resolution)));
        int top = Math.min(grid.height - 1, (int) Math.floor(Math.nextUp((maxY - centerY) / resolution)));
        if (bottom > top || (Double.isFinite(grid.maxEdge)
                && (edgeLength(a, b) > grid.maxEdge || edgeLength(b, c) > grid.maxEdge
                || edgeLength(c, a) > grid.maxEdge))) {
            return;
        }
        double area = geometry.orientation(a.x, a.y, b.x, b.y, c.x, c.y);
        if (area == 0) {
            return;
        }
        if (!Double.isFinite(area)) {
            throw new IOException("Nonfinite DTM triangle area");
        }
        double za = height(a);
        double zb = height(b);
        double zc = height(c);
        double db = zb - za;
        double dc = zc - za;
        for (int row = bottom; row <= top; row++) {
            if ((row & 1023) == 0) {
                checkInterrupted();
            }
            double y = Math.fma(row, resolution, centerY);
            double ab = crossing(a, b, y);
            double bc = crossing(b, c, y);
            double ca = crossing(c, a, y);
            double left = Math.min(Math.min(ab, bc), ca);
            double right = Math.max(Math.max(validCrossing(ab), validCrossing(bc)), validCrossing(ca));
            // Round the span outwards. Orientation decides containment at its edges.
            int first = Math.max(0, (int) Math.floor((left - centerX) / resolution));
            int last = Math.min(grid.width - 1, (int) Math.ceil((right - centerX) / resolution));
            int start = (grid.height - 1 - row) * grid.width;
            for (int col = first; col <= last; col++) {
                int cell = start + col;
                if ((col & 4095) == 0) {
                    checkInterrupted();
                }
                if (grid.fillNearest ? !Double.isNaN(samples[cell]) : samples[cell] != grid.nodata) {
                    continue;
                }
                double x = Math.fma(col, resolution, centerX);
                double wa = geometry.orientation(b.x, b.y, c.x, c.y, x, y) / area;
                double wb = geometry.orientation(c.x, c.y, a.x, a.y, x, y) / area;
                double wc = geometry.orientation(a.x, a.y, b.x, b.y, x, y) / area;
                if (wa >= 0 && wb >= 0 && wc >= 0) {
                    double sum = wa + wb + wc;
                    double height = Double.isFinite(db) && Double.isFinite(dc)
                            ? Math.fma(wc / sum, dc, Math.fma(wb / sum, db, za))
                            : (wa / sum) * za + (wb / sum) * zb + (wc / sum) * zc;
                    if (!Double.isFinite(height) || (!grid.fillNearest && height == grid.nodata)) {
                        throw new IOException("Nonfinite DTM height or nodata collision at raster cell " + cell);
                    }
                    samples[cell] = height;
                }
            }
        }
    }

    private static double crossing(Vertex a, Vertex b, double y) {
        if (a.y == b.y || y < Math.min(a.y, b.y) || y > Math.max(a.y, b.y)) {
            return Double.POSITIVE_INFINITY;
        }
        return Math.fma((y - a.y) / (b.y - a.y), b.x - a.x, a.x);
    }

    private static double validCrossing(double value) {
        return value == Double.POSITIVE_INFINITY ? Double.NEGATIVE_INFINITY : value;
    }

    private static double edgeLength(Vertex a, Vertex b) {
        return Math.hypot(a.x - b.x, a.y - b.y);
    }
}
