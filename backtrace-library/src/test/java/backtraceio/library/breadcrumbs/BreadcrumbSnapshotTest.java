package backtraceio.library.breadcrumbs;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.content.Context;
import backtraceio.library.BacktraceDatabase;
import backtraceio.library.enums.BacktraceBreadcrumbLevel;
import backtraceio.library.enums.BacktraceBreadcrumbType;
import backtraceio.library.enums.database.RetryBehavior;
import backtraceio.library.logger.BacktraceLogger;
import backtraceio.library.logger.Logger;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.models.json.PreparedReportSnapshot;
import backtraceio.library.services.BacktraceDatabaseContext;
import backtraceio.library.services.BacktraceDatabaseFileContext;
import com.squareup.tape.QueueFile;
import java.io.DataInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Exercises the real Tape format, native record writer, metadata reader, retry and retirement on disk. */
public class BreadcrumbSnapshotTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private Path root;
    private Path caller;
    private BacktraceBreadcrumbsLogManager log;
    private BacktraceDatabaseContext store;
    private BacktraceDatabaseFileContext files;
    private Logger previous;

    @Before
    public void prepare() throws Exception {
        previous = BacktraceLogger.getLogger();
        BacktraceLogger.setLogger(new Logger() {
            public int d(String t, String m) {
                return 0;
            }

            public int w(String t, String m) {
                return 0;
            }

            public int e(String t, String m) {
                return 0;
            }

            public int e(String t, String m, Throwable e) {
                return 0;
            }
        });
        root = temporary.newFolder("database").toPath();
        caller = Files.write(root.resolve("caller-file.txt"), new byte[] {1, 2, 3});
        log = new BacktraceBreadcrumbsLogManager(
                root.resolve(BreadcrumbSnapshot.FILENAME).toString(), 4096);
        log.setCurrentBreadcrumbId(0);
        BacktraceDatabaseSettings settings = new BacktraceDatabaseSettings(root.toString());
        settings.setRetryLimit(1);
        store = new BacktraceDatabaseContext(settings);
        files = new BacktraceDatabaseFileContext(root.toString(), 0, 0);
    }

    @After
    public void restore() {
        BacktraceLogger.setLogger(previous);
    }

    private void append(String message) {
        assertTrue(log.addBreadcrumb(message, null, BacktraceBreadcrumbType.MANUAL, BacktraceBreadcrumbLevel.INFO));
    }

    private BacktraceData capture() throws Exception {
        BacktraceReport report = new BacktraceReport("handled", Collections.singletonList(caller.toString()));
        BreadcrumbSnapshot snapshot = log.snapshot(root.toString(), report.uuid);
        snapshot.attach(report);
        HashMap<String, String> attrs = new HashMap<>();
        attrs.put(
                "breadcrumbs.lastId",
                report.attributes.get("breadcrumbs.lastId").toString());
        BacktraceData data = new BacktraceData(
                report.uuid.toString(),
                null,
                1,
                "java",
                "contract",
                attrs,
                "original",
                new String[0],
                report,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap());
        data.pendingBreadcrumbs = snapshot;
        return data;
    }

    private static Path owned(BacktraceData data) {
        return data.getAttachmentPaths().stream()
                .map(Paths::get)
                .filter(p -> p.getFileName().toString().equals(BreadcrumbSnapshot.FILENAME))
                .findFirst()
                .orElseThrow(AssertionError::new);
    }

    private static List<JSONObject> decode(Path file) throws Exception {
        List<JSONObject> result = new ArrayList<>();
        QueueFile queue = new QueueFile(file.toFile());
        try {
            queue.forEach((in, count) -> {
                byte[] bytes = new byte[count];
                new DataInputStream(in).readFully(bytes);
                try {
                    result.add(new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
                } catch (org.json.JSONException malformed) {
                    throw new java.io.IOException("Malformed snapshot entry", malformed);
                }
            });
        } finally {
            queue.close();
        }
        return result;
    }

    private static BacktraceData reopen(BacktraceDatabaseRecord record) {
        BacktraceDatabaseRecord loaded = BacktraceDatabaseRecord.readFromFile(new File(record.getRecordPath()));
        assertNotNull(loaded);
        assertTrue(loaded.ownsBreadcrumbSnapshot());
        return loaded.getBacktraceData();
    }

    @Test
    public void clearRolloverAndReopenRetainOnlyCapturedEntries() throws Exception {
        append("private-first-capture");
        BacktraceData a = capture();
        BacktraceDatabaseRecord record = store.add(a);
        assertNotNull(record);
        Path saved = owned(a);
        byte[] initial = Files.readAllBytes(saved);
        assertEquals("1", a.attributes.get("breadcrumbs.lastId"));
        assertEquals("private-first-capture", decode(saved).get(0).getString("message"));
        assertTrue(log.clear());
        append("next-session");
        for (int i = 0; i < 130; i++) {
            append("rotate-" + i);
            assertEquals(4096, Files.size(root.resolve(BreadcrumbSnapshot.FILENAME)));
        }
        BacktraceData b = capture();
        assertNotNull(store.add(b));
        assertNotEquals(saved, owned(b));
        assertFalse(new String(Files.readAllBytes(owned(b)), StandardCharsets.UTF_8).contains("private-first-capture"));
        assertFalse(new String(Files.readAllBytes(owned(b)), StandardCharsets.UTF_8).contains("next-session"));
        List<JSONObject> recent = decode(owned(b));
        assertEquals(130, recent.get(recent.size() - 1).getLong("id"));
        for (int retry = 0; retry < 3; ++retry) {
            BacktraceData again = reopen(record);
            assertArrayEquals(initial, Files.readAllBytes(owned(again)));
            assertEquals("1", again.attributes.get("breadcrumbs.lastId"));
        }
        assertTrue(store.delete(record));
        assertFalse(Files.exists(saved));
        assertTrue(Files.isRegularFile(owned(b)));
        assertFalse(store.delete(record));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(caller));
    }

    @Test
    public void quotaIncludesSnapshotAndLockedExpiryPreservesActiveReaders() throws Exception {
        append("quota");
        BacktraceData data = capture();
        BacktraceDatabaseRecord r = store.add(data);
        Path image = owned(data);
        assertTrue(r.save());
        assertEquals(image, owned(r.getBacktraceData()));
        assertEquals("1", r.getBacktraceData().attributes.get("breadcrumbs.lastId"));
        assertEquals(
                Files.size(image)
                        + Files.size(Paths.get(r.getRecordPath()))
                        + Files.size(Paths.get(r.getReportPath()))
                        + Files.size(Paths.get(r.getDiagnosticDataPath())),
                r.getSize());
        assertEquals(r.getSize(), store.getDatabaseSize());
        assertFalse(new BacktraceDatabaseFileContext(root.toString(), 4095, 0).validFileConsistency());
        store.incrementBatchRetry();
        assertTrue(Files.exists(image));
        r.close();
        store.incrementBatchRetry();
        assertEquals(0, store.count());
        assertEquals(0, store.getDatabaseSize());
        assertFalse(Files.exists(image));
        assertTrue(Files.exists(caller));
    }

    @Test
    public void recordOverBudgetPersistsReportWithoutSnapshot() throws Exception {
        append("budget");
        BacktraceData data = capture();
        Path image = owned(data);
        BacktraceData plain = PreparedReportSnapshot.copyOf(data);
        data.pendingBreadcrumbs.unavailable(plain);
        BacktraceDatabaseRecord baseline = store.add(plain);
        assertNotNull(baseline);
        // JUnit and device stacks differ in size. Leave room for the report alone,
        // or the Tape image alone, but never both.
        final long limitBytes = Math.max(baseline.getSize(), data.pendingBreadcrumbs.size()) + 16;
        assertTrue(store.delete(baseline));
        BacktraceDatabaseSettings settings = new BacktraceDatabaseSettings(root.toString()) {
            @Override
            public long getMaxDatabaseSize() {
                return limitBytes;
            }
        };
        settings.setRetryBehavior(RetryBehavior.NoRetry);
        BacktraceDatabase db = new BacktraceDatabase(mock(Context.class), settings);
        db.start();
        assertTrue(data.pendingBreadcrumbs.size() < limitBytes);

        BacktraceDatabaseRecord saved = db.addPrepared(data);
        assertNotNull(saved);
        assertEquals(1, db.count());
        assertFalse(saved.ownsBreadcrumbSnapshot());
        assertFalse(Files.exists(image));
        assertTrue(saved.getSize() <= limitBytes);
        assertEquals(
                Files.size(Paths.get(saved.getRecordPath()))
                        + Files.size(Paths.get(saved.getReportPath()))
                        + Files.size(Paths.get(saved.getDiagnosticDataPath())),
                saved.getSize());

        BacktraceDatabaseRecord restored = BacktraceDatabaseRecord.readFromFile(new File(saved.getRecordPath()));
        assertNotNull(restored);
        assertFalse(restored.ownsBreadcrumbSnapshot());
        BacktraceData replay = restored.getBacktraceData();
        assertEquals(Collections.singletonList(caller.toString()), replay.getAttachmentPaths());
        assertEquals("unavailable", replay.attributes.get("breadcrumbs.snapshot"));
        assertFalse(replay.attributes.containsKey("breadcrumbs.lastId"));
        assertEquals("unavailable", replay.getReport().attributes.get("breadcrumbs.snapshot"));
        assertFalse(replay.getReport().attributes.containsKey("breadcrumbs.lastId"));
    }

    @Test
    public void snapshotFailureAndDuplicateIdLeaveExistingBytesIntact() throws Exception {
        append("first");
        BacktraceData data = capture();
        Path expected = owned(data);
        Files.createDirectories(expected.getParent());
        Files.write(expected, new byte[] {73});
        BacktraceDatabaseRecord admitted = store.add(data);
        assertNotNull(admitted);
        assertFalse(admitted.ownsBreadcrumbSnapshot());
        assertEquals(Collections.singletonList(caller.toString()), data.getAttachmentPaths());
        assertFalse(data.attributes.containsKey("breadcrumbs.lastId"));
        assertEquals("unavailable", data.attributes.get("breadcrumbs.snapshot"));
        String meta = new String(Files.readAllBytes(Paths.get(admitted.getRecordPath())), StandardCharsets.UTF_8);
        assertNull(store.add(data));
        assertEquals(meta, new String(Files.readAllBytes(Paths.get(admitted.getRecordPath())), StandardCharsets.UTF_8));
        files.removeOrphaned(store.get());
        assertArrayEquals(new byte[] {73}, Files.readAllBytes(expected));
        assertTrue(Files.exists(caller));
    }

    @Test
    public void filterReplacementCannotSendProposedPathForAnotherUuid() throws Exception {
        append("original");
        BacktraceData data = capture();
        BacktraceDatabaseRecord existing = store.add(data);
        Path first = owned(data);
        data.uuid = UUID.randomUUID().toString();
        data.getAttachmentPaths().add(root.resolve(BreadcrumbSnapshot.FILENAME).toString());
        BreadcrumbSnapshot.selectAfterFilter(data, data.pendingBreadcrumbs, false);
        assertEquals(Collections.singletonList(caller.toString()), data.getAttachmentPaths());
        assertNull(data.pendingBreadcrumbs);
        assertFalse(data.getAttachmentPaths().contains(first.toString()));
        assertFalse(data.attributes.containsKey("breadcrumbs.lastId"));
        assertTrue(Files.isRegularFile(first));
        assertTrue(store.delete(existing));
    }

    @Test
    public void filterCannotAddASecondRecognizedPathOrRestoreAFailedCapture() throws Exception {
        append("original");
        BacktraceData data = capture();
        Path path = owned(data);
        String legacy = root.resolve(BreadcrumbSnapshot.FILENAME).toString();
        data.getAttachmentPaths().add(legacy);
        data.getAttachmentPaths().add(path.toString());
        BreadcrumbSnapshot.selectAfterFilter(data, data.pendingBreadcrumbs, false);
        assertEquals(java.util.Arrays.asList(caller.toString(), path.toString()), data.getAttachmentPaths());
        BacktraceDatabaseRecord record = store.add(data);
        assertEquals(data.getAttachmentPaths(), reopen(record).getAttachmentPaths());
        data.getAttachmentPaths().add(legacy);
        BreadcrumbSnapshot.selectAfterFilter(data, null, true);
        assertEquals(Collections.singletonList(caller.toString()), data.getAttachmentPaths());
        assertNull(data.pendingBreadcrumbs);
        assertFalse(data.attributes.containsKey("breadcrumbs.lastId"));
        assertEquals("unavailable", data.attributes.get("breadcrumbs.snapshot"));
        assertTrue(store.delete(record));
    }

    @Test
    public void metadataWriteFailureRollsBackOnlyOwnedPayload() throws Exception {
        append("rollback");
        BacktraceData data = capture();
        Path expected = owned(data);
        BacktraceDatabaseRecord record = new BacktraceDatabaseRecord(data, root.toString());
        // Fail exactly the last write after the genuine payload writer has stored both JSON files.
        backtraceio.library.models.database.BacktraceDatabaseRecordWriter writer =
                new backtraceio.library.models.database.BacktraceDatabaseRecordWriter(root.toString()) {
                    @Override
                    public String write(Object metadata, String prefix) throws java.io.IOException {
                        throw new java.io.IOException("synthetic metadata failure");
                    }
                };
        java.lang.reflect.Field writerField = BacktraceDatabaseRecord.class.getDeclaredField("recordWriter");
        writerField.setAccessible(true);
        writerField.set(record, writer);
        assertFalse(record.save());
        record.delete();
        assertFalse(Files.exists(expected));
        assertFalse(Files.exists(root.resolve(data.uuid + "-report.json")));
        assertFalse(Files.exists(root.resolve(data.uuid + "-attachment.json")));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(caller));
    }

    @Test
    public void mutablePublicIdCannotRedirectCleanup() throws Exception {
        append("A");
        BacktraceData a = capture();
        BacktraceDatabaseRecord first = store.add(a);
        append("B");
        BacktraceData b = capture();
        BacktraceDatabaseRecord second = store.add(b);
        // Existing users can assign this public legacy field. It grants no filesystem ownership.
        first.id = second.id;
        assertTrue(store.delete(first));
        assertFalse(Files.exists(owned(a)));
        assertTrue(Files.isRegularFile(owned(b)));
        assertEquals(1, store.count());
        assertEquals(second.getStorageId().toString(), reopen(second).uuid);
    }

    @Test
    public void malformedRecordCannotAdoptOrDeleteAnotherRecordsSnapshot() throws Exception {
        append("owner A");
        BacktraceData a = capture();
        BacktraceDatabaseRecord first = store.add(a);
        append("owner B");
        BacktraceData b = capture();
        BacktraceDatabaseRecord second = store.add(b);
        Path original = owned(a);
        Path other = owned(b);
        Path report = Paths.get(first.getReportPath());
        String raw = new String(Files.readAllBytes(report), StandardCharsets.UTF_8);
        assertTrue(raw.contains(original.toString()));
        Files.write(report, raw.replace(original.toString(), other.toString()).getBytes(StandardCharsets.UTF_8));
        BacktraceData damaged = reopen(first);
        assertEquals(Collections.singletonList(caller.toString()), damaged.getAttachmentPaths());
        assertEquals("unavailable", damaged.attributes.get("breadcrumbs.snapshot"));
        Path metadata = Paths.get(first.getRecordPath());
        JSONObject spoof = new JSONObject(new String(Files.readAllBytes(metadata), StandardCharsets.UTF_8));
        spoof.put("Id", second.id.toString());
        Files.write(metadata, spoof.toString().getBytes(StandardCharsets.UTF_8));
        assertNull(BacktraceDatabaseRecord.readFromFile(metadata.toFile()));
        assertTrue(store.delete(first));
        assertTrue(Files.isRegularFile(other));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(caller));
    }

    @Test
    public void interruptedPublicationRecoversOnlyReservedOwnedFiles() throws Exception {
        append("interrupted");
        BacktraceData data = capture();
        data.pendingBreadcrumbs.publish(root.toFile(), UUID.fromString(data.uuid));
        Path orphan = owned(data);
        Path neighbor = Files.write(orphan.resolveSibling("caller-keeps"), new byte[] {31});
        Path partial = Files.write(root.resolve("bt-record-write-12345.tmp"), new byte[] {0});
        Path unknown = Files.write(root.resolve("temp_foreign.tmp"), new byte[] {5});
        files.removeOrphaned(Collections.emptyList());
        assertFalse(Files.exists(partial));
        assertTrue(Files.isRegularFile(unknown));
        assertFalse(Files.exists(orphan));
        assertTrue(Files.exists(caller));
        assertArrayEquals(new byte[] {31}, Files.readAllBytes(neighbor));
    }

    @Test
    public void retryRejectsSymlinkAndCorruptBytesWithoutDeletingCallerFile() throws Exception {
        append("owned");
        BacktraceData data = capture();
        BacktraceDatabaseRecord record = store.add(data);
        Path file = owned(data);
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        assertEquals("unavailable", reopen(record).attributes.get("breadcrumbs.snapshot"));
        Files.delete(file);
        Files.createSymbolicLink(file, caller);
        assertEquals(
                Collections.singletonList(caller.toString()), reopen(record).getAttachmentPaths());
        assertTrue(store.delete(record));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(caller));
    }

    @Test
    public void parallelAppendClearAndCaptureHaveConsistentQueueAndCursor() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> adds = workers.submit(() -> {
                start.await();
                for (int i = 0; i < 150; i++) append("entry-" + i);
                return null;
            });
            Future<?> clears = workers.submit(() -> {
                start.await();
                for (int i = 0; i < 20; i++) assertTrue(log.clear());
                return null;
            });
            Future<?> captures = workers.submit(() -> {
                start.await();
                for (int i = 0; i < 30; i++) {
                    BacktraceData data = capture();
                    BacktraceDatabaseRecord record = store.add(data);
                    List<JSONObject> entries = decode(owned(data));
                    long cursor = Long.parseLong(data.attributes.get("breadcrumbs.lastId"));
                    assertEquals(
                            cursor,
                            entries.isEmpty()
                                    ? 0
                                    : entries.get(entries.size() - 1).getLong("id") + 1);
                    assertTrue(store.delete(record));
                }
                return null;
            });
            start.countDown();
            for (Future<?> future : Arrays.asList(adds, clears, captures)) future.get(25, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void removingEitherCursorOrTheAttachmentOptsOutOfTheSnapshot() throws Exception {
        append("capture");
        for (int mutation = 0; mutation < 3; ++mutation) {
            BacktraceData data = capture();
            BreadcrumbSnapshot candidate = data.pendingBreadcrumbs;
            if (mutation == 0) data.attributes.remove("breadcrumbs.lastId");
            if (mutation == 1) data.getReport().attributes.remove("breadcrumbs.lastId");
            if (mutation == 2) data.getAttachmentPaths().remove(owned(data).toString());
            BreadcrumbSnapshot.selectAfterFilter(data, candidate, false);
            assertNull(data.pendingBreadcrumbs);
            assertEquals(Collections.singletonList(caller.toString()), data.getAttachmentPaths());
            assertFalse(data.attributes.containsKey("breadcrumbs.lastId"));
            assertFalse(data.getReport().attributes.containsKey("breadcrumbs.lastId"));
            assertFalse(data.attributes.containsKey("breadcrumbs.snapshot"));
        }
    }

    @Test
    public void rejectedAppendKeepsLastAcceptedCursor() throws Exception {
        append("kept");
        // The character limit allows this message; its UTF-8 bytes and JSON framing exceed 4096.
        char[] characters = new char[512];
        Arrays.fill(characters, (char) 1);
        assertFalse(log.addBreadcrumb(
                new String(characters) + new String(characters),
                null,
                BacktraceBreadcrumbType.MANUAL,
                BacktraceBreadcrumbLevel.INFO));
        BacktraceData data = capture();
        assertEquals("1", data.attributes.get("breadcrumbs.lastId"));
        assertNotNull(store.add(data));
        List<JSONObject> events = decode(owned(data));
        assertEquals(1, events.size());
        assertEquals("kept", events.get(0).getString("message"));
        assertEquals(0, events.get(0).getLong("id"));
    }

    @Test
    public void inconsistentStoredCursorDetachesOnlyItsOwnedBreadcrumb() throws Exception {
        append("captured");
        BacktraceData data = capture();
        BacktraceDatabaseRecord record = store.add(data);
        assertNotNull(record);
        Path diagnosticPath = Paths.get(record.getDiagnosticDataPath());
        JSONObject diagnostic = new JSONObject(new String(Files.readAllBytes(diagnosticPath), StandardCharsets.UTF_8));
        diagnostic.getJSONObject("attributes").put("breadcrumbs.lastId", "2");
        Files.write(diagnosticPath, diagnostic.toString().getBytes(StandardCharsets.UTF_8));
        Path reportPath = Paths.get(record.getReportPath());
        JSONObject report = new JSONObject(new String(Files.readAllBytes(reportPath), StandardCharsets.UTF_8));
        report.getJSONObject("attributes").put("breadcrumbs.lastId", 2);
        Files.write(reportPath, report.toString().getBytes(StandardCharsets.UTF_8));

        BacktraceData retry = reopen(record);
        assertEquals(Collections.singletonList(caller.toString()), retry.getAttachmentPaths());
        assertFalse(retry.attributes.containsKey("breadcrumbs.lastId"));
        assertFalse(retry.getReport().attributes.containsKey("breadcrumbs.lastId"));
        assertEquals("unavailable", retry.attributes.get("breadcrumbs.snapshot"));
        assertEquals("unavailable", retry.getReport().attributes.get("breadcrumbs.snapshot"));
    }

    @Test
    public void movingTheStoreRebindsOnlyItsOwnedAndLegacyPaths() throws Exception {
        append("old directory");
        BacktraceData ownerData = capture();
        BacktraceDatabaseRecord owner = store.add(ownerData);
        Path oldImage = owned(ownerData);
        byte[] original = Files.readAllBytes(oldImage);
        BacktraceData legacyData = capture();
        legacyData.pendingBreadcrumbs = null;
        legacyData.getAttachmentPaths().clear();
        legacyData
                .getAttachmentPaths()
                .add(root.resolve(BreadcrumbSnapshot.FILENAME).toString());
        BacktraceDatabaseRecord legacy = store.add(legacyData);

        Path moved = Files.move(root, root.resolveSibling("new-root"));
        Files.createDirectories(oldImage.getParent());
        Files.write(oldImage, new byte[] {99});
        Path ownerMetadata = moved.resolve(Paths.get(owner.getRecordPath()).getFileName());
        BacktraceData restored =
                BacktraceDatabaseRecord.readFromFile(ownerMetadata.toFile()).getBacktraceData();
        Path currentImage = moved.resolve(root.relativize(oldImage));
        assertEquals(currentImage, owned(restored));
        assertArrayEquals(original, Files.readAllBytes(currentImage));
        assertEquals("1", restored.attributes.get("breadcrumbs.lastId"));

        Path legacyMetadata = moved.resolve(Paths.get(legacy.getRecordPath()).getFileName());
        BacktraceData restoredLegacy =
                BacktraceDatabaseRecord.readFromFile(legacyMetadata.toFile()).getBacktraceData();
        assertEquals(
                Collections.singletonList(
                        moved.resolve(BreadcrumbSnapshot.FILENAME).toString()),
                restoredLegacy.getAttachmentPaths());

        // A path ending with the correct reserved filename and report UUID is insufficient.
        Path report = moved.resolve(Paths.get(owner.getReportPath()).getFileName());
        JSONObject body = new JSONObject(new String(Files.readAllBytes(report), StandardCharsets.UTF_8));
        org.json.JSONArray paths = body.getJSONArray("attachment-paths");
        int ownedIndex = ownerData.getAttachmentPaths().indexOf(oldImage.toString());
        paths.put(
                ownedIndex,
                moved.resolveSibling("foreign-root")
                        .resolve(root.relativize(oldImage))
                        .toString());
        Files.write(report, body.toString().getBytes(StandardCharsets.UTF_8));
        BacktraceData rejected =
                BacktraceDatabaseRecord.readFromFile(ownerMetadata.toFile()).getBacktraceData();
        assertEquals(Collections.singletonList(caller.toString()), rejected.getAttachmentPaths());
        assertEquals("unavailable", rejected.attributes.get("breadcrumbs.snapshot"));
        assertArrayEquals(new byte[] {99}, Files.readAllBytes(oldImage));
    }
}
