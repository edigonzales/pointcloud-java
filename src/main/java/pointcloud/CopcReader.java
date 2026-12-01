package pointcloud;

import com.github.mreutegg.laszip4j.laszip.LazDecoder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Opens the verified LAZ chunks for a local COPC query and clips their records in order. */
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
            var header = new LasHeader(channel);
            if (!header.compressed() || header.versionMinor() != 4) {
                throw new IOException("COPC requires compressed LAS 1.4");
            }
            CopcIndex index;
            LazDecoder.ChunkTable table;
            int capacity;
            try (var decoder = ParallelLazReader.decoder(channel, header, null)) {
                index = CopcIndex.read(channel, header, decoder, bounds);
                table = decoder.chunkTable();
                capacity = workers == 1 ? 0 : ParallelLazReader.chunkCapacity(
                        header, decoder, index.chunkIds().length, index.chunkIds());
            }
            checkInterrupted();
            if (diagnostics != null) {
                diagnostics.accept("COPC bounds: chunks=" + index.chunkIds().length + " points="
                        + index.candidatePoints() + " bytes=" + index.candidateBytes());
            }
            Pipeline.BatchInput source;
            if (index.chunkIds().length == 0) {
                source = new Pipeline.BatchInput(header, channel, () -> null, () -> true, channel);
            } else if (capacity > 0) {
                source = ParallelLazReader.openChunks(channel, header, index.chunkIds().length, index.chunkIds(),
                        index.candidatePoints(), capacity, workers, table);
            } else {
                var batch = PointBatch.bounded(header, batchSize);
                var decoder = ParallelLazReader.decoder(channel, header, table);
                var serial = new SerialChunks(decoder, batch, index.chunkIds());
                source = new Pipeline.BatchInput(header, channel, serial::readBatch, serial::finished, () -> {
                    try (channel; decoder) {
                        // Release the compressed data mapping before closing the channel.
                    }
                });
            }
            var reader = new CopcReader(source.reader(), bounds);
            return new Pipeline.BatchInput(header, channel, reader::readBatch, source.finished(), source,
                    () -> reader.emitted);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                channel.close();
            } catch (IOException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private final Pipeline.BatchReader source;
    private final Bounds bounds;
    private long emitted;

    private CopcReader(Pipeline.BatchReader source, Bounds bounds) {
        this.source = source;
        this.bounds = bounds;
    }

    private PointBatch readBatch() throws IOException {
        try {
            while (true) {
                checkInterrupted();
                var batch = source.readBatch();
                if (batch == null) {
                    return null;
                }
                if (bounds != null) {
                    int kept = 0;
                    int length = batch.header.recordLength();
                    for (int point = 0; point < batch.size; point++) {
                        if (bounds.contains(batch, point)) {
                            if (kept != point) {
                                batch.copyRecord(point, batch.records.array(), kept * length);
                            }
                            kept++;
                        }
                    }
                    batch.size = kept;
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

    private static IOException stageError(IOException e) {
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
        private int next;
        private int current;
        private long remaining;

        SerialChunks(LazDecoder decoder, PointBatch batch, int[] chunks) {
            this.decoder = decoder;
            this.batch = batch;
            this.chunks = chunks;
        }

        PointBatch readBatch() throws IOException {
            if (remaining == 0) {
                if (next == chunks.length) {
                    return null;
                }
                current = chunks[next++];
                decoder.startChunk(current);
                remaining = decoder.chunk(current).points();
            }
            int size = (int) Math.min(remaining, batch.capacity());
            batch.records.clear().limit(size * batch.header.recordLength());
            for (int point = 0; point < size; point++) {
                if ((point & 1023) == 0) {
                    checkInterrupted();
                }
                if (!decoder.read(batch.records)) {
                    throw new IOException("Early EOF in chunk " + current);
                }
            }
            remaining -= size;
            if (remaining == 0 && decoder.read(batch.records)) {
                throw new IOException("Wrong point count in chunk " + current);
            }
            batch.size = size;
            return batch;
        }

        boolean finished() {
            return remaining == 0 && next == chunks.length;
        }
    }
}
