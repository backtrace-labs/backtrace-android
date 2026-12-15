package backtraceio.library.models.json;

import backtraceio.gson.Gson;
import backtraceio.gson.JsonParser;
import backtraceio.gson.JsonPrimitive;
import backtraceio.gson.JsonSerializer;
import backtraceio.library.common.serialization.BacktraceGsonBuilder;
import backtraceio.library.models.BacktraceData;

/** Detaches accepted report values on submission and restores the same wire values on retry. */
public final class PreparedReportSnapshot {
    // Gson normally widens these wrappers to Long in a JSON tree.
    // Callbacks can observe their Java types through the report's Map<String, Object>.
    private static final JsonSerializer<Number> BOXED_INTEGER = (value, type, context) -> new JsonPrimitive(value);
    private static final Gson GSON = new BacktraceGsonBuilder()
            .buildGson()
            .newBuilder()
            .registerTypeAdapter(Byte.class, BOXED_INTEGER)
            .registerTypeAdapter(Short.class, BOXED_INTEGER)
            .registerTypeAdapter(Integer.class, BOXED_INTEGER)
            // A tree supplies the live number. Text from disk supplies the exact JSON number token,
            // including integers above 2^53, without an intermediate double.
            .setObjectToNumberStrategy(reader -> JsonParser.parseReader(reader).getAsNumber())
            .create();

    private PreparedReportSnapshot() {}

    public static BacktraceData copyOf(BacktraceData source) {
        BacktraceData frozen = GSON.fromJson(GSON.toJsonTree(source, BacktraceData.class), BacktraceData.class);
        // The report is transient on BacktraceData and is stored in its own document.
        BacktraceReport report = source.getReport();
        frozen.report = GSON.fromJson(GSON.toJsonTree(report, BacktraceReport.class), BacktraceReport.class);
        frozen.report.restoreLiveMetadata(report);
        return frozen;
    }

    /** Restore the diagnostic and report documents written by the built-in database. */
    public static BacktraceData fromStorage(String diagnosticJson, String reportJson) {
        BacktraceData data = GSON.fromJson(diagnosticJson, BacktraceData.class);
        if (data != null) {
            data.report = GSON.fromJson(reportJson, BacktraceReport.class);
        }
        return data;
    }
}
