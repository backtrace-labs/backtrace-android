package backtraceio.library.breadcrumbs;

import backtraceio.library.logger.BacktraceLogger;
import com.squareup.tape.QueueFile;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.UUID;

public class BacktraceQueueFileHelper {
    static final int ELEMENT_LENGTH_BYTES = 4;

    /**
     * The base directory of the breadcrumb logs
     */
    private final String breadcrumbLogDirectory;

    /**
     * The breadcrumb storage file
     */
    private final QueueFile breadcrumbStore;

    private final String LOG_TAG = BacktraceQueueFileHelper.class.getSimpleName();

    private final int maxQueueFileSizeBytes;

    // This minimum file size comes from QueueFile::INITIAL_LENGTH
    private final int minimumQueueFileSizeBytes = 4096;

    private final Method usedBytes;

    // Let our exceptions bubble all the way up to BacktraceBreadcrumbsLogManager constructor
    // We definitely cannot construct BacktraceBreadcrumbsLogManager without an open file log
    public BacktraceQueueFileHelper(String breadcrumbLogDirectory, int maxQueueFileSizeBytes)
            throws IOException, NoSuchMethodException {
        this.breadcrumbLogDirectory = breadcrumbLogDirectory;
        breadcrumbStore = new QueueFile(new File(this.breadcrumbLogDirectory));

        // QueueFile pre-allocates a file of a certain size and fills with empty data,
        // so normal File operations will not give us an accurate count of the bytes
        // in the file. Therefore we expose the private method QueueFile::usedBytes.
        usedBytes = QueueFile.class.getDeclaredMethod("usedBytes");
        usedBytes.setAccessible(true);

        if (maxQueueFileSizeBytes < minimumQueueFileSizeBytes) {
            this.maxQueueFileSizeBytes = minimumQueueFileSizeBytes;
        } else {
            this.maxQueueFileSizeBytes = maxQueueFileSizeBytes;
        }
    }

    public boolean add(byte[] bytes) {
        try {
            int breadcrumbLength = bytes.length;

            // Tape stores a 16-byte file header and a 4-byte length for every element.
            long elementBytes = (long) ELEMENT_LENGTH_BYTES + breadcrumbLength;
            if (breadcrumbLength > 4096 || 16L + elementBytes > maxQueueFileSizeBytes) {
                BacktraceLogger.e(LOG_TAG, "We should not have a breadcrumb this big, this is a bug!");
                return false;
            }

            // We clear the space we need from the QueueFile first to prevent
            // the QueueFile from expanding to accommodate the new breadcrumb
            // Note!
            // In the 1.2.3 version we use, the usedBytes is int, not long, and the
            // implementation is synchronized thus safe for multithreaded access.
            // see
            // https://github.com/square/tape/blob/tape-parent-1.2.3/tape/src/main/java/com/squareup/tape/QueueFile.java
            for (int usedBytes = (int) this.usedBytes.invoke(breadcrumbStore);
                    !breadcrumbStore.isEmpty() && (usedBytes + elementBytes) > maxQueueFileSizeBytes;
                    usedBytes = (int) this.usedBytes.invoke(breadcrumbStore)) {
                breadcrumbStore.remove();
            }

            breadcrumbStore.add(bytes);
        } catch (Exception ex) {
            BacktraceLogger.w(LOG_TAG, "Could not append to the breadcrumb queue");
            return false;
        }

        return true;
    }

    BreadcrumbSnapshot snapshot(long cursor, String root, UUID reportId) throws IOException {
        try {
            int bytes = (int) usedBytes.invoke(breadcrumbStore);
            return BreadcrumbSnapshot.capture(breadcrumbStore, bytes, cursor, root, reportId);
        } catch (ReflectiveOperationException failure) {
            throw new IOException("Cannot measure breadcrumb queue", failure);
        }
    }

    public boolean clear() {
        try {
            breadcrumbStore.clear();
        } catch (Exception ex) {
            BacktraceLogger.w(LOG_TAG, "Could not clear the breadcrumb queue");
            return false;
        }
        return true;
    }
}
