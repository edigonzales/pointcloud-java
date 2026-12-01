package pointcloud;

import org.tinfour.common.GeometricOperations;
import org.tinfour.common.IIncrementalTinNavigator;
import org.tinfour.common.IQuadEdge;
import org.tinfour.common.Thresholds;
import org.tinfour.common.Vertex;
import org.tinfour.semivirtual.SemiVirtualIncrementalTin;

import java.io.IOException;

/** Samples a shared terrain TIN at the original XY of each LAS point. */
final class HagTin implements AutoCloseable {
    private final TinSupport support;
    private final double scaleX;
    private final double scaleY;
    private final double maxEdge;
    private SemiVirtualIncrementalTin tin;
    private IIncrementalTinNavigator navigator;
    private GeometricOperations geometry;

    HagTin(LasHeader header, double maxEdge) {
        support = new TinSupport(header, "Ground TIN", true);
        scaleX = header.scale(0);
        scaleY = header.scale(1);
        this.maxEdge = maxEdge;
    }

    void add(PointBatch batch, int point) throws IOException {
        support.add(batch, point);
    }

    void prepare() throws IOException {
        var vertices = support.vertices();
        if (vertices.size() >= 3) {
            // Check collinearity on the raw grid before rounding XY for the triangulator.
            var first = vertices.get(0);
            var second = vertices.get(1);
            geometry = new GeometricOperations(new Thresholds(support.tinSpacing()));
            int next = 2;
            while (next < vertices.size()) {
                if ((next & 4095) == 0) {
                    support.checkInterrupted();
                }
                var vertex = vertices.get(next);
                if (orientation(first, second, support.rawX(vertex), support.rawY(vertex)) != 0) {
                    break;
                }
                next++;
            }
            if (next == vertices.size()) {
                support.checkInterrupted();
                throw new IOException("Ground TIN requires at least three non-collinear support points");
            }
        }
        tin = support.triangulate(false, true);
        navigator = tin.getNavigator();
    }

    double elevation(PointBatch batch, int point) throws IOException {
        support.checkInterrupted();
        int x = batch.rawX(point);
        int y = batch.rawY(point);
        double localX = support.pointX(x);
        double localY = support.pointY(y);
        if (!Double.isFinite(localX) || !Double.isFinite(localY)) {
            throw new IOException("Nonfinite local ground TIN coordinates");
        }
        IQuadEdge edge = navigator.getNeighborEdge(localX, localY);
        if (edge.getForward().getB() == null) {
            if (orientation(edge.getA(), edge.getB(), x, y) > 0) {
                return Double.NaN;
            }
            // Check the interior face even when the rounded XY was placed just outside the hull.
            edge = edge.getDual();
        }
        for (int crossed = 0; ; crossed++) {
            var forward = edge.getForward();
            Vertex a = edge.getA();
            Vertex b = edge.getB();
            Vertex c = forward.getB();
            if (c == null) {
                return Double.NaN;
            }
            if (matches(a, x, y)) {
                return support.height(a);
            }
            if (matches(b, x, y)) {
                return support.height(b);
            }
            if (matches(c, x, y)) {
                return support.height(c);
            }
            double area = orientation(a, b, support.rawX(c), support.rawY(c));
            if (area == 0) {
                throw new IOException("Ground TIN contains a degenerate face on the LAS XY grid");
            }
            double sign = Math.copySign(1, area);
            double wa = orientation(b, c, x, y) * sign;
            double wb = orientation(c, a, x, y) * sign;
            double wc = orientation(a, b, x, y) * sign;
            if (wa >= 0 && wb >= 0 && wc >= 0) {
                boolean supported = supports(a, b, c);
                if (wa == 0) {
                    return edgeElevation(forward, b, c, x, y, supported);
                }
                if (wb == 0) {
                    return edgeElevation(edge.getReverse(), c, a, x, y, supported);
                }
                if (wc == 0) {
                    return edgeElevation(edge, a, b, x, y, supported);
                }
                return supported ? interpolate(a, b, c, wa, wb, wc) : Double.NaN;
            }
            // The weighted containment test is exact on the raw grid. Follow an adjacent
            // face when rounding XY for the navigator placed the query across an edge.
            edge = (wa < 0 ? forward : wb < 0 ? edge.getReverse() : edge).getDual();
            support.checkInterrupted();
            if (crossed >= 2 * support.vertices().size()) {
                throw new IOException("Ground TIN point location did not converge");
            }
        }
    }

