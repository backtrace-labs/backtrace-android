package backtraceio.library.breadcrumbs;

import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.json.BacktraceReport;
import com.squareup.tape.QueueFile;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Set;
import java.util.UUID;

/** Capture-time Tape data for ordinary reports. The native signal handler never calls this class. */
public final class BreadcrumbSnapshot {
    public static final String DIRECTORY = "bt-report-breadcrumbs-v1";
    public static final String FILENAME = "bt-breadcrumbs-0";
    private static final String PENDING = "pending";
    private static final String CURSOR = "breadcrumbs.lastId";
    private static final String STATUS = "breadcrumbs.snapshot";
    private static final int HEADER_BYTES = 16;
    private static final int MAX_BYTES = 1024 * 1024;

    private final UUID id;
    private final long cursor;
    private final byte[] bytes;
    private final String attachment;

    // The log manager holds its append/clear lock throughout the logical export.
    static BreadcrumbSnapshot capture(QueueFile queue, int used, long cursor, String root, UUID id) throws IOException {
        if (used < HEADER_BYTES || used > MAX_BYTES) {
            throw new IOException("Breadcrumb snapshot exceeds its size limit");
        }
        int capacity = 4096;
        while (capacity < used) {
            capacity *= 2;
        }
        ByteBuffer image = ByteBuffer.allocate(capacity);
        image.position(HEADER_BYTES);
        // Re-encode only live entries. Padding and retired entries from the circular file stay out of reports.
        int[] lastPosition = {0};
        queue.forEach((stream, length) -> {
            if (length < 0 || length > used - image.position() - BacktraceQueueFileHelper.ELEMENT_LENGTH_BYTES) {
                throw new IOException("Invalid breadcrumb queue entry");
            }
            lastPosition[0] = image.position();
            image.putInt(length);
            new DataInputStream(stream).readFully(image.array(), image.position(), length);
            image.position(image.position() + length);
        });
        if (image.position() != used) {
            throw new IOException("Invalid breadcrumb queue size");
        }
        image.putInt(0, capacity);
        image.putInt(4, queue.size());
        image.putInt(8, queue.isEmpty() ? 0 : HEADER_BYTES);
        image.putInt(12, lastPosition[0]);
        return new BreadcrumbSnapshot(id, cursor, image.array(), new File(root));
    }

