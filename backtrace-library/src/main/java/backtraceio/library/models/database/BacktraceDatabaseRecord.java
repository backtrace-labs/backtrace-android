package backtraceio.library.models.database;

import android.content.Context;
import backtraceio.gson.annotations.SerializedName;
import backtraceio.library.breadcrumbs.BreadcrumbSnapshot;
import backtraceio.library.common.BacktraceSerializeHelper;
import backtraceio.library.common.BacktraceStringHelper;
import backtraceio.library.common.FileHelper;
import backtraceio.library.interfaces.DatabaseRecordWriter;
import backtraceio.library.logger.BacktraceLogger;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.json.PreparedReportSnapshot;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class BacktraceDatabaseRecord {

    private static final transient String LOG_TAG = BacktraceDatabaseRecord.class.getSimpleName();

    /**
     * Path to database directory
     */
    private transient String path;

    private transient UUID storageId;
    private transient volatile boolean retired;
    private transient File storedRoot;
    private transient int publishedBreadcrumbBytes;

    /** Identity bound to the validated metadata file, independent of the public compatibility field. */
    public UUID getStorageId() {
        return storageId;
    }

    /** An old callback must not identify a new record that reuses a deleted record's UUID. */
    public boolean identifies(BacktraceDatabaseRecord other) {
        return this == other
                || (!retired
                        && storageId != null
                        && storageId.equals(other.storageId)
                        && recordPath != null
                        && recordPath.equals(other.recordPath));
    }

    // Ownership is derived from the trusted database directory and metadata filename.
    // No stored attachment path grants deletion authority.
    @SerializedName("BreadcrumbSnapshotVersion")
    private Integer breadcrumbSnapshotVersion;

    @SerializedName("BreadcrumbSnapshotCursor")
    private Long breadcrumbSnapshotCursor;

    @SerializedName("BreadcrumbSnapshotSHA256")
    private byte[] breadcrumbSnapshotChecksum;

    public boolean ownsBreadcrumbSnapshot() {
        return Integer.valueOf(1).equals(breadcrumbSnapshotVersion);
    }

    /**
     * Id
     */
    @SerializedName("Id")
    public UUID id;

    /**
     * Check if current record is in use
     */
    public transient volatile boolean locked = false;

    /**
     * record writer
     */
    private final transient DatabaseRecordWriter recordWriter;

    /**
     * Path to json stored all information about current record
     */
    @SerializedName("RecordName")
    private String recordPath;

    /**
     * Path to a diagnostic data json
     */
    @SerializedName("DataPath")
    private String diagnosticDataPath;

    /**
     * Path to Backtrace Report json
     */
    @SerializedName("ReportPath")
    private String reportPath;

    /**
     * Total size of record
     */
    @SerializedName("Size")
    private long size;

    /**
     * Stored record
     */
    private transient BacktraceData record;

    public BacktraceDatabaseRecord(BacktraceData data, String path) {
        this.id = UUID.fromString(data.getUuid());
        this.storageId = this.id;
        this.record = data;
        this.path = path;
        this.recordWriter = new BacktraceDatabaseRecordWriter(path);
    }

    public BacktraceDatabaseRecord(
            String id, String path, String recordPath, String diagnosticDataPath, String reportPath, long size) {
        this.id = UUID.fromString(id);
        this.storageId = this.id;
        this.recordPath = recordPath;
        this.diagnosticDataPath = diagnosticDataPath;
        this.reportPath = reportPath;
        this.path = path;
        this.size = size;
        this.recordWriter = new BacktraceDatabaseRecordWriter(path);

        this.record = getBacktraceData();
    }

    /**
     * Read single record from file
     *
     * @param file current file
     * @return saved database record
     */
    public static BacktraceDatabaseRecord readFromFile(File file) {
        BacktraceLogger.d(LOG_TAG, "Reading JSON from passed file");
        try {
            File directory = file.getAbsoluteFile().getParentFile();
            if (!file.isFile() || !isDirectMember(directory, file)) {
                return null;
            }
            String json = FileHelper.readFile(file);
            if (BacktraceStringHelper.isNullOrEmpty(json)) {
                return null;
            }
            BacktraceDatabaseRecord restored = BacktraceSerializeHelper.fromJson(json, BacktraceDatabaseRecord.class);
            if (restored == null
                    || restored.id == null
                    || restored.size < 0
                    || !file.getName().equals(restored.id + "-record.json")) {
                return null;
            }
            // The metadata file establishes the trusted directory and UUID.
            // Bind all sidecars there, even if Android now exposes that directory under another absolute path.
            if (restored.recordPath == null || restored.diagnosticDataPath == null || restored.reportPath == null) {
                return null;
            }
            File previousDirectory = new File(restored.recordPath).getParentFile();
            if (previousDirectory != null
                    && previousDirectory.isAbsolute()
                    && previousDirectory.equals(new File(restored.diagnosticDataPath).getParentFile())
                    && previousDirectory.equals(new File(restored.reportPath).getParentFile())) {
                // Used only to recognize the original spelling of an SDK-owned attachment.
                restored.storedRoot = previousDirectory;
            }
            restored.recordPath = restored.bindMember(directory, "record", restored.recordPath);
            restored.diagnosticDataPath = restored.bindMember(directory, "attachment", restored.diagnosticDataPath);
            restored.reportPath = restored.bindMember(directory, "report", restored.reportPath);
            restored.path = directory.getAbsolutePath();
            restored.storageId = restored.id;
            return restored;
        } catch (IOException | RuntimeException invalid) {
            BacktraceLogger.w(LOG_TAG, "Invalid record metadata");
            return null;
        }
    }

    private static boolean isDirectMember(File directory, File file) throws IOException {
        return directory != null
                && file.getCanonicalFile().equals(new File(directory.getCanonicalFile(), file.getName()));
    }

    private String bindMember(File directory, String kind, String stored) throws IOException {
        File expected = new File(directory, id + "-" + kind + ".json");
        if (!expected.getName().equals(new File(stored).getName()) || !isDirectMember(directory, expected)) {
            throw new IOException("Invalid record member");
        }
        return expected.getAbsolutePath();
    }

    public String getRecordPath() {
        return recordPath;
    }

    public String getDiagnosticDataPath() {
        return diagnosticDataPath;
    }

    public String getReportPath() {
        return reportPath;
    }

    public long getSize() {
        return size;
    }

    /**
     * Get BacktraceData object related to db record
     * @deprecated The {@code context} parameter is no longer used and this method will be removed in future versions.
     * Please use {@link #getBacktraceData()} instead.
     *
     * <p>The {@code context} parameter has no effect on the behavior of this method.</p>
     *
     * @param context The unused context parameter.
     * @return The BacktraceData object related to db record
     */
    @Deprecated
    public BacktraceData getBacktraceData(Context context) {
        return getBacktraceData();
    }
    /**
     * Get valid BacktraceData from current record
     * @return valid BacktraceData object
     */
    public BacktraceData getBacktraceData() {
        if (this.record != null) {
            return this.record;
        }

        if (!this.valid()) {
            BacktraceLogger.w(LOG_TAG, "Database record is invalid");
            return null;
        }

        String jsonData = FileHelper.readFile(new File(this.diagnosticDataPath));
        String jsonReport = FileHelper.readFile(new File(this.reportPath));

        // deserialize data - if deserialize fails, we receive invalid entry
        try {
            BacktraceLogger.d(LOG_TAG, "Deserialization diagnostic data");
            BacktraceData data = PreparedReportSnapshot.fromStorage(jsonData, jsonReport);
            if (data == null || data.getReport() == null) {
                return null;
            }
            if (ownsBreadcrumbSnapshot()) {
                if (storageId == null
                        || !storageId.toString().equals(data.getUuid())
                        || !storageId.equals(data.getReport().uuid)) {
                    return null;
                }
                BreadcrumbSnapshot.validateForRetry(
                        data,
                        new File(path),
                        storageId,
                        breadcrumbSnapshotChecksum,
                        breadcrumbSnapshotCursor,
                        storedRoot);
            } else if (path != null) {
                // A legacy record may reference the shared live queue.
                // Never adopt an unowned per-report snapshot (or an unrecognized version) as an ordinary attachment.
                boolean legacy = breadcrumbSnapshotVersion == null || breadcrumbSnapshotVersion == 0;
                if (!legacy
                        || BreadcrumbSnapshot.restoreLegacyReference(
                                data.getAttachmentPaths(), new File(path), storedRoot)) {
                    BreadcrumbSnapshot.selectAfterFilter(data, null, true);
                }
            }
            return data;
        } catch (Exception ex) {
            BacktraceLogger.e(LOG_TAG, "Exception occurs on deserialization of diagnostic data", ex);
            return null;
        }
    }

    /**
     * Save data to internal app storage
     *
     * @return is saving successful
     */
    public boolean save() {
        if (retired || storageId == null || !storageId.equals(id) || record == null) {
            return false;
        }
        String previousRecordPath = this.recordPath;
        try {
            BacktraceLogger.d(LOG_TAG, "Trying saving data to internal app storage");
            if (recordPath == null
                    && (new File(path, storageId + "-record.json").exists()
                            || new File(path, storageId + "-attachment.json").exists()
                            || new File(path, storageId + "-report.json").exists())) {
                return false;
            }
            if (!ownsBreadcrumbSnapshot() && record.pendingBreadcrumbs != null) {
                try {
                    record.pendingBreadcrumbs.publish(new File(path), storageId);
                    breadcrumbSnapshotVersion = 1;
                    breadcrumbSnapshotCursor = record.pendingBreadcrumbs.getCursor();
                    breadcrumbSnapshotChecksum = record.pendingBreadcrumbs.checksum();
                    publishedBreadcrumbBytes = record.pendingBreadcrumbs.size();
                } catch (IOException | SecurityException unavailable) {
                    record.pendingBreadcrumbs.unavailable(record);
                }
            }
            size = publishedBreadcrumbBytes;
            this.diagnosticDataPath = save(record, String.format("%s-attachment", storageId));
            if (this.diagnosticDataPath.isEmpty()) {
                return false;
            }
            this.reportPath = save(record.getReport(), String.format("%s-report", storageId));
            if (this.reportPath.isEmpty()) {
                return false;
            }

            this.recordPath = new File(this.path, String.format("%s-record.json", storageId)).getAbsolutePath();

            // The metadata stores its own size. Include the final decimal field width.
            long payloadSize = size;
            long measured;
            do {
                measured = size;
                size = payloadSize + BacktraceSerializeHelper.toJson(this).getBytes(StandardCharsets.UTF_8).length;
            } while (size != measured);
            recordWriter.write(this, String.format("%s-record", storageId));
            return true;
        } catch (Exception ex) {
            // The expected metadata path was needed for serialization.
            // If the write failed, the attempted path is not owned by this record.
            this.recordPath = previousRecordPath;
            BacktraceLogger.e(LOG_TAG, "Received IOException while saving data to database", ex);
            return false;
        }
    }

    /**
     * Save single file from database record
     *
     * @param data   single json file
     * @param prefix file prefix
     * @return path to file
     */
    private String save(Object data, String prefix) {
        try {
            if (data == null) {
                BacktraceLogger.w(LOG_TAG, "Passed data parameter is null");
                return "";
            }
            String json = BacktraceSerializeHelper.toJson(data);
            byte[] file = json.getBytes(StandardCharsets.UTF_8);
            this.size += file.length;
            return recordWriter.write(file, prefix);
        } catch (Exception ex) {
            BacktraceLogger.e(LOG_TAG, "Received IOException while saving data to database", ex);
            return ""; // TODO: consider a better solution
        }
    }

    /**
     * Check if all necessary files declared on record exists
     *
     * @return is record valid
     */
    public boolean valid() {
        return diagnosticDataPath != null
                && reportPath != null
                && new File(diagnosticDataPath).isFile()
                && new File(reportPath).isFile();
    }

    /**
     * Delete all record files
     */
    public void delete() {
        if (retired) {
            return;
        }
        retired = true;
        BacktraceLogger.d(LOG_TAG, "Trying delete files from database");
        delete(this.reportPath);
        delete(this.diagnosticDataPath);
        delete(this.recordPath);
        if (ownsBreadcrumbSnapshot() && path != null) {
            BreadcrumbSnapshot.discard(new File(path), storageId);
        }
    }

    /**
     * Delete single file on database record
     *
     * @param path path to file
     */
    private void delete(String path) {
        try {
            if (path != null && !path.isEmpty() && new File(path).isFile()) {
                BacktraceLogger.d(LOG_TAG, "Passed path exist, trying delete file on database record");
                new File(path).delete();
            }
        } catch (Exception ex) {
            BacktraceLogger.e(LOG_TAG, String.format("Cannot delete file: %s", path), ex);
        }
    }

    public boolean close() {
        BacktraceLogger.d(LOG_TAG, "Trying unlock database record");
        try {
            this.record = null;
            this.locked = false;
            BacktraceLogger.d(LOG_TAG, "Record unlocked");
            return true;
        } catch (Exception e) {
            BacktraceLogger.e(LOG_TAG, "Can not unlock record");
        }
        return false;
    }
}
