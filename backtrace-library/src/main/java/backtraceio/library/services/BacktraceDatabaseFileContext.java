package backtraceio.library.services;

import backtraceio.library.breadcrumbs.BreadcrumbSnapshot;
import backtraceio.library.interfaces.DatabaseFileContext;
import backtraceio.library.logger.BacktraceLogger;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

public class BacktraceDatabaseFileContext implements DatabaseFileContext {

    private static final transient String LOG_TAG = BacktraceDatabaseFileContext.class.getSimpleName();

    private final long _maxDatabaseSize;
    private final int _maxRecordNumber;
    private final File _databaseDirectory;
    private static final Pattern PENDING_MEMBER = Pattern.compile("bt-record-write--?[0-9]+\\.tmp");
    private static final Pattern RECORD_MEMBER = Pattern.compile(
            "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})-(report|record|attachment)\\.json");

    public BacktraceDatabaseFileContext(String databasePath, long maxDatabaseSize, int maxRecordNumber) {
        _maxDatabaseSize = maxDatabaseSize;
        _maxRecordNumber = maxRecordNumber;
        _databaseDirectory = new File(databasePath);
    }

    /**
     * Get all physical files stored in database directory
     *
     * @return all existing physical files
     */
    public Iterable<File> getAll() {
        File[] files = this._databaseDirectory.listFiles();
        if (files == null) {
            return Collections.emptyList();
        }
        return Arrays.asList(files);
    }

    /**
     * Get all valid physical records stored in database directory
     *
     * @return all existing physical records
     */
    public Iterable<File> getRecords() {
        BacktraceLogger.d(LOG_TAG, "Getting files from file context");
        File[] pagesTemplates = this._databaseDirectory.listFiles(BacktraceDatabaseFileContext::isMetadataFile);
        if (pagesTemplates == null) {
            return Collections.emptyList();
        }
        return Arrays.asList(pagesTemplates);
    }

    private static boolean isMetadataFile(File file) {
        String name = file.getName();
        return name.endsWith("-record.json") && RECORD_MEMBER.matcher(name).matches() && file.isFile();
    }

    /**
     * Valid all files consistencies
     *
     * @return is database consistent
     */
    public boolean validFileConsistency() {
        BacktraceLogger.d(LOG_TAG, "Checking the consistency of files in file context");
        Iterable<File> files = this.getAll();

        long size = 0;
        long totalRecordFiles = 0;

        for (File file : files) {
            if (isMetadataFile(file)) {
                totalRecordFiles++;
                if (_maxRecordNumber != 0 && _maxRecordNumber < totalRecordFiles) {
                    BacktraceLogger.w(LOG_TAG, "Total number of records is bigger than allowed");
                    return false;
                }
            }
            if (BreadcrumbSnapshot.DIRECTORY.equals(file.getName())) {
                long snapshots = BreadcrumbSnapshot.storageBytes(_databaseDirectory);
                if (snapshots > Long.MAX_VALUE - size) {
                    return false;
                }
                size += snapshots;
            } else if (file.isFile()) {
                size += file.length();
            }
            if (_maxDatabaseSize != 0 && size > _maxDatabaseSize) { // if _maxDatabaseSize == 0, size is unlimited
                BacktraceLogger.w(LOG_TAG, "Database size is bigger than allowed");
                return false;
            }
        }
        return true;
    }

    /**
     * Remove orphaned files existing in database directory
     *
     * @param existingRecords existing entries in BacktraceDatabaseContext
     */
    public void removeOrphaned(Iterable<BacktraceDatabaseRecord> existingRecords) {
        BacktraceLogger.d(LOG_TAG, "Removing orphaned files from file context");
        Set<UUID> records = new HashSet<>();
        Set<UUID> snapshots = new HashSet<>();
        for (BacktraceDatabaseRecord record : existingRecords) {
            records.add(record.getStorageId());
            if (record.ownsBreadcrumbSnapshot()) {
                snapshots.add(record.getStorageId());
            }
        }
        for (File file : getAll()) {
            java.util.regex.Matcher member = RECORD_MEMBER.matcher(file.getName());
            boolean retired = member.matches() && !records.contains(UUID.fromString(member.group(1)));
            if (file.isFile()
                    && (retired || PENDING_MEMBER.matcher(file.getName()).matches())) {
                file.delete();
            }
        }
        BreadcrumbSnapshot.recover(_databaseDirectory, snapshots);
    }

    public void clear() {
        removeOrphaned(Collections.emptyList());
    }
}