    private BreadcrumbSnapshot(UUID id, long cursor, byte[] bytes, File root) {
        this.id = id;
        this.cursor = cursor;
        this.bytes = bytes;
        this.attachment = file(root, id).getAbsolutePath();
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public byte[] checksum() {
        return digest().digest(bytes);
    }

    public long getCursor() {
        return cursor;
    }

    public int size() {
        return bytes.length;
    }

    void attach(BacktraceReport report) {
        report.attributes.put(CURSOR, cursor);
        report.attachmentPaths.add(attachment);
    }

    static void unavailable(BacktraceReport report) {
        report.attributes = report.attributes == null ? new HashMap<>() : new HashMap<>(report.attributes);
        report.attributes.remove(CURSOR);
        report.attributes.put(STATUS, "unavailable");
    }

    /** Remove SDK-reserved attachment names from a caller-owned list; works on Android API 21+. */
    public static boolean removeReservedNames(List<String> paths) {
        return removeReservedNamesExcept(paths, null);
    }

    public static boolean removeReservedNamesExcept(List<String> paths, String keep) {
        if (paths == null) {
            return false;
        }
        boolean removed = false;
        for (Iterator<String> it = paths.iterator(); it.hasNext(); ) {
            String path = it.next();
            if (reserved(path) && !path.equals(keep)) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    /** Rebind the historical live queue to the current database directory; never read its old location. */
    public static boolean restoreLegacyReference(List<String> paths, File root, File storedRoot) {
        if (paths == null) {
            return false;
        }
        File live = new File(root, FILENAME);
        String current = live.getAbsolutePath();
        String previous = storedRoot == null ? null : new File(storedRoot, FILENAME).getAbsolutePath();
        boolean safe;
        try {
            safe = safeChild(root, live);
        } catch (IOException | SecurityException failure) {
            safe = false;
        }
        boolean kept = false;
        boolean invalid = false;
        for (ListIterator<String> it = paths.listIterator(); it.hasNext(); ) {
            String path = it.next();
            if (!reserved(path)) {
                continue;
            }
            if (!safe || (!path.equals(current) && !path.equals(previous))) {
                it.remove();
                invalid = true;
            } else if (kept) {
                it.remove();
            } else {
                it.set(current);
                kept = true;
            }
        }
        return invalid;
    }

    private static boolean reserved(String path) {
        return path != null && FILENAME.equals(new File(path).getName());
    }

    public void unavailable(BacktraceData data) {
        selectAfterFilter(data, null, true);
    }

    private boolean requestedBy(BacktraceData data) {
        return data.getAttachmentPaths() != null
                && id.toString().equals(data.getUuid())
                && id.equals(data.getReport().uuid)
                && data.attributes != null
                && Long.toString(cursor).equals(data.attributes.get(CURSOR))
                && data.getReport().attributes != null
                && Long.toString(cursor)
                        .equals(String.valueOf(data.getReport().attributes.get(CURSOR)))
                && data.getAttachmentPaths().contains(attachment);
    }

    /** The recognized attachment name and its cursor always describe the same original capture. */
    public static void selectAfterFilter(BacktraceData data, BreadcrumbSnapshot candidate, boolean failed) {
        data.pendingBreadcrumbs = null;
        if (data.getReport() == null) {
            return;
        }
        boolean keep = candidate != null && candidate.requestedBy(data);
        data.getReport().attachmentPaths =
                data.getAttachmentPaths() == null ? new ArrayList<>() : new ArrayList<>(data.getAttachmentPaths());
        removeReservedNames(data.getAttachmentPaths());
        if (keep) {
            data.getAttachmentPaths().add(candidate.attachment);
            // The diagnostic object is sent; the report is separately serialized for retries.
            data.getReport().attributes =
                    data.getReport().attributes == null ? new HashMap<>() : new HashMap<>(data.getReport().attributes);
            data.getReport().attributes.put(CURSOR, candidate.cursor);
            data.pendingBreadcrumbs = candidate;
        } else {
            data.attributes = data.attributes == null ? new HashMap<>() : new HashMap<>(data.attributes);
            data.attributes.remove(CURSOR);
            data.getReport().attributes =
                    data.getReport().attributes == null ? new HashMap<>() : new HashMap<>(data.getReport().attributes);
            data.getReport().attributes.remove(CURSOR);
            if (failed) {
                data.attributes.put(STATUS, "unavailable");
                data.getReport().attributes.put(STATUS, "unavailable");
            }
        }
    }

    private static File file(File root, UUID id) {
        return new File(new File(new File(root, DIRECTORY), id.toString()), FILENAME);
    }

    private static boolean safeChild(File parent, File child) throws IOException {
        return child.getCanonicalFile().equals(new File(parent.getCanonicalFile(), child.getName()));
    }

    public void publish(File root, UUID recordId) throws IOException {
        File target = file(root, recordId);
        if (!target.getAbsolutePath().equals(attachment)) {
            throw new IOException("Breadcrumb snapshot record mismatch");
        }
        File owner = target.getParentFile();
        File store = owner.getParentFile();
        if (!safeChild(root, store) || (!store.mkdir() && !store.isDirectory())) {
            throw new IOException("Cannot open breadcrumb snapshot storage");
        }
        // mkdir is the exclusive reservation. Never replace another record's snapshot.
        if (!owner.mkdir()) {
            throw new IOException("Cannot reserve breadcrumb snapshot");
        }
        File marker = new File(owner, recordId + ".owner");
        boolean published = false;
        File temp = new File(owner, PENDING);
        try {
            if (!marker.createNewFile() || !temp.createNewFile()) {
                throw new IOException("Cannot reserve temporary breadcrumb snapshot");
            }
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(bytes);
                output.getFD().sync();
            }
            if (!temp.renameTo(target)) {
                throw new IOException("Cannot publish breadcrumb snapshot");
            }
            published = true;
        } finally {
            if (!published) {
                temp.delete();
                marker.delete();
                owner.delete();
            }
        }
    }

    /** Resolve exclusively from a trusted database root and the validated metadata filename. */
    private static boolean isReadable(File root, UUID id, byte[] expectedChecksum) {
        File target = file(root, id);
        try {
            File owner = target.getParentFile();
            File store = owner.getParentFile();
            if (expectedChecksum == null
                    || expectedChecksum.length != 32
                    || !safeChild(root, store)
                    || !safeChild(store, owner)
                    || !hasMarker(owner, id)
                    || !safeChild(owner, target)
                    || !target.isFile()
                    || target.length() < 4096
                    || target.length() > MAX_BYTES) {
                return false;
            }
            MessageDigest checksum = digest();
            byte[] buffer = new byte[8192];
            try (FileInputStream input = new FileInputStream(target)) {
                int total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_BYTES) {
                        return false;
                    }
                    checksum.update(buffer, 0, count);
                }
            }
            return MessageDigest.isEqual(expectedChecksum, checksum.digest());
        } catch (IOException | SecurityException failure) {
            return false;
        }
    }

