package pointcloud;

import com.github.mreutegg.laszip4j.laszip.ByteStreamIn;
import com.github.mreutegg.laszip4j.laszip.LazDecoder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Absolute-offset LAZ cursor. Point bytes are loaded before the codec enters each group. */
final class CopcByteStream extends ByteStreamIn {
    private static final int TABLE_WINDOW = 64 << 10;

    private final HttpRangeSource source;
    private final long end;
    private ByteBuffer buffer;
    private long windowStart;
    private long windowEnd;
    private long position;
    private long locatorOffset = -1;
    private long locator;
    private long tableStart;
    private long tableEnd;
    private long chunkStart;
    private long chunkEnd;

    CopcByteStream(HttpRangeSource source, long end) {
        this.source = source;
        this.end = end;
    }

    void readTableLocator(long offset) throws IOException {
        if (end - offset < Long.BYTES) {
            throw new IOException("Missing LAZ chunk table locator");
        }
        locatorOffset = offset;
        locator = LasHeader.read(source, offset, Long.BYTES).getLong();
        tableEnd = end;
        if (locator == -1) {
            if (end - offset < 2 * Long.BYTES) {
                throw new IOException("Missing trailing LAZ chunk table locator");
            }
            tableEnd -= Long.BYTES;
            tableStart = LasHeader.read(source, tableEnd, Long.BYTES).getLong();
        } else {
            tableStart = locator;
        }
        if (tableStart < offset + Long.BYTES || tableStart > tableEnd - Long.BYTES) {
            throw new IOException("Invalid LAZ chunk table offset");
        }
    }

    void loadGroup(long start, long endOffset) throws IOException {
        int bytes = Math.toIntExact(endOffset - start);
        if (buffer == null || buffer.capacity() < bytes) {
            buffer = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        source.readPointData(start, buffer.clear().limit(bytes));
        windowStart = start;
        windowEnd = endOffset;
    }

    void selectChunk(LazDecoder.Chunk chunk) {
        chunkStart = chunk.offset();
        chunkEnd = chunk.end();
        if (chunkStart < windowStart || chunkEnd > windowEnd) {
            throw new IllegalStateException("LAZ chunk is outside the loaded range");
        }
    }

    private int take(int count) {
        if (locatorOffset >= 0) {
            if (position < tableStart || count > tableEnd - position) {
                throw new IllegalStateException("Read outside the LAZ chunk table");
            }
            if (buffer == null || position < windowStart || count > windowEnd - position) {
                if (buffer == null) {
                    buffer = ByteBuffer.allocate(TABLE_WINDOW).order(ByteOrder.LITTLE_ENDIAN);
                }
                int size = (int) Math.min(buffer.capacity(), tableEnd - position);
                try {
                    source.readFully(position, buffer.clear().limit(size));
                } catch (IOException e) {
                    throw new UncheckedIOException(e.getMessage(), e);
                }
                windowStart = position;
                windowEnd = position + size;
            }
        } else if (position < chunkStart || count > chunkEnd - position || buffer == null) {
            throw new IllegalStateException("Read outside the loaded LAZ chunk");
        }
        int offset = (int) (position - windowStart);
        position += count;
        return offset;
    }

    @Override
    public byte getByte() {
        int offset = take(1);
        return buffer.get(offset);
    }

    @Override
    public void getBytes(byte[] bytes, int count) {
        int offset = take(count);
        buffer.get(offset, bytes, 0, count);
    }

    @Override
    public char get16bitsLE() {
        int offset = take(Character.BYTES);
        return buffer.getChar(offset);
    }

    @Override
    public int get32bitsLE() {
        int offset = take(Integer.BYTES);
        return buffer.getInt(offset);
    }

    @Override
    public long get64bitsLE() {
        if (position == locatorOffset) {
            position += Long.BYTES;
            return locator;
        }
        if (locator == -1 && position == tableEnd) {
            position += Long.BYTES;
            return tableStart;
        }
        int offset = take(Long.BYTES);
        return buffer.getLong(offset);
    }

    @Override
    public char get16bitsBE() {
        return Character.reverseBytes(get16bitsLE());
    }

    @Override
    public int get32bitsBE() {
        return Integer.reverseBytes(get32bitsLE());
    }

    @Override
    public long get64bitsBE() {
        return Long.reverseBytes(get64bitsLE());
    }

    @Override
    public boolean isSeekable() {
        return true;
    }

    @Override
    public long tell() {
        return position;
    }

    @Override
    public boolean seek(long offset) {
        if (offset < 0 || offset > end) {
            return false;
        }
        position = offset;
        return true;
    }

    @Override
    public boolean seekEnd(long distance) {
        return distance >= 0 && seek(end - distance);
    }

    @Override
    public void close() {
        buffer = null;
    }
}
