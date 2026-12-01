package pointcloud;

import org.tinfour.common.IMonitorWithCancellation;
import org.tinfour.common.Thresholds;
import org.tinfour.common.Vertex;
import org.tinfour.semivirtual.SemiVirtualIncrementalTin;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;

/** Collects distinct LAS XY support points with their original Double heights. */
final class TinSupport {
    private static final int MAX_POINTS = 1_000_000;

    private final LasHeader header;
    private final String label;
    private final boolean keepRaw;
    private final List<Vertex> vertices = new ArrayList<>();
    private LongKeys seen = new LongKeys();
    private double[] heights = new double[1024];
    private int[] rawXs;
    private int[] rawYs;
    private int minRawX = Integer.MAX_VALUE;
    private int maxRawX = Integer.MIN_VALUE;
    private int minRawY = Integer.MAX_VALUE;
    private int maxRawY = Integer.MIN_VALUE;
    private int selected;
    private int anchorX;
    private int anchorY;

    TinSupport(LasHeader header, String label, boolean keepRaw) {
        this.header = header;
        this.label = label;
        this.keepRaw = keepRaw;
        if (keepRaw || RawDelaunay.supports(header.scale(0), header.scale(1), 0, 0)) {
            rawXs = new int[heights.length];
            rawYs = new int[heights.length];
        }
    }

    void add(PointBatch batch, int point) throws IOException {
        if ((selected & 4095) == 0) {
            checkInterrupted();
        }
        if (selected == MAX_POINTS) {
            throw new IOException(label + " supports at most " + MAX_POINTS + " selected points");
        }
        int rawX = batch.rawX(point);
        int rawY = batch.rawY(point);
        if (selected++ == 0) {
            anchorX = rawX;
            anchorY = rawY;
        }
        long xy = ((long) rawX << 32) | Integer.toUnsignedLong(rawY);
        if (seen.add(mixXY(xy))) {
            int index = vertices.size();
            if (index == heights.length) {
                heights = Arrays.copyOf(heights, Math.min(MAX_POINTS, index * 2));
            }
            rememberRawCoordinates(index, rawX, rawY);
            double x = pointX(rawX);
            double y = pointY(rawY);
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                throw new IOException("Nonfinite local " + label + " coordinates");
            }
            // Tinfour stores Z as float. The code uses the vertex index to retrieve the Double height.
            vertices.add(new Vertex(x, y, 0, index));
            heights[index] = batch.z(point);
        }
    }

    private void rememberRawCoordinates(int index, int x, int y) {
        if (rawXs == null) {
            return;
        }
        if (!keepRaw) {
            minRawX = Math.min(minRawX, x);
            maxRawX = Math.max(maxRawX, x);
            minRawY = Math.min(minRawY, y);
            maxRawY = Math.max(maxRawY, y);
            if ((long) maxRawX - minRawX > RawDelaunay.MAX_SPAN || (long) maxRawY - minRawY > RawDelaunay.MAX_SPAN) {
                discardRawCoordinates();
                return;
            }
        }
        if (index == rawXs.length) {
            rawXs = Arrays.copyOf(rawXs, heights.length);
            rawYs = Arrays.copyOf(rawYs, heights.length);
        }
        rawXs[index] = x;
        rawYs[index] = y;
    }

    // SplitMix64's bijective finalizer mixes both packed coordinate halves before hashing.
    private static long mixXY(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    RawDelaunay triangulateRaw(boolean allowDegenerate) throws IOException {
        seen = null;
        return rawXs == null ? null : new RawDelaunay(rawXs, rawYs, vertices.size(), allowDegenerate);
    }

    void discardRawCoordinates() {
        rawXs = null;
        rawYs = null;
    }

    SemiVirtualIncrementalTin triangulate(boolean allowDegenerate, boolean validateVertices) throws IOException {
        seen = null;
        checkInterrupted();
        var tin = new SemiVirtualIncrementalTin(tinSpacing());
        try {
            if (vertices.size() < 3 || !tin.add(vertices, TIN_MONITOR)) {
                checkInterrupted();
                if (allowDegenerate) {
                    tin.dispose();
                    return null;
                }
                throw new IOException(label + " requires at least three non-collinear support points");
            }
            checkInterrupted();
            if (validateVertices) {
                int vertexCount = 0;
                for (var vertex : tin.vertices()) {
                    if ((++vertexCount & 4095) == 0) {
                        checkInterrupted();
                    }
                }
                if (vertexCount != vertices.size()) {
                    throw new IOException("Triangulation merged distinct LAS XY coordinates");
                }
            }
            return tin;
        } catch (CancellationException e) {
            tin.dispose();
            var interrupted = new InterruptedIOException(label + " triangulation cancelled");
            interrupted.initCause(e);
            throw interrupted;
        } catch (IOException | RuntimeException e) {
            tin.dispose();
            throw e;
        }
    }

    double tinSpacing() {
        double minScale = Math.min(header.scale(0), header.scale(1));
        return Math.min(0.35, minScale * (Thresholds.VERTEX_TOLERANCE_FACTOR_DEFAULT / 4));
    }

    double pointX(int rawX) {
        return ((long) rawX - anchorX) * header.scale(0);
    }

    double pointY(int rawY) {
        return ((long) rawY - anchorY) * header.scale(1);
    }

    double localX(double x) {
        return Math.fma(-(double) anchorX, header.scale(0), x - header.offset(0));
    }

    double localY(double y) {
        return Math.fma(-(double) anchorY, header.scale(1), y - header.offset(1));
    }

    int selected() {
        return selected;
    }

    List<Vertex> vertices() {
        return vertices;
    }

    double height(Vertex vertex) {
        return heights[vertex.getIndex()];
    }

    int rawX(Vertex vertex) {
        return rawXs[vertex.getIndex()];
    }

    int rawY(Vertex vertex) {
        return rawYs[vertex.getIndex()];
    }

    void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException(label + " processing cancelled");
        }
    }

    private static final IMonitorWithCancellation TIN_MONITOR = new IMonitorWithCancellation() {
        @Override public int getReportingIntervalInPercent() { return 1; }
        @Override public boolean isCanceled() { return Thread.currentThread().isInterrupted(); }
        @Override public void reportProgress(int progress) {
            // The bulk insert reports progress but does not poll isCanceled().
            if (isCanceled()) {
                throw new CancellationException();
            }
        }
        @Override public void reportDone() {}
        @Override public void postMessage(String message) {}
    };

    /** Stores the mixed key itself so resizing can reuse its bucket hash. */
    static final class LongKeys {
        private long[] table = new long[16];
        private int count;
        private boolean hasZero;

        boolean add(long key) {
            // The mix is bijective and maps zero to zero. Only the original zero needs a separate slot.
            if (key == 0) {
                if (hasZero) {
                    return false;
                }
                hasZero = true;
                return true;
            }
            int slot = findSlot(table, key);
            if (table[slot] == key) {
                return false;
            }
            if (count == table.length / 2) {
                var expanded = new long[table.length * 2];
                for (long existing : table) {
                    if (existing != 0) {
                        expanded[findSlot(expanded, existing)] = existing;
                    }
                }
                table = expanded;
                slot = findSlot(table, key);
            }
            table[slot] = key;
            count++;
            return true;
        }

        private static int findSlot(long[] slots, long key) {
            int mask = slots.length - 1;
            int slot = (int) key & mask;
            while (slots[slot] != 0 && slots[slot] != key) {
                slot = (slot + 1) & mask;
            }
            return slot;
        }
    }
}
