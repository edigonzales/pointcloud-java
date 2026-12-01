package pointcloud;

import com.github.mreutegg.laszip4j.laszip.LazDecoder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** Validates the COPC hierarchy against the LAZ chunk table and selects chunks in file order. */
record CopcIndex(int[] chunkIds, long candidatePoints, long candidateBytes) {
    private static final int INFO_LENGTH = 160;
    private static final int ENTRY_LENGTH = 32;
    private static final int MAX_HIERARCHY_BYTES = 64 << 20;

    static CopcIndex read(FileChannel channel, LasHeader header, LazDecoder decoder, Bounds bounds) throws IOException {
        checkInterrupted();
        if (header.versionMinor() != 4 || !header.compressed() || decoder.chunkTable() == null) {
            throw new IOException("COPC requires LAZ 1.4 with a chunk table");
        }
        var info = metadata(channel, header, false, 1);
        if (info.start() != 375 || info.length() != INFO_LENGTH) {
            throw new IOException("COPC info must be the first VLR with a 160-byte payload");
        }
        var definition = LasHeader.read(channel, info.payload(), INFO_LENGTH);
        var cube = new Cube(definition.getDouble(0), definition.getDouble(8), definition.getDouble(16),
                definition.getDouble(24));
        double spacing = definition.getDouble(32);
        if (!cube.valid() || !Double.isFinite(spacing) || spacing <= 0) {
            throw new IOException("Invalid COPC root cube or spacing");
        }
        for (int index = 72; index < INFO_LENGTH; index += Long.BYTES) {
            if (definition.getLong(index) != 0) {
                throw new IOException("Nonzero reserved bytes in COPC info VLR");
            }
        }

        var hierarchy = metadata(channel, header, true, 1000);
        if (hierarchy.length() > MAX_HIERARCHY_BYTES) {
            throw new IOException("COPC hierarchy exceeds 64 MiB");
        }
        int chunkCount = decoder.chunkCount();
        var offsets = new long[chunkCount];
        for (int chunkId = 0; chunkId < chunkCount; chunkId++) {
            if ((chunkId & 1023) == 0) {
                checkInterrupted();
            }
            offsets[chunkId] = decoder.chunk(chunkId).offset();
        }
        var seen = new BitSet(chunkCount);
        var candidates = new BitSet(chunkCount);
        var pageBytes = new BitSet();
        var pending = new ArrayDeque<Page>();
        var owners = new HashMap<Key, Key>();
        var links = new HashMap<Key, Key>();
        var bytes = ByteBuffer.allocate(64 << 10).order(ByteOrder.LITTLE_ENDIAN);
        addPage(hierarchy, pageBytes, pending, new Key(0, 0, 0, 0), definition.getLong(40), definition.getLong(48));

        long candidatePoints = 0;
        long candidateBytes = 0;
        while (!pending.isEmpty()) {
            var page = pending.removeLast();
            for (int position = page.start(); position < page.end();) {
                checkInterrupted();
                int size = Math.min(bytes.capacity(), page.end() - position);
                LasHeader.readFully(channel, hierarchy.payload() + position, bytes.clear().limit(size));
                while (bytes.hasRemaining()) {
                    var key = new Key(bytes.getInt(), bytes.getInt(), bytes.getInt(), bytes.getInt());
                    long offset = bytes.getLong();
                    int length = bytes.getInt();
                    int points = bytes.getInt();
                    if (!key.valid() || !key.descendsFrom(page.root())) {
                        throw new IOException("Invalid COPC hierarchy key " + key + " for page " + page.root());
                    }
                    if (points == -1) {
                        if (key.equals(page.root()) || links.putIfAbsent(key, page.root()) != null) {
                            throw new IOException("Invalid or duplicate COPC page reference for " + key);
                        }
                        addPage(hierarchy, pageBytes, pending, key, offset, length);
                        continue;
                    }
                    if (owners.putIfAbsent(key, page.root()) != null || points < 0
                            || points == 0 && (offset != 0 || length != 0)) {
                        throw new IOException("Invalid or duplicate COPC hierarchy entry for " + key);
                    }
                    if (points == 0) {
                        continue;
                    }
                    int chunkId = Arrays.binarySearch(offsets, offset);
                    if (chunkId < 0 || seen.get(chunkId)) {
                        throw new IOException("Unknown or duplicate LAZ chunk in COPC hierarchy for " + key);
                    }
                    var chunk = decoder.chunk(chunkId);
                    if (chunk.end() - chunk.offset() != length || chunk.points() != points) {
                        throw new IOException("COPC hierarchy disagrees with LAZ chunk length or count for " + key);
                    }
                    seen.set(chunkId);
                    if (bounds == null || cube.intersects(key, header, bounds)) {
                        candidates.set(chunkId);
                        candidatePoints += points;
                        candidateBytes += length;
                    }
                }
                position += size;
            }
            if (!page.root().equals(owners.get(page.root()))) {
                throw new IOException("COPC hierarchy page is missing its root entry " + page.root());
            }
        }
        checkParents(owners, owners);
        checkParents(links, owners);
        if (seen.cardinality() != chunkCount) {
            throw new IOException("COPC hierarchy does not cover all LAZ chunks");
        }
        return new CopcIndex(candidates.stream().toArray(), candidatePoints, candidateBytes);
    }

