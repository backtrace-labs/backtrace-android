package backtraceio.library.interfaces;

import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.database.BacktraceDatabaseRecord;

/** Optional storage capability for persisting the payload accepted by the before-send listener. */
public interface PreparedDatabase extends Database {
    /** Whether this implementation accepts prepared reports through {@link #addPrepared}. */
    default boolean supportsPreparedReports() {
        return true;
    }

    /** Store the accepted payload without rebuilding it from current client attributes. */
    BacktraceDatabaseRecord addPrepared(BacktraceData preparedData);
}
