package backtraceio.library.database;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import backtraceio.gson.JsonObject;
import backtraceio.gson.JsonParser;
import backtraceio.library.BacktraceClient;
import backtraceio.library.BacktraceCredentials;
import backtraceio.library.BacktraceDatabase;
import backtraceio.library.common.BacktraceSerializeHelper;
import backtraceio.library.enums.database.RetryBehavior;
import backtraceio.library.interfaces.Database;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceResult;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.models.types.BacktraceResultStatus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 26)
public class PreparedReportStorageTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final BacktraceCredentials credentials = new BacktraceCredentials("http://127.0.0.1:1/json");

    private BacktraceDatabase database(Path root) {
        BacktraceDatabaseSettings settings =
                new BacktraceDatabaseSettings(root.resolve("db").toString());
        settings.setRetryBehavior(RetryBehavior.NoRetry);
        return new BacktraceDatabase(context, settings);
    }

    private static <T> T await(BlockingQueue<T> queue) throws InterruptedException {
        T value = queue.poll(10, TimeUnit.SECONDS);
        assertNotNull("SDK did not call the local handler within ten seconds", value);
        return value;
    }

    private static void cleanup(Path root) throws Exception {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(file);
            }
        }
    }

    /**
     * The default invocation closes and reopens the built-in store. To exercise process death,
     * invoke this method twice with the same preparedRun UUID and preparedPhase=capture/replay,
     * stopping the test package between invocations.
     */
    @Test
    public void replayUsesTheFilteredCaptureAfterReopeningStorage() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String phase = args.getString("preparedPhase", "both");
        assertTrue("Unknown preparedPhase", phase.equals("both") || phase.equals("capture") || phase.equals("replay"));
        String run = phase.equals("both")
                ? UUID.randomUUID().toString()
                : UUID.fromString(args.getString("preparedRun")).toString();
        Path root = context.getNoBackupFilesDir().toPath().resolve("prepared-test-" + run);
        boolean retainForReplay = false;
        if (!phase.equals("replay")) Files.createDirectory(root);
        try {
            if (!phase.equals("replay")) capture(root);
            if (!phase.equals("capture")) replay(root, phase.equals("replay"));
            retainForReplay = phase.equals("capture");
        } finally {
            if (!retainForReplay) cleanup(root);
        }
    }

    private void capture(Path root) throws Exception {
        BacktraceDatabase db = database(root);
        BacktraceClient client = new BacktraceClient(context, credentials, db);
        client.addAttribute("session", "original");
        BacktraceReport caller = new BacktraceReport("from caller");
        AtomicReference<BacktraceData> listenerData = new AtomicReference<>();
        Map<String, Object> numbers = new HashMap<>();
        numbers.put("large", 9007199254740993L);
        numbers.put("fraction", 0.75);
        numbers.put("boolean", true);
        client.setOnBeforeSendEventListener(data -> {
            data.getReport().message = "filtered";
            data.getReport().attributes.put("nested", numbers);
            data.annotations.put("nested", numbers);
            data.attributes.put("filter", "accepted");
            listenerData.set(data);
            return data;
        });
        BlockingQueue<BacktraceData> sent = new ArrayBlockingQueue<>(1);
        client.setOnRequestHandler(data -> {
            sent.add(data);
            return new BacktraceResult(data.getReport(), "keep for retry", BacktraceResultStatus.ServerError);
        });
        BlockingQueue<BacktraceResult> callbacks = new ArrayBlockingQueue<>(1);
        client.send(caller, callbacks::add);
        numbers.put("large", 3);
        caller.message = "caller changed";
        listenerData.get().attributes.put("filter", "listener changed");

        assertEquals(BacktraceResultStatus.ServerError, await(callbacks).status);
        BacktraceData original = await(sent);
        assertEquals(caller.uuid.toString(), original.uuid);
        assertEquals("original", original.attributes.get("session"));
        assertEquals("accepted", original.attributes.get("filter"));
        assertEquals("filtered", original.getReport().message);
        assertEquals(original.uuid, db.get().iterator().next().getBacktraceData().uuid);
        String diagnostic = BacktraceSerializeHelper.toJson(original);
        String report = BacktraceSerializeHelper.toJson(original.getReport());
        checkNumbers(JsonParser.parseString(diagnostic)
                .getAsJsonObject()
                .getAsJsonObject("annotations")
                .getAsJsonObject("nested"));
        checkNumbers(JsonParser.parseString(report)
                .getAsJsonObject()
                .getAsJsonObject("attributes")
                .getAsJsonObject("nested"));
        Files.write(root.resolve("diagnostic.json"), diagnostic.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("report.json"), report.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("pid"), Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8));
    }

    private static void checkNumbers(JsonObject nested) {
        assertTrue(nested.get("large").getAsJsonPrimitive().isNumber());
        assertEquals("9007199254740993", nested.get("large").getAsString());
        assertEquals("0.75", nested.get("fraction").getAsString());
        assertTrue(nested.get("boolean").getAsJsonPrimitive().isBoolean());
        assertTrue(nested.get("boolean").getAsBoolean());
    }

    private void replay(Path root, boolean requireNewProcess) throws Exception {
        if (requireNewProcess) {
            assertNotEquals(
                    Integer.toString(Process.myPid()),
                    new String(Files.readAllBytes(root.resolve("pid")), StandardCharsets.UTF_8));
        }
        BacktraceDatabaseSettings settings =
                new BacktraceDatabaseSettings(root.resolve("db").toString());
        settings.setRetryBehavior(requireNewProcess ? RetryBehavior.ByInterval : RetryBehavior.NoRetry);
        settings.setRetryInterval(3);
        CountDownLatch retired = new CountDownLatch(1);
        BacktraceDatabase db = new BacktraceDatabase(context, settings) {
            @Override
            public void delete(BacktraceDatabaseRecord record) {
                super.delete(record);
                retired.countDown();
            }
        };
        BacktraceClient client = new BacktraceClient(context, credentials, db);
        client.addAttribute("session", "later");
        AtomicInteger filters = new AtomicInteger();
        client.setOnBeforeSendEventListener(data -> {
            filters.incrementAndGet();
            return null;
        });
        BlockingQueue<BacktraceData> sent = new ArrayBlockingQueue<>(1);
        client.setOnRequestHandler(data -> {
            sent.add(data);
            return new BacktraceResult(data.getReport(), "accepted", BacktraceResultStatus.Ok);
        });
        assertTrue(db.get().iterator().hasNext());
        // A fresh process exercises the SDK's ordinary retry timer. The single-process
        // suite uses explicit replay so it does not leave a repeating timer behind.
        if (!requireNewProcess) db.flush();
        BacktraceData replayed = await(sent);
        assertTrue("SDK did not retire the accepted record", retired.await(10, TimeUnit.SECONDS));
        assertEquals(0, filters.get());
        String diagnostic = BacktraceSerializeHelper.toJson(replayed);
        String report = BacktraceSerializeHelper.toJson(replayed.getReport());
        assertArrayEquals(
                Files.readAllBytes(root.resolve("diagnostic.json")), diagnostic.getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(Files.readAllBytes(root.resolve("report.json")), report.getBytes(StandardCharsets.UTF_8));
        assertFalse(db.get().iterator().hasNext());
    }

    @Test
    public void droppedReportCreatesNoTransportOrStorageRecord() throws Exception {
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "prepared-drop");
        try {
            BacktraceDatabase db = database(root);
            BacktraceClient client = new BacktraceClient(context, credentials, db);
            client.setOnBeforeSendEventListener(data -> null);
            AtomicInteger requests = new AtomicInteger();
            client.setOnRequestHandler(data -> {
                requests.incrementAndGet();
                return new BacktraceResult();
            });
            BlockingQueue<BacktraceResult> callback = new ArrayBlockingQueue<>(1);
            client.send(new BacktraceReport("dropped report"), callback::add);
            assertEquals("report_filtered", await(callback).message);
            assertFalse(db.get().iterator().hasNext());
            client.setOnBeforeSendEventListener(data -> data);
            client.send(new BacktraceReport("queue barrier"), callback::add);
            assertEquals(BacktraceResultStatus.Ok, await(callback).status);
            assertEquals(1, requests.get());
            BacktraceDatabase reopened = database(root);
            reopened.start();
            assertFalse(reopened.get().iterator().hasNext());
        } finally {
            cleanup(root);
        }
    }

    @Test
    public void customDatabaseUsesItsExistingAddMethod() throws Exception {
        Database legacy = mock(Database.class);
        BacktraceClient client = new BacktraceClient(context, credentials, legacy);
        BacktraceReport report = new BacktraceReport("legacy");
        client.setOnRequestHandler(data -> new BacktraceResult(data.getReport(), "accepted", BacktraceResultStatus.Ok));
        BlockingQueue<BacktraceResult> callback = new ArrayBlockingQueue<>(1);
        client.send(report, callback::add);
        assertEquals(BacktraceResultStatus.Ok, await(callback).status);
        verify(legacy).add(same(report), anyMap(), eq(false));
    }
}