    private static LasHeader.VariableRecord metadata(FileChannel channel, LasHeader header, boolean extended, int id)
            throws IOException {
        var found = new LasHeader.VariableRecord[1];
        String name = extended ? "hierarchy EVLR" : "info VLR";
        header.visitMetadata(channel, extended, record -> {
            if (record.userId().equals("copc") && record.recordId() == id) {
                if (found[0] != null) {
                    throw new IOException("Duplicate COPC " + name);
                }
                found[0] = record;
            }
        });
        if (found[0] == null) {
            throw new IOException("Missing COPC " + name);
        }
        return found[0];
    }

    private static void addPage(LasHeader.VariableRecord hierarchy, BitSet pageBytes, ArrayDeque<Page> pending,
                                Key root, long offset, long length) throws IOException {
        long base = hierarchy.payload();
        if (offset < base || length <= 0 || length % ENTRY_LENGTH != 0 || length > hierarchy.length()
                || offset - base > hierarchy.length() - length) {
            throw new IOException("Invalid COPC hierarchy page span for " + root);
        }
        int start = (int) (offset - base);
        int end = start + (int) length;
        int overlap = pageBytes.nextSetBit(start);
        if (overlap >= 0 && overlap < end) {
            throw new IOException("COPC hierarchy has overlapping or cyclic pages at " + root);
        }
        pageBytes.set(start, end);
        pending.add(new Page(root, start, end));
    }

    private static void checkParents(Map<Key, Key> entries, Map<Key, Key> owners) throws IOException {
        int checked = 0;
        for (var entry : entries.entrySet()) {
            if ((checked++ & 1023) == 0) {
                checkInterrupted();
            }
            var key = entry.getKey();
            var page = entry.getValue();
            if (!key.equals(page) && !page.equals(owners.get(key.parent()))) {
                throw new IOException("COPC hierarchy key has no parent on its page: " + key);
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("COPC hierarchy reading cancelled");
        }
    }

    private record Page(Key root, int start, int end) {}

    private record Key(int level, int x, int y, int z) {
        boolean valid() {
            if (level < 0 || x < 0 || y < 0 || z < 0) {
                return false;
            }
            return level >= 31 || (x | y | z) >>> level == 0;
        }

        private Key parent() {
            return new Key(level - 1, x >>> 1, y >>> 1, z >>> 1);
        }

        private boolean descendsFrom(Key ancestor) {
            int levels = level - ancestor.level;
            if (levels < 0) {
                return false;
            }
            int shift = Math.min(levels, 31);
            return (x >>> shift) == ancestor.x && (y >>> shift) == ancestor.y && (z >>> shift) == ancestor.z;
        }
    }

    private record Cube(double x, double y, double z, double halfsize) {
        boolean valid() {
            return halfsize > 0 && Double.isFinite(halfsize)
                    && Double.isFinite(Math.abs(x) + halfsize) && Double.isFinite(Math.abs(y) + halfsize)
                    && Double.isFinite(Math.abs(z) + halfsize);
        }

        boolean intersects(Key key, LasHeader header, Bounds bounds) {
            double step = Math.scalb(1.0, 1 - key.level());
            return bounds.intersects(lower(x, key.x(), step, header.scale(0)), upper(x, key.x(), step, header.scale(0)),
                    lower(y, key.y(), step, header.scale(1)), upper(y, key.y(), step, header.scale(1)),
                    lower(z, key.z(), step, header.scale(2)), upper(z, key.z(), step, header.scale(2)));
        }

        private double lower(double center, int index, double step, double scale) {
            // A writer may assign a point to a node before LAS quantization.
            double factor = Math.nextDown(index * step - 1);
            return Math.nextDown(Math.nextDown(Math.fma(halfsize, factor, center)) - scale);
        }

        private double upper(double center, int index, double step, double scale) {
            double factor = Math.nextUp((index + 1.0) * step - 1);
            return Math.nextUp(Math.nextUp(Math.fma(halfsize, factor, center)) + scale);
        }
    }
}
