package pointcloud;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;

/** Retains just the closest source record to the center of each occupied XYZ voxel. */
final class VoxelSelection {
    static final String TYPE = "filters.voxelcenternearestneighbor";
    private static final int MAX_VOXELS = 1_000_000;
    private static final long MAX_POINT_BYTES = 128L << 20;

    private final int stage;
    private final double cell;
    private final boolean retainHeight;
    private double minX = Double.POSITIVE_INFINITY;
    private double minY = Double.POSITIVE_INFINITY;
    private double minZ = Double.POSITIVE_INFINITY;
    private HashMap<Key, Winner> voxels = new HashMap<>();

    VoxelSelection(int stage, double cell, boolean retainHeight) {
        this.stage = stage;
        this.cell = cell;
        this.retainHeight = retainHeight;
    }

    void includeInBounds(PointBatch batch, int point) {
        minX = Math.min(minX, batch.x(point));
        minY = Math.min(minY, batch.y(point));
        minZ = Math.min(minZ, batch.z(point));
    }

    void add(PointBatch batch, int point, long ordinal) throws IOException {
        double x = batch.x(point);
        double y = batch.y(point);
        double z = batch.z(point);
        long ix = index(x, minX);
        long iy = index(y, minY);
        long iz = index(z, minZ);
        double dx = x - (minX + (ix + 0.5) * cell);
        double dy = y - (minY + (iy + 0.5) * cell);
        double dz = z - (minZ + (iz + 0.5) * cell);
        double distance = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(distance)) {
            throw failure("nonfinite squared distance to voxel center", null);
        }

        var key = new Key(ix, iy, iz);
        var winner = voxels.get(key);
        if (winner == null) {
            int count = voxels.size() + 1;
            if (count > MAX_VOXELS) {
                throw failure("more than " + MAX_VOXELS + " occupied voxels", null);
            }
            int length = batch.header.recordLength();
            if ((long) count * (length + (retainHeight ? Double.BYTES : 0)) > MAX_POINT_BYTES) {
                throw failure("retained point data exceeds 128 MiB", null);
            }
            winner = new Winner(new byte[length]);
            voxels.put(key, winner);
        } else if (distance >= winner.distance) {
            return;
        }
        batch.copyRecord(point, winner.record, 0);
        winner.distance = distance;
        winner.ordinal = ordinal;
        if (retainHeight) {
            winner.height = batch.heightAboveGround[point];
        }
    }

    private long index(double ordinate, double origin) throws IOException {
        double index = (ordinate - origin) / cell;
        if (!(index >= 0 && index < 0x1p63)) {
            throw failure("voxel index outside the nonnegative signed 64-bit range", null);
        }
        return (long) index;
    }

    Pipeline.BatchReader orderedBatches(LasHeader header, int batchSize) throws IOException {
        checkInterrupted();
        var ordered = voxels.values().toArray(Winner[]::new);
        voxels = null;
        Arrays.sort(ordered, Comparator.comparingLong(winner -> winner.ordinal));
        checkInterrupted();
        if (ordered.length == 0) {
            return () -> null;
        }
        return new Pipeline.BatchReader() {
            private final PointBatch batch = PointBatch.bounded(header, Math.min(batchSize, ordered.length));
            private final double[] heights = retainHeight ? new double[batch.capacity()] : null;
            private int position;

            @Override
            public PointBatch readBatch() throws IOException {
                checkInterrupted();
                if (position == ordered.length) {
                    return null;
                }
                int length = header.recordLength();
                batch.size = Math.min(batch.capacity(), ordered.length - position);
                for (int i = 0; i < batch.size; i++) {
                    var winner = ordered[position];
                    ordered[position++] = null;
                    System.arraycopy(winner.record, 0, batch.records.array(), i * length, length);
                    if (retainHeight) {
                        heights[i] = winner.height;
                    }
                }
                batch.heightAboveGround = heights;
                return batch;
            }
        };
    }

    void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException(message("processing cancelled"));
        }
    }

    IOException failure(String detail, IOException cause) {
        if (Thread.currentThread().isInterrupted() || cause instanceof InterruptedIOException) {
            var cancelled = new InterruptedIOException(message(detail));
            cancelled.initCause(cause);
            return cancelled;
        }
        return new IOException(message(detail), cause);
    }

    private String message(String detail) {
        return "Stage " + stage + " (" + TYPE + "): " + detail;
    }

    private record Key(long x, long y, long z) {}

    private static final class Winner {
        final byte[] record;
        long ordinal;
        double distance;
        double height;

        Winner(byte[] record) {
            this.record = record;
        }
    }
}
