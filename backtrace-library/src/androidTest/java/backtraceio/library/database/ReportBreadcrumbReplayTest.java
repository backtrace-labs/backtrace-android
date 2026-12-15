package backtraceio.library.database;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import backtraceio.library.BacktraceClient;
import backtraceio.library.BacktraceCredentials;
import backtraceio.library.BacktraceDatabase;
import backtraceio.library.common.BacktraceSerializeHelper;
import backtraceio.library.common.MultiFormRequestHelper;
import backtraceio.library.enums.BacktraceBreadcrumbType;
import backtraceio.library.enums.database.RetryBehavior;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceDataAttachmentsFileHelper;
import backtraceio.library.models.BacktraceResult;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.models.types.BacktraceResultStatus;
import com.squareup.tape.QueueFile;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 26)
public class ReportBreadcrumbReplayTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final BacktraceCredentials credentials = new BacktraceCredentials("http://127.0.0.1:1/json");
    private static final String CURSOR = "breadcrumbs.lastId";

    private BacktraceDatabaseSettings settings(Path root, RetryBehavior retry) {
        BacktraceDatabaseSettings settings =
                new BacktraceDatabaseSettings(root.resolve("db").toString());
        settings.setRetryBehavior(retry);
        settings.setRetryInterval(3);
        return settings;
    }

    private BacktraceClient captureClient(BacktraceDatabase db) {
        BacktraceClient client = new BacktraceClient(context, credentials, db);
        assertTrue(client.enableBreadcrumbs(context, EnumSet.of(BacktraceBreadcrumbType.MANUAL), 4096));
        return client;
    }

    private static void cleanup(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(file);
            }
        }
    }

    private static <T> T await(BlockingQueue<T> queue) throws InterruptedException {
        T item = queue.poll(15, TimeUnit.SECONDS);
        assertNotNull("Timed out waiting for SDK", item);
        return item;
    }

    private static List<JSONObject> entries(Path path) throws IOException {
        List<JSONObject> rows = new ArrayList<>();
        QueueFile queue = new QueueFile(path.toFile());
        try {
            queue.forEach((stream, size) -> {
                byte[] entry = new byte[size];
                new DataInputStream(stream).readFully(entry);
                try {
                    rows.add(new JSONObject(new String(entry, StandardCharsets.UTF_8)));
                } catch (JSONException e) {
                    throw new IOException(e);
                }
            });
        } finally {
            queue.close();
        }
        return rows;
    }

    // Fail the first attempt locally to leave the record in the real built-in database.
    private BacktraceData enqueue(BacktraceClient client, String label) throws Exception {
        AtomicReference<BacktraceData> sent = new AtomicReference<>();
        BlockingQueue<BacktraceResult> completed = new ArrayBlockingQueue<>(1);
        client.setOnRequestHandler(data -> {
            sent.set(data);
            return new BacktraceResult(data.getReport(), "deferred", BacktraceResultStatus.ServerError);
        });
        BacktraceReport caller = new BacktraceReport(label);
        client.send(caller, completed::add);
        assertEquals(BacktraceResultStatus.ServerError, await(completed).status);
        assertEquals(caller.uuid.toString(), sent.get().uuid);
        return sent.get();
    }

    private Path snapshot(BacktraceData data) {
        assertEquals(1, data.getAttachmentPaths().size());
        return Paths.get(data.getAttachmentPaths().get(0));
    }

    private void checkMultipart(BacktraceData data, byte[] expected) throws IOException {
        List<String> selected = BacktraceDataAttachmentsFileHelper.getValidAttachments(context, data);
        assertEquals(data.getAttachmentPaths(), selected);
        MultiFormRequestHelper.Request request = new MultiFormRequestHelper.Request();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        request.writeTo(output, BacktraceSerializeHelper.toJson(data), selected);
        // A one-byte charset preserves positions and bytes when separating the multipart fields.
        String body = output.toString(StandardCharsets.ISO_8859_1.name());
        String name = "filename=\"attachment_bt-breadcrumbs-0\"";
        int fileHeader = body.indexOf(name);
        assertTrue(fileHeader >= 0);
        int fileStart = body.indexOf("\r\n\r\n", fileHeader);
        assertTrue(fileStart > fileHeader);
        String boundary = request.getContentType().split("boundary=", 2)[1];
        String ending = "\r\n--" + boundary + "--\r\n";
        assertTrue(body.endsWith(ending));
        assertArrayEquals(
                expected,
                body.substring(fileStart + 4, body.length() - ending.length()).getBytes(StandardCharsets.ISO_8859_1));
    }

    private void saveExpected(Path root, String label, BacktraceData data) throws Exception {
        Path captured = snapshot(data);
        assertEquals(data.uuid, captured.getParent().getFileName().toString());
        List<JSONObject> rows = entries(captured);
        JSONObject last = rows.get(rows.size() - 1);
        assertEquals(label, last.getString("message"));
        long cursor = last.getLong("id") + 1;
        assertEquals(String.valueOf(cursor), data.attributes.get(CURSOR));
        assertEquals(cursor, ((Number) data.getReport().attributes.get(CURSOR)).longValue());
        JSONObject expected = new JSONObject().put("uuid", data.uuid).put("cursor", cursor);
        Files.write(root.resolve(label + ".json"), expected.toString().getBytes(StandardCharsets.UTF_8));
        Files.copy(captured, root.resolve(label + ".tape"));
    }

    private void capture(Path root) throws Exception {
        BacktraceDatabase db = new BacktraceDatabase(context, settings(root, RetryBehavior.NoRetry));
        BacktraceClient client = captureClient(db);
        assertTrue(client.addBreadcrumb("first"));
        BacktraceData first = enqueue(client, "first");
        saveExpected(root, "first", first);
        for (int i = 0; i < 80; i++) {
            assertTrue(client.addBreadcrumb("rollover-" + i));
        }
        assertTrue(client.addBreadcrumb("second"));
        BacktraceData second = enqueue(client, "second");
        saveExpected(root, "second", second);
        assertNotEquals(first.uuid, second.uuid);
        assertNotEquals(first.attributes.get(CURSOR), second.attributes.get(CURSOR));
        for (JSONObject entry : entries(snapshot(second))) {
            assertNotEquals("first", entry.getString("message"));
        }
        assertTrue(client.clearBreadcrumbs());
        assertTrue(client.addBreadcrumb("later-live-only"));
        Path live = Paths.get(db.getBreadcrumbs().getBreadcrumbLogPath());
        List<JSONObject> rows = entries(live);
        assertEquals("later-live-only", rows.get(rows.size() - 1).getString("message"));
        Files.copy(live, root.resolve("live.tape"));
        assertArrayEquals(Files.readAllBytes(root.resolve("first.tape")), Files.readAllBytes(snapshot(first)));
        assertArrayEquals(Files.readAllBytes(root.resolve("second.tape")), Files.readAllBytes(snapshot(second)));
        Files.write(
                root.resolve("capture.pid"), Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8));
    }

    private void replay(Path root, boolean newProcess) throws Exception {
        if (newProcess) {
            String pid = new String(Files.readAllBytes(root.resolve("capture.pid")), StandardCharsets.UTF_8);
            assertNotEquals(pid, Integer.toString(Process.myPid()));
        }
        BlockingQueue<String> retired = new ArrayBlockingQueue<>(2);
        BacktraceDatabase db =
                new BacktraceDatabase(
                        context, settings(root, newProcess ? RetryBehavior.ByInterval : RetryBehavior.NoRetry)) {
                    @Override
                    public void delete(BacktraceDatabaseRecord record) {
                        super.delete(record);
                        retired.add(record.id.toString());
                    }
                };
        BacktraceClient client = new BacktraceClient(context, credentials, db);
        BlockingQueue<BacktraceData> requests = new ArrayBlockingQueue<>(2);
        BlockingQueue<Boolean> release = new ArrayBlockingQueue<>(1);
        client.setOnRequestHandler(data -> {
            requests.add(data);
            try {
                if (release.poll(15, TimeUnit.SECONDS) != null) return new BacktraceResult();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new BacktraceResult(data.getReport(), "timeout", BacktraceResultStatus.ServerError);
        });
        if (!newProcess) db.flush();
        Set<String> remaining = new HashSet<>(Arrays.asList("first", "second"));
        for (int i = 0; i < 2; i++) {
            BacktraceData data = await(requests);
            String label = data.getReport().message;
            assertTrue(remaining.remove(label));
            JSONObject expected = new JSONObject(
                    new String(Files.readAllBytes(root.resolve(label + ".json")), StandardCharsets.UTF_8));
            assertEquals(expected.getString("uuid"), data.uuid);
            assertEquals(String.valueOf(expected.getLong("cursor")), data.attributes.get(CURSOR));
            assertEquals(
                    expected.getLong("cursor"),
                    ((Number) data.getReport().attributes.get(CURSOR)).longValue());
            Path image = snapshot(data);
            byte[] original = Files.readAllBytes(root.resolve(label + ".tape"));
            assertArrayEquals(original, Files.readAllBytes(image));
            checkMultipart(data, original);
            release.add(true);
            assertEquals(data.uuid, await(retired));
            assertFalse(Files.exists(image));
            assertArrayEquals(
                    Files.readAllBytes(root.resolve("live.tape")),
                    Files.readAllBytes(Paths.get(db.getBreadcrumbs().getBreadcrumbLogPath())));
        }
        assertFalse(db.get().iterator().hasNext());
    }

    /** Use independent capture and replay invocations with the same UUID to verify process restart. */
    @Test
    public void twoQueuedReportsKeepTheirOriginalBytesAndCursors() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String phase = args.getString("breadcrumbPhase", "both");
        assertTrue(Arrays.asList("both", "capture", "replay").contains(phase));
        UUID run = phase.equals("both") ? UUID.randomUUID() : UUID.fromString(args.getString("breadcrumbRun"));
        Path root = context.getNoBackupFilesDir().toPath().resolve("breadcrumb-test-" + run);
        if (!phase.equals("replay")) Files.createDirectory(root);
        boolean retain = false;
        try {
            if (!phase.equals("replay")) capture(root);
            if (!phase.equals("capture")) replay(root, phase.equals("replay"));
            retain = phase.equals("capture");
        } finally {
            if (!retain) cleanup(root);
        }
    }

    @Test
    public void filteringTheSnapshotDoesNotPublishAFileOrCursor() throws Exception {
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "breadcrumb-filter");
        try {
            BacktraceDatabase db = new BacktraceDatabase(context, settings(root, RetryBehavior.NoRetry));
            BacktraceClient client = captureClient(db);
            assertTrue(client.addBreadcrumb("filtered"));
            AtomicReference<Path> proposed = new AtomicReference<>();
            client.setOnBeforeSendEventListener(data -> {
                proposed.set(snapshot(data));
                data.getAttachmentPaths().clear();
                return data;
            });
            BacktraceData accepted = enqueue(client, "filtered");
            assertTrue(accepted.getAttachmentPaths().isEmpty());
            assertFalse(accepted.attributes.containsKey(CURSOR));
            assertFalse(accepted.getReport().attributes.containsKey(CURSOR));
            assertFalse(Files.exists(proposed.get()));
            BacktraceData restored = db.get().iterator().next().getBacktraceData();
            assertTrue(restored.getAttachmentPaths().isEmpty());
            assertFalse(restored.attributes.containsKey(CURSOR));
        } finally {
            cleanup(root);
        }
    }

    @Test
    public void retryOmitsDamagedSnapshotAndPreservesCallerFiles() throws Exception {
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "breadcrumb-damaged");
        try {
            BacktraceDatabase db = new BacktraceDatabase(context, settings(root, RetryBehavior.NoRetry));
            BacktraceClient client = captureClient(db);
            assertTrue(client.addBreadcrumb("at capture"));
            BacktraceData captured = enqueue(client, "damaged");
            Path owned = snapshot(captured);
            Path live = Paths.get(db.getBreadcrumbs().getBreadcrumbLogPath());
            byte[] originalLive = Files.readAllBytes(live);
            Path caller = root.resolve("db/caller.txt");
            Files.write(caller, new byte[] {7});
            byte[] corrupted = Files.readAllBytes(owned);
            corrupted[corrupted.length - 1] ^= 1;
            Files.write(owned, corrupted);
            BacktraceDatabase db2 = new BacktraceDatabase(context, settings(root, RetryBehavior.NoRetry));
            db2.start();
            BacktraceDatabaseRecord restored = db2.get().iterator().next();
            BacktraceData retried = restored.getBacktraceData();
            assertEquals("unavailable", retried.attributes.get("breadcrumbs.snapshot"));
            assertFalse(retried.attributes.containsKey(CURSOR));
            assertFalse(retried.getReport().attributes.containsKey(CURSOR));
            assertTrue(retried.getAttachmentPaths().isEmpty());
            db2.delete(restored);
            assertFalse(Files.exists(owned));
            assertArrayEquals(originalLive, Files.readAllBytes(live));
            assertArrayEquals(new byte[] {7}, Files.readAllBytes(caller));
        } finally {
            cleanup(root);
        }
    }
}
