package pointcloud;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.BitSet;

/** Marks points with too few other records strictly within a three-dimensional radius. */
final class RadiusOutliers {
    private static final int MAX_POINTS = 4_000_000;
    private static final int[] NEIGHBOR_STEPS = {0, -1, 1};

    private final double radius;
    private final double radiusSquared;
    private final int minK;
    private final double scaleX;
    private final double scaleY;
    private final double scaleZ;
    private int[] x = new int[1024];
    private int[] y = new int[1024];
    private int[] z = new int[1024];
    private int size;
    private BitSet marks;

    RadiusOutliers(LasHeader header, double radius, int minK) {
        this.radius = radius;
        radiusSquared = radius * radius;
        this.minK = minK;
        scaleX = header.scale(0);
        scaleY = header.scale(1);
        scaleZ = header.scale(2);
    }

    void add(PointBatch batch, int point) throws IOException {
        if (size == MAX_POINTS) {
            throw new IOException("radius outlier supports at most " + MAX_POINTS + " points");
        }
        if (size == x.length) {
            int capacity = Math.min(MAX_POINTS, size * 2);
            x = Arrays.copyOf(x, capacity);
            y = Arrays.copyOf(y, capacity);
            z = Arrays.copyOf(z, capacity);
        }
        x[size] = batch.rawX(point);
        y[size] = batch.rawY(point);
        z[size] = batch.rawZ(point);
        size++;
    }

    long prepare() throws IOException {
        checkInterrupted();
        marks = new BitSet(size);
        if (minK == 0 || size == 0) {
            return 0;
        }
        if (minK >= size) {
            marks.set(0, size);
            return 0;
        }
        long start = System.nanoTime();
        var grid = new Grid();
        long indexTime = System.nanoTime() - start;
        for (int point = 0; point < size; point++) {
            if ((point & 4095) == 0) {
                checkInterrupted();
            }
            if (!grid.hasEnoughNeighbors(point)) {
                marks.set(point);
            }
        }
        return indexTime;
    }

    int size() {
        return size;
    }

    int markedCount() {
        return marks.cardinality();
    }

    boolean marked(int ordinal, PointBatch batch, int point) throws IOException {
        if (ordinal >= size || x[ordinal] != batch.rawX(point) || y[ordinal] != batch.rawY(point)
                || z[ordinal] != batch.rawZ(point)) {
            throw new IOException("input changed between outlier scans at selected point " + ordinal);
        }
        return marks.get(ordinal);
    }

    private long cellWidth(double scale) {
        return Math.max(1L, (long) Math.min(0x1p32, Math.ceil(radius / scale)));
    }

    private boolean withinRadius(int a, int b) {
        double dx = ((long) x[a] - x[b]) * scaleX;
        double dy = ((long) y[a] - y[b]) * scaleY;
        double dz = ((long) z[a] - z[b]) * scaleZ;
        if (radiusSquared >= Double.MIN_NORMAL && Double.isFinite(radiusSquared)) {
            return dx * dx + dy * dy + dz * dz < radiusSquared;
        }
        // Hypot keeps the comparison meaningful when squaring the radius underflows or overflows.
        return Math.hypot(Math.hypot(dx, dy), dz) < radius;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("radius outlier processing cancelled");
        }
    }

    /** Open-addressed cells reference the first point in their chain using one-based IDs. */
    private final class Grid {
        private final int[] cellX = new int[size];
        private final int[] cellY = new int[size];
        private final int[] cellZ = new int[size];
        private final int[] next = new int[size];
        private final int[] heads = new int[Integer.highestOneBit(2 * size - 1) << 1];
        private final int mask = heads.length - 1;

        Grid() throws InterruptedIOException {
            long widthX = cellWidth(scaleX);
            long widthY = cellWidth(scaleY);
            long widthZ = cellWidth(scaleZ);
            for (int point = 0; point < size; point++) {
                if ((point & 4095) == 0) {
                    checkInterrupted();
                }
                cellX[point] = (int) Math.floorDiv(x[point], widthX);
                cellY[point] = (int) Math.floorDiv(y[point], widthY);
                cellZ[point] = (int) Math.floorDiv(z[point], widthZ);
                int slot = findCell(cellX[point], cellY[point], cellZ[point]);
                next[point] = heads[slot];
                heads[slot] = point + 1;
            }
        }

        private int findCell(int x, int y, int z) {
            int hash = x * 0x9e3779b9 ^ y * 0x85ebca77 ^ z * 0xc2b2ae3d;
            hash = (hash ^ (hash >>> 16)) * 0x7feb352d;
            int slot = (hash ^ (hash >>> 15)) & mask;
            while (heads[slot] != 0) {
                int first = heads[slot] - 1;
                if (cellX[first] == x && cellY[first] == y && cellZ[first] == z) {
                    break;
                }
                slot = (slot + 1) & mask;
            }
            return slot;
        }

        boolean hasEnoughNeighbors(int point) throws InterruptedIOException {
            int neighbors = 0;
            int visited = 0;
            for (int dx : NEIGHBOR_STEPS) {
                long cx = (long) cellX[point] + dx;
                if ((int) cx != cx) {
                    continue;
                }
                for (int dy : NEIGHBOR_STEPS) {
                    long cy = (long) cellY[point] + dy;
                    if ((int) cy != cy) {
                        continue;
                    }
                    for (int dz : NEIGHBOR_STEPS) {
                        long cz = (long) cellZ[point] + dz;
                        if ((int) cz != cz) {
                            continue;
                        }
                        int head = heads[findCell((int) cx, (int) cy, (int) cz)];
                        while (head != 0) {
                            int candidate = head - 1;
                            if ((++visited & 4095) == 0) {
                                checkInterrupted();
                            }
                            if (candidate != point && withinRadius(point, candidate) && ++neighbors == minK) {
                                return true;
                            }
                            head = next[candidate];
                        }
                    }
                }
            }
            return false;
        }
    }
}
