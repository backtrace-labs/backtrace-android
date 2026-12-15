package backtraceio.library.events;

import backtraceio.library.models.BacktraceData;

/** Customizes a diagnostic report before submission. */
public interface OnBeforeSendEventListener {
    /**
     * With the built-in database or a store that opts into prepared reports, this runs before storage.
     * Returning null drops the report.
     * An accepted report is captured once for the initial send and subsequent retries.
     * A legacy database retains its original callback order.
     *
     * <p>The diagnostic attributes and the source report's attributes are separate.
     * To remove a value from both stored documents, remove it from both maps.
     *
     * <p>With built-in breadcrumb storage, a handled report proposes a snapshot of the breadcrumb log at capture time.
     * Remove its attachment path or its {@code breadcrumbs.lastId} attribute in the listener to omit that history.
     * The snapshot file is written after this callback accepts the report.
     * Other attachment paths continue to refer to their original files.
     *
     * @param data the diagnostic report for this submission
     * @return the report to submit, or null to drop it when using prepared storage
     */
    BacktraceData onEvent(BacktraceData data);
}
