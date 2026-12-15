package backtraceio.library.database;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import backtraceio.gson.JsonObject;
import backtraceio.gson.JsonParser;
import backtraceio.library.breadcrumbs.BreadcrumbSnapshot;
import backtraceio.library.logger.BacktraceLogger;
import backtraceio.library.logger.BacktraceMockLogger;
import backtraceio.library.logger.Logger;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.services.BacktraceDatabaseContext;
import backtraceio.library.services.BacktraceDatabaseFileContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BreadcrumbRecordLifecycleTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private Logger savedLogger;
    private Path root;
    private BacktraceDatabaseContext store;

    @Before
    public void setup() throws Exception {
        savedLogger = BacktraceLogger.getLogger();
        BacktraceLogger.setLogger(new BacktraceMockLogger());
        root = files.newFolder("db").toPath();
        store = new BacktraceDatabaseContext(new BacktraceDatabaseSettings(root.toString()));
    }

    @After
    public void restoreLogger() {
        BacktraceLogger.setLogger(savedLogger);
    }

    private BacktraceData report() {
        BacktraceReport report = new BacktraceReport(
                "capture",
                Collections.singletonList(
                        root.resolve(BreadcrumbSnapshot.FILENAME).toString()));
        report.attributes.put("breadcrumbs.lastId", 3L);
        return new BacktraceData(
                report.uuid.toString(),
                null,
                1,
                "java",
                "test",
                Collections.singletonMap("breadcrumbs.lastId", "3"),
                "main",
                null,
                report,
                Collections.emptyMap(),
                null,
                Collections.emptyMap());
    }

    @Test
    public void lateCompletionAfterClearCannotDeleteReusedUuid() {
        BacktraceData data = report();
        BacktraceDatabaseRecord oldHandle = store.add(data);
        assertNotNull(oldHandle);
        store.clear();
        BacktraceDatabaseRecord next = store.add(data);
        assertNotNull(next);
        assertFalse(store.contains(oldHandle));
        assertFalse(store.delete(oldHandle));
        oldHandle.delete();
        assertEquals(1, store.count());
        assertTrue(next.valid());
        // A newly reopened, bound handle can still be used to remove the current record.
        BacktraceDatabaseRecord reopened = BacktraceDatabaseRecord.readFromFile(
                Paths.get(next.getRecordPath()).toFile());
        assertNotNull(reopened);
        assertTrue(store.delete(reopened));
        assertEquals(0, store.count());
    }

    @Test
    public void reopenedMetadataReadsAndDeletesOnlyItsLocalSiblings() throws Exception {
        BacktraceData data = report();
        BacktraceDatabaseRecord first = store.add(data);
        Path moved = Files.move(root, root.resolveSibling("moved-db"));
        Files.createDirectory(root);
        // Another database has now used the original directory and the same UUID.
        data.report.message = "different capture";
        BacktraceDatabaseContext otherStore =
                new BacktraceDatabaseContext(new BacktraceDatabaseSettings(root.toString()));
        BacktraceDatabaseRecord other = otherStore.add(data);
        Path metadata = moved.resolve(Paths.get(first.getRecordPath()).getFileName());
        BacktraceDatabaseRecord restored = BacktraceDatabaseRecord.readFromFile(metadata.toFile());
        assertNotNull(restored);
        assertEquals("capture", restored.getBacktraceData().getReport().message);
        assertEquals(
                Collections.singletonList(
                        moved.resolve(BreadcrumbSnapshot.FILENAME).toString()),
                restored.getBacktraceData().getAttachmentPaths());
        assertFalse(otherStore.delete(restored));
        restored.delete();
        assertFalse(Files.exists(metadata));
        assertTrue(other.valid());
        assertEquals("different capture", other.getBacktraceData().getReport().message);
    }

    @Test
    public void unknownVersionCannotFallBackToTheSharedLegacyQueue() throws Exception {
        Path live = root.resolve(BreadcrumbSnapshot.FILENAME);
        byte[] original = {12, 34, 56};
        Files.write(live, original);
        BacktraceDatabaseRecord record = store.add(report());
        Path metadata = Paths.get(record.getRecordPath());
        BacktraceDatabaseRecord legacy = BacktraceDatabaseRecord.readFromFile(metadata.toFile());
        assertEquals(
                Collections.singletonList(live.toString()),
                legacy.getBacktraceData().getAttachmentPaths());
        JsonObject envelope = JsonParser.parseString(new String(Files.readAllBytes(metadata), StandardCharsets.UTF_8))
                .getAsJsonObject();
        envelope.addProperty("BreadcrumbSnapshotVersion", 42);
        Files.write(metadata, envelope.toString().getBytes(StandardCharsets.UTF_8));
        BacktraceDatabaseRecord unknown = BacktraceDatabaseRecord.readFromFile(metadata.toFile());
        BacktraceData partial = unknown.getBacktraceData();
        assertTrue(partial.getAttachmentPaths().isEmpty());
        assertFalse(partial.attributes.containsKey("breadcrumbs.lastId"));
        assertFalse(partial.report.attributes.containsKey("breadcrumbs.lastId"));
        assertEquals("unavailable", partial.attributes.get("breadcrumbs.snapshot"));
        assertEquals("unavailable", partial.report.attributes.get("breadcrumbs.snapshot"));
        unknown.delete();
        new BacktraceDatabaseFileContext(root.toString(), 0, 0).clear();
        assertArrayEquals(original, Files.readAllBytes(live));
    }
}