    private boolean matches(Vertex vertex, int x, int y) {
        return support.rawX(vertex) == x && support.rawY(vertex) == y;
    }

    private double orientation(Vertex a, Vertex b, int x, int y) {
        int ax = support.rawX(a);
        int ay = support.rawY(a);
        int bx = support.rawX(b);
        int by = support.rawY(b);
        double p = (double) ((long) bx - ax) * ((long) y - ay);
        double q = (double) ((long) by - ay) * ((long) x - ax);
        // Products below 2^53 are exact on the integer grid. Wider products use
        // Tinfour's extended arithmetic so cancellation cannot change a face sign.
        return Math.abs(p) < 0x1p53 && Math.abs(q) < 0x1p53 ? p - q : geometry.halfPlane(ax, ay, bx, by, x, y);
    }

    private boolean supports(Vertex a, Vertex b, Vertex c) {
        return !Double.isFinite(maxEdge)
                || (edgeLength(a, b) <= maxEdge && edgeLength(b, c) <= maxEdge && edgeLength(c, a) <= maxEdge);
    }

    private double edgeLength(Vertex a, Vertex b) {
        return Math.hypot(((long) support.rawX(a) - support.rawX(b)) * scaleX,
                ((long) support.rawY(a) - support.rawY(b)) * scaleY);
    }

    private double edgeElevation(IQuadEdge edge, Vertex a, Vertex b, int x, int y, boolean supported)
            throws IOException {
        if (!supported) {
            Vertex other = edge.getDual().getForward().getB();
            if (other == null || !supports(a, b, other)) {
                return Double.NaN;
            }
        }
        // The two incident faces give the same line interpolation. Canonical endpoint
        // order keeps its rounding independent of which face the navigator reached.
        if (a.getIndex() > b.getIndex()) {
            Vertex swap = a;
            a = b;
            b = swap;
        }
        int ax = support.rawX(a);
        int ay = support.rawY(a);
        long dx = (long) support.rawX(b) - ax;
        long dy = (long) support.rawY(b) - ay;
        double t = Math.abs(dx) >= Math.abs(dy) ? ((long) x - ax) / (double) dx : ((long) y - ay) / (double) dy;
        double za = support.height(a);
        double zb = support.height(b);
        double delta = zb - za;
        return finite(Double.isFinite(delta) ? Math.fma(t, delta, za) : (1 - t) * za + t * zb);
    }

    private double interpolate(Vertex a, Vertex b, Vertex c, double wa, double wb, double wc) throws IOException {
        double sum = wa + wb + wc;
        double za = support.height(a);
        double zb = support.height(b);
        double zc = support.height(c);
        double db = zb - za;
        double dc = zc - za;
        return finite(Double.isFinite(db) && Double.isFinite(dc)
                ? Math.fma(wc / sum, dc, Math.fma(wb / sum, db, za))
                : (wa / sum) * za + (wb / sum) * zb + (wc / sum) * zc);
    }

    private static double finite(double elevation) throws IOException {
        if (!Double.isFinite(elevation)) {
            throw new IOException("Nonfinite ground TIN elevation");
        }
        return elevation;
    }

    int supportPoints() {
        return support.selected();
    }

    int uniqueSupportPoints() {
        return support.vertices().size();
    }

    @Override
    public void close() {
        if (tin != null) {
            tin.dispose();
            tin = null;
            navigator = null;
        }
    }
}
