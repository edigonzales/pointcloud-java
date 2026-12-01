package pointcloud;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** Read-only byte access for LAS and COPC metadata. Reads advance the destination position. */
interface PositionalSource extends Closeable {
    long size() throws IOException;

    void readFully(long offset, ByteBuffer target) throws IOException;

    default void transferTo(long offset, long length, FileChannel target) throws IOException {
        if (length == 0) {
            return;
        }
        var buffer = ByteBuffer.allocate((int) Math.min(length, 1 << 20));
        while (length > 0) {
            int count = (int) Math.min(length, buffer.capacity());
            readFully(offset, buffer.clear().limit(count));
            buffer.flip();
            while (buffer.hasRemaining()) {
                target.write(buffer);
            }
            offset += count;
            length -= count;
        }
    }

    static PositionalSource file(FileChannel channel) {
        return new FileSource(channel);
    }

    static void readFile(FileChannel channel, long offset, ByteBuffer target) throws IOException {
        while (target.hasRemaining()) {
            int read = channel.read(target, offset);
            if (read < 0) {
                throw new EOFException("Unexpected end of LAS file at byte " + offset);
            }
            offset += read;
        }
    }

    record FileSource(FileChannel channel) implements PositionalSource {
        @Override
        public long size() throws IOException {
            return channel.size();
        }

        @Override
        public void readFully(long offset, ByteBuffer target) throws IOException {
            readFile(channel, offset, target);
        }

        @Override
        public void transferTo(long offset, long length, FileChannel target) throws IOException {
            while (length > 0) {
                long written = channel.transferTo(offset, length, target);
                if (written <= 0) {
                    throw new IOException("Cannot copy LAS metadata at byte " + offset);
                }
                offset += written;
                length -= written;
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
