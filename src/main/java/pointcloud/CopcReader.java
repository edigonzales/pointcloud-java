package pointcloud;

import com.github.mreutegg.laszip4j.laszip.LazDecoder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/** Opens the verified LAZ chunks for a COPC query and clips their records in order. */
final class CopcReader {
    static final String TYPE = "readers.copc";

    static Pipeline.BatchInput open(Path path, int batchSize, int workers, Bounds bounds,
                                    Consumer<String> diagnostics) throws IOException {
        if (batchSize < 1) {
            throw new IllegalArgumentException("Batch size must be positive");
        }
        try {
            checkInterrupted();
            return openFile(path, batchSize, workers, bounds, diagnostics);
        } catch (IOException e) {
            throw stageError(e);
        }
    }

    private static Pipeline.BatchInput openFile(Path path, int batchSize, int workers, Bounds bounds,
                                                Consumer<String> diagnostics) throws IOException {
        var channel = FileChannel.open(path);
        try {
            var data = PositionalSource.file(channel);
            var header = new LasHeader(data);
            checkHeader(header);
            CopcIndex index;
            LazDecoder.ChunkTable table;
            int capacity;
            try (var decoder = ParallelLazReader.decoder(channel, header, null)) {
                index = CopcIndex.read(data, header, decoder, bounds);
                table = decoder.chunkTable();
                capacity = workers == 1 ? 0 : ParallelLazReader.chunkCapacity(
                        header, decoder, index.chunkIds().length, index.chunkIds());
            }
            checkInterrupted();
            report(index, diagnostics);
            var rawBounds = bounds == null ? null : bounds.raw(header);
            Pipeline.BatchInput source;
            if (index.chunkIds().length == 0) {
                source = new Pipeline.BatchInput(header, data, () -> null, () -> true, channel);
            } else if (capacity > 0) {
                source = ParallelLazReader.openChunks(channel, header, index.chunkIds().length, index.chunkIds(),
                        index.candidatePoints(), capacity, workers, table, rawBounds);
            } else {
                var batch = PointBatch.bounded(header, batchSize);
                var decoder = ParallelLazReader.decoder(channel, header, table);
                var serial = new SerialChunks(decoder, batch, index.chunkIds(), rawBounds, null, null);
                source = new Pipeline.BatchInput(header, data, serial::readBatch, serial::finished, () -> {
                    try (channel; decoder) {
                        // Release the compressed data mapping before closing the channel.
                    }
                });
            }
            return select(source);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                channel.close();
            } catch (IOException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    static Remote remote(HttpRangeSource source, Bounds bounds, Consumer<String> diagnostics) throws IOException {
        try {
            checkInterrupted();
            var header = new LasHeader(source);
            checkHeader(header);
            var cursor = new CopcByteStream(source, header.pointEnd());
            cursor.readTableLocator(header.pointOffset());
            try (var decoder = decoder(source, cursor, header, null)) {
                var index = CopcIndex.read(source, header, decoder, bounds);
                var groups = groupChunks(index.chunkIds(), decoder::chunk, header.recordLength());
                report(index, diagnostics);
                return new Remote(source, header, index, decoder.chunkTable(), groups,
                        bounds == null ? null : bounds.raw(header));
            }
        } catch (IOException e) {
            throw stageError(e);
        }
    }

    private static void checkHeader(LasHeader header) throws IOException {
        if (!header.compressed() || header.versionMinor() != 4) {
            throw new IOException("COPC requires compressed LAS 1.4");
        }
    }

    private static void report(CopcIndex index, Consumer<String> diagnostics) {
        if (diagnostics != null) {
            diagnostics.accept("COPC bounds: chunks=" + index.chunkIds().length + " points="
                    + index.candidatePoints() + " bytes=" + index.candidateBytes());
        }
    }

    static LazDecoder decoder(HttpRangeSource source, CopcByteStream cursor, LasHeader header,
                              LazDecoder.ChunkTable table) throws IOException {
        return new LazDecoder(source, cursor, header.pointOffset(), header.pointEnd(), header.pointCount(),
                header.pointFormat(), header.recordLength(), header.laszip, table);
    }

    private static Pipeline.BatchInput select(Pipeline.BatchInput source) {
        var reader = new CopcReader(source.reader());
        return new Pipeline.BatchInput(source.header(), source.data(), reader::readBatch, source.finished(), source,
                () -> reader.emitted);
    }

    record ChunkGroup(int first, int end, long offset, long byteEnd, long points) {
        boolean fitsParallel(int recordLength) {
            return byteEnd - offset <= ParallelLazReader.MAX_CHUNK_BYTES
                    && points * recordLength <= ParallelLazReader.MAX_CHUNK_BYTES;
        }
    }

    static ChunkGroup[] groupChunks(int[] selected, IntFunction<LazDecoder.Chunk> chunkAt, int recordLength)
            throws IOException {
        // A layered chunk has a seed record, a point count, and at most one size word per record byte.
        long maxChunk = (64L << 20) + 5L * recordLength + Integer.BYTES;
        var groups = new ArrayList<ChunkGroup>();
        for (int next = 0; next < selected.length;) {
            checkInterrupted();
            int first = selected[next++];
            var chunk = chunkAt.apply(first);
            long offset = chunk.offset();
            long byteEnd = chunk.end();
            long points = chunk.points();
            if (byteEnd - offset > maxChunk) {
                throw new IOException("COPC chunk exceeds the LAZ layer size limit: " + first);
            }
            int end = first + 1;
            while (next < selected.length && selected[next] == end) {
                var following = chunkAt.apply(end);
                if (following.offset() != byteEnd || following.end() - offset > ParallelLazReader.MAX_CHUNK_BYTES
                        || (points + following.points()) * recordLength > ParallelLazReader.MAX_CHUNK_BYTES) {
                    break;
                }
                byteEnd = following.end();
                points += following.points();
                next++;
                end++;
            }
            groups.add(new ChunkGroup(first, end, offset, byteEnd, points));
        }
        return groups.toArray(ChunkGroup[]::new);
    }

    record Remote(HttpRangeSource source, LasHeader header, CopcIndex index, LazDecoder.ChunkTable table,
                  ChunkGroup[] groups, LazDecoder.RawBounds bounds) {
        Pipeline.BatchInput open(int batchSize, int workers) throws IOException {
            try {
                checkInterrupted();
                if (groups.length == 0) {
                    return select(new Pipeline.BatchInput(header, source, () -> null, () -> true, () -> {}));
                }
                int capacity = workers > 1 && groups.length > 1 ? parallelCapacity() : 0;
                if (capacity != 0) {
                    return select(ParallelLazReader.openGroups(source, header, groups, index.candidatePoints(),
                            capacity, workers, table, bounds));
                }
                var batch = PointBatch.bounded(header, batchSize);
                var cursor = new CopcByteStream(source, header.pointEnd());
                var decoder = decoder(source, cursor, header, table);
                var serial = new SerialChunks(decoder, batch, index.chunkIds(), bounds, cursor, groups);
                return select(new Pipeline.BatchInput(header, source, serial::readBatch, serial::finished, decoder::close));
            } catch (IOException e) {
                throw stageError(e);
            }
        }

        private int parallelCapacity() {
            long capacity = 0;
            for (var group : groups) {
                if (!group.fitsParallel(header.recordLength())) {
                    return 0;
                }
                capacity = Math.max(capacity, group.points());
            }
            return (int) capacity;
        }
    }

    private final Pipeline.BatchReader source;
    private long emitted;

    private CopcReader(Pipeline.BatchReader source) {
        this.source = source;
    }

    private PointBatch readBatch() throws IOException {
        try {
            while (true) {
                checkInterrupted();
                var batch = source.readBatch();
                if (batch == null) {
                    return null;
                }
                if (batch.size != 0) {
                    emitted += batch.size;
                    return batch;
                }
            }
        } catch (IOException e) {
            throw stageError(e);
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("COPC reading cancelled");
        }
    }

    static IOException stageError(IOException e) {
        String message = "Stage 1 (" + TYPE + "): " + e.getMessage();
        if (e instanceof InterruptedIOException || Thread.currentThread().isInterrupted()) {
            var cancelled = new InterruptedIOException(message);
            cancelled.initCause(e);
            return cancelled;
        }
        return new IOException(message, e);
    }

    private static final class SerialChunks {
        private final LazDecoder decoder;
        private final PointBatch batch;
        private final int[] chunks;
        private final LazDecoder.RawBounds bounds;
        private final CopcByteStream cursor;
        private final ChunkGroup[] groups;
        private int nextGroup;
        private int next;
        private int current;
        private long remaining;

        SerialChunks(LazDecoder decoder, PointBatch batch, int[] chunks, LazDecoder.RawBounds bounds,
                     CopcByteStream cursor, ChunkGroup[] groups) {
            this.decoder = decoder;
            this.batch = batch;
            this.chunks = chunks;
            this.bounds = bounds;
            this.cursor = cursor;
            this.groups = groups;
        }

        PointBatch readBatch() throws IOException {
            if (remaining == 0) {
                if (next == chunks.length) {
                    return null;
                }
                current = chunks[next++];
                var chunk = decoder.chunk(current);
                if (cursor != null) {
                    if (nextGroup < groups.length && groups[nextGroup].first() == current) {
                        var group = groups[nextGroup++];
                        cursor.loadGroup(group.offset(), group.byteEnd());
                    }
                    cursor.selectChunk(chunk);
                }
                decoder.startChunk(current);
                remaining = chunk.points();
            }
            int size = (int) Math.min(remaining, batch.capacity());
            batch.records.clear().limit(size * batch.header.recordLength());
            for (int point = 0; point < size; point++) {
                if ((point & 1023) == 0) {
                    checkInterrupted();
                }
                if (!decoder.read(batch.records, bounds)) {
                    throw new IOException("Early EOF in chunk " + current);
                }
            }
            remaining -= size;
            if (remaining == 0 && decoder.read(batch.records)) {
                throw new IOException("Wrong point count in chunk " + current);
            }
            batch.size = batch.records.position() / batch.header.recordLength();
            return batch;
        }

        boolean finished() {
            return remaining == 0 && next == chunks.length;
        }
    }
}