    private static boolean hasMarker(File owner, UUID id) throws IOException {
        File marker = new File(owner, id + ".owner");
        return safeChild(owner, marker) && marker.isFile() && marker.length() == 0;
    }

    public static void validateForRetry(
            BacktraceData data, File root, UUID id, byte[] checksum, Long storedCursor, File storedRoot) {
        List<String> paths = data.getAttachmentPaths();
        String expected = file(root, id).getAbsolutePath();
        // Metadata may identify the same record under an older app-data path. Compare that
        // exact reference as text only. Validation and attachment use the current trusted root.
        String previous = storedRoot == null ? null : file(storedRoot, id).getAbsolutePath();
        String wireCursor = data.attributes == null ? null : data.attributes.get(CURSOR);
        Object reportCursor = data.getReport().attributes == null
                ? null
                : data.getReport().attributes.get(CURSOR);
        // Earlier snapshots did not store a cursor in the record header. Their two documents must still agree.
        boolean intact = paths != null
                && (paths.contains(expected) || (previous != null && paths.contains(previous)))
                && wireCursor != null
                && reportCursor != null
                && wireCursor.equals(reportCursor.toString())
                && (storedCursor == null || wireCursor.equals(storedCursor.toString()))
                && isReadable(root, id, checksum);
        if (intact) {
            removeReservedNames(paths);
            paths.add(expected);
        } else {
            selectAfterFilter(data, null, true);
        }
    }

    public static void discard(File root, UUID id) {
        File target = file(root, id);
        File owner = target.getParentFile();
        File store = owner.getParentFile();
        try {
            if (!safeChild(root, store) || !safeChild(store, owner)) {
                return;
            }
            if (!hasMarker(owner, id)) {
                String[] names = owner.list();
                if (names != null && names.length == 0) {
                    owner.delete();
                }
                return;
            }
            // File.delete unlinks a leaf symlink, without following it. Keep the marker if a member
            // still exists after a failed unlink so a later recovery can retry.
            for (String name : new String[] {FILENAME, PENDING}) {
                File child = new File(owner, name);
                if ((child.exists() || !safeChild(owner, child)) && (child.isDirectory() || !child.delete())) {
                    return;
                }
            }
            new File(owner, id + ".owner").delete();
            owner.delete();
        } catch (IOException | SecurityException ignored) {
            // The next database start can retry removal of an orphan.
        }
    }

    public static long storageBytes(File root) {
        File store = new File(root, DIRECTORY);
        try {
            if (!store.isDirectory() || !safeChild(root, store)) {
                return 0;
            }
            long bytes = 0;
            File[] owners = store.listFiles();
            if (owners != null) {
                for (File owner : owners) {
                    if (!safeChild(store, owner)) {
                        continue;
                    }
                    for (String name : new String[] {FILENAME, PENDING}) {
                        File member = new File(owner, name);
                        if (safeChild(owner, member) && member.isFile()) {
                            bytes += member.length();
                        }
                    }
                }
            }
            return bytes;
        } catch (IOException | SecurityException failure) {
            return Long.MAX_VALUE;
        }
    }

    public static void recover(File root, Set<UUID> committed) {
        File store = new File(root, DIRECTORY);
        try {
            if (!store.isDirectory() || !safeChild(root, store)) {
                return;
            }
            File[] directories = store.listFiles();
            if (directories == null) {
                return;
            }
            for (File owner : directories) {
                UUID id;
                try {
                    id = UUID.fromString(owner.getName());
                } catch (IllegalArgumentException unknown) {
                    continue;
                }
                if (owner.getName().equals(id.toString()) && !committed.contains(id)) {
                    discard(root, id);
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Recovery is best effort. Caller attachments never enter this directory.
        }
    }
}
