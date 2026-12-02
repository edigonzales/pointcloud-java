package pointcloud;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Writes selected points to a temporary CSV in the target directory. */
final class ProfileCsvOutput implements AutoCloseable {
    static final String TYPE = "writers.profile";
    private static final String HEADER = "station,offset,x,y,z,classification,intensity,return_number,number_of_returns";
    private final Path input;
    private final Path target;
    private final boolean overwrite;
    private final CrossSection section;
    private final boolean includeHag;
    private final Path temporary;
    private final BufferedWriter output;
    private final StringBuilder row = new StringBuilder(192);

    ProfileCsvOutput(Path input, Path target, boolean overwrite, CrossSection section, boolean includeHag)
            throws IOException {
        this.input = input;
        this.target = target.toAbsolutePath();
        this.overwrite = overwrite;
        this.section = section;
        this.includeHag = includeHag;
        checkTarget();
        Files.createDirectories(this.target.getParent());
        temporary = Files.createTempFile(this.target.getParent(), ".pointcloud-", ".csv.part");
        try {
            output = Files.newBufferedWriter(temporary);
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    void writeHeader() throws IOException {
        output.write(HEADER);
        if (includeHag) {
            output.write(",height_above_ground");
        }
        output.write('\n');
    }

    void write(PointBatch batch, int point) throws IOException {
        double x = batch.x(point);
        double y = batch.y(point);
        row.setLength(0);
        row.append(section.station(x, y)).append(',')
                .append(section.offset(x, y)).append(',')
                .append(x).append(',').append(y).append(',').append(batch.z(point)).append(',')
                .append(batch.classification(point)).append(',').append(batch.intensity(point)).append(',')
                .append(batch.returnNumber(point)).append(',')
                .append((int) Dimension.NumberOfReturns.value(batch, point));
        if (includeHag) {
            row.append(',');
            double height = batch.heightAboveGround[point];
            if (Double.isFinite(height)) {
                row.append(height);
            }
        }
        output.write(row.append('\n').toString());
    }

    void prepare(boolean sourceFinished) throws IOException {
        checkInterrupted();
        if (!sourceFinished) {
            throw new IOException("Profile CSV requires a complete source scan");
        }
        output.close();
    }

    void publishPrepared() throws IOException {
        checkInterrupted();
        checkTarget();
        if (overwrite) {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.createLink(target, temporary);
        }
    }

    private void checkTarget() throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (input != null && Files.exists(target) && Files.isSameFile(input, target)) {
                throw new IOException("Point input and profile CSV output refer to the same file");
            }
            if (!overwrite) {
                throw new FileAlreadyExistsException(target.toString());
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Profile CSV output cancelled");
        }
    }

    @Override
    public void close() throws IOException {
        try {
            output.close();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
