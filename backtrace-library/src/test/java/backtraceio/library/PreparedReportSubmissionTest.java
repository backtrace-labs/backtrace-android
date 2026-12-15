package backtraceio.library;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import android.content.Context;
import backtraceio.library.base.BacktraceBase;
import backtraceio.library.base.NativeLibraryLoader;
import backtraceio.library.events.OnServerResponseEventListener;
import backtraceio.library.interfaces.Database;
import backtraceio.library.interfaces.PreparedDatabase;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceResult;
import backtraceio.library.models.BacktraceStackFrame;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.models.json.BacktraceStaticAttributes;
import backtraceio.library.models.types.BacktraceResultStatus;
import backtraceio.library.services.BacktraceApi;
import backtraceio.library.services.BacktraceMetrics;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

public class PreparedReportSubmissionTest {
    private static final long CURSOR = 9007199254740993L;

    @Rule
    public final TemporaryFolder directory = new TemporaryFolder();

    private final PreparedDatabase database = mock(PreparedDatabase.class);
    private BacktraceBase client;
    private BacktraceApi transport;

    @Before
    public void createClient() {
        when(database.supportsPreparedReports()).thenReturn(true);
        createClient(database);
    }

    private void createClient(Database storage) {
        // Keep the public send pipeline real; replace Android process setup and the asynchronous transport.
        try (MockedStatic<NativeLibraryLoader> nativeLoader = mockStatic(NativeLibraryLoader.class);
                MockedStatic<BacktraceStaticAttributes> device = mockStatic(BacktraceStaticAttributes.class);
                MockedConstruction<BacktraceMetrics> metrics = mockConstruction(BacktraceMetrics.class);
                MockedConstruction<BacktraceApi> api = mockConstruction(BacktraceApi.class)) {
            client = new BacktraceBase(
                    mock(Context.class),
                    mock(BacktraceCredentials.class),
                    storage,
                    Collections.emptyMap(),
                    Collections.singletonList("client.txt"));
            transport = api.constructed().get(0);
        }
    }

    // Supplies the application-owned report materialization hook without reading Android system services.
    private static final class ApplicationReport extends BacktraceReport {
        private final List<String> callerOnlyState = new ArrayList<>();

        ApplicationReport() {
            super(new IllegalStateException("original exception"));
            attachmentPaths.add("caller.txt");
        }

        @Override
        public BacktraceData toBacktraceData(Context context, Map<String, Object> attributes, boolean proguard) {
            return new BacktraceData(
                    uuid.toString(),
                    null,
                    timestamp,
                    "java",
                    "test",
                    new HashMap<>(),
                    "capture-thread",
                    new String[] {classifier},
                    this,
                    new HashMap<>(),
                    Collections.emptyMap(),
                    Collections.emptyMap());
        }
    }

    @Test
    public void detachedFilteredPayloadRetainsCaptureValuesInTransportCallbackAndStorage() throws IOException {
        ApplicationReport source = new ApplicationReport();
        String callerOnlyMarker = "local state outside the report schema";
        source.callerOnlyState.add(callerOnlyMarker);
        source.diagnosticStack =
                Collections.singletonList(new BacktraceStackFrame("example.Caller.verify", "Caller.java", 42));
        Map<String, Object> originalAttributes = new HashMap<>(source.attributes);
        AtomicReference<BacktraceData> listenerData = new AtomicReference<>();
        List<Long> annotation = new ArrayList<>(Arrays.asList(CURSOR, -CURSOR));
        client.setOnBeforeSendEventListener(data -> {
            data.attributes.put("session", "capture");
            data.annotations.put("samples", annotation);
            data.getReport().attributes.put("breadcrumbs.lastId", CURSOR);
            data.getReport().attributes.put("attempt", 3);
            data.getReport().attachmentPaths.add("filtered.txt");
            listenerData.set(data);
            return data;
        });

        AtomicReference<BacktraceResult> result = new AtomicReference<>();
        client.send(source, result::set);
        ArgumentCaptor<BacktraceData> queued = ArgumentCaptor.forClass(BacktraceData.class);
        verify(database).addPrepared(queued.capture());
        ArgumentCaptor<BacktraceData> sent = ArgumentCaptor.forClass(BacktraceData.class);
        ArgumentCaptor<OnServerResponseEventListener> reply =
                ArgumentCaptor.forClass(OnServerResponseEventListener.class);
        verify(transport).send(sent.capture(), reply.capture());
        assertEquals(originalAttributes, source.attributes);
        assertEquals(Collections.singletonList("caller.txt"), source.attachmentPaths);

        listenerData.get().attributes.put("session", "later");
        listenerData.get().getReport().attributes.clear();
        listenerData.get().getReport().attachmentPaths.clear();
        listenerData.get().getReport().diagnosticStack.get(0).sourceCodeFileName = "Mutated.java";
        source.callerOnlyState.add("later subclass state");
        annotation.clear();

        for (BacktraceData snapshot : Arrays.asList(queued.getValue(), sent.getValue())) {
            assertEquals(source.uuid.toString(), snapshot.uuid);
            assertEquals("capture-thread", snapshot.mainThread);
            assertEquals("capture", snapshot.attributes.get("session"));
            assertEquals(Arrays.asList("caller.txt", "client.txt", "filtered.txt"), snapshot.getAttachmentPaths());
            assertEquals(Long.valueOf(CURSOR), snapshot.getReport().attributes.get("breadcrumbs.lastId"));
            assertEquals(Integer.valueOf(3), snapshot.getReport().attributes.get("attempt"));
            assertExactNumbers(snapshot);
        }
        reply.getValue()
                .onEvent(new BacktraceResult(sent.getValue().getReport(), "accepted", BacktraceResultStatus.Ok));
        assertEquals(
                Long.valueOf(CURSOR),
                result.get().getBacktraceReport().attributes.get("breadcrumbs.lastId"));

        BacktraceReport callbackReport = result.get().getBacktraceReport();
        assertSame(source.getException(), callbackReport.getException());
        assertEquals("Caller.java", callbackReport.diagnosticStack.get(0).sourceCodeFileName);

        BacktraceDatabaseRecord disk = new BacktraceDatabaseRecord(
                queued.getValue(), directory.getRoot().getPath());
        assertTrue(disk.save());
        String persisted =
                new String(Files.readAllBytes(new File(disk.getReportPath()).toPath()), StandardCharsets.UTF_8);
        assertFalse(persisted.contains(callerOnlyMarker));
        BacktraceData replay = BacktraceDatabaseRecord.readFromFile(new File(disk.getRecordPath()))
                .getBacktraceData();
        assertEquals("capture", replay.attributes.get("session"));
        assertEquals(CURSOR, ((Number) replay.getReport().attributes.get("breadcrumbs.lastId")).longValue());
        assertExactNumbers(replay);
    }

    private static void assertExactNumbers(BacktraceData data) {
        List<?> values = (List<?>) data.annotations.get("samples");
        assertEquals(2, values.size());
        assertEquals(CURSOR, ((Number) values.get(0)).longValue());
        assertEquals(-CURSOR, ((Number) values.get(1)).longValue());
    }

    @Test
    public void droppedReportCompletesOnceWithoutStorageOrTransport() {
        client.setOnBeforeSendEventListener(data -> null);
        OnServerResponseEventListener callback = mock(OnServerResponseEventListener.class);
        ApplicationReport source = new ApplicationReport();
        client.send(source, callback);
        ArgumentCaptor<BacktraceResult> result = ArgumentCaptor.forClass(BacktraceResult.class);
        verify(callback).onEvent(result.capture());
        assertEquals(source.uuid, result.getValue().getBacktraceReport().uuid);
        assertEquals("report_filtered", result.getValue().message);
        verify(database, never()).addPrepared(any());
        verify(transport, never()).send(any(), any());
        verifyNoMoreInteractions(callback);
    }

    @Test
    public void acknowledgedDeliveryRetiresTheRecordAndNotifiesTheCallerOnce() {
        BacktraceDatabaseRecord record = mock(BacktraceDatabaseRecord.class);
        when(database.addPrepared(any())).thenReturn(record);
        OnServerResponseEventListener callback = mock(OnServerResponseEventListener.class);
        client.send(new ApplicationReport(), callback);
        ArgumentCaptor<OnServerResponseEventListener> reply =
                ArgumentCaptor.forClass(OnServerResponseEventListener.class);
        verify(transport).send(any(), reply.capture());

        BacktraceResult success = new BacktraceResult();
        reply.getValue().onEvent(success);
        reply.getValue().onEvent(success);
        verify(database).delete(record);
        verify(callback).onEvent(success);
        verifyNoMoreInteractions(callback);
    }

    @Test
    public void nonFiniteAnnotationReportsPreparationFailureBeforeAdmission() {
        client.setOnBeforeSendEventListener(data -> {
            data.annotations.put("measurement", Double.NaN);
            return data;
        });
        AtomicReference<BacktraceResult> result = new AtomicReference<>();
        client.send(new ApplicationReport(), result::set);
        assertEquals("report_preparation_failed", result.get().message);
        assertEquals(BacktraceResultStatus.ServerError, result.get().status);
        verify(database, never()).addPrepared(any());
        verify(transport, never()).send(any(), any());
    }

    private static class ExistingDatabaseSubclass extends BacktraceDatabase {
        @Override
        public BacktraceDatabaseRecord add(BacktraceReport report, Map<String, Object> attributes, boolean proguard) {
            return super.add(report, attributes, proguard);
        }
    }

    @Test
    public void existingDatabaseSubclassUsesLegacyAddAndClosesBeforeDeleting() {
        ExistingDatabaseSubclass legacy = mock(ExistingDatabaseSubclass.class);
        when(legacy.supportsPreparedReports()).thenCallRealMethod();
        BacktraceDatabaseRecord record = mock(BacktraceDatabaseRecord.class);
        when(legacy.add(any(), any(), eq(false))).thenReturn(record);
        createClient(legacy);
        ApplicationReport report = new ApplicationReport();
        // The legacy report constructor gathers Android system attributes. Stub just this platform boundary.
        try (MockedConstruction<BacktraceData> reports = mockConstruction(BacktraceData.class)) {
            client.send(report, null);
            verify(legacy).add(same(report), same(client.attributes), eq(false));
            verify(legacy, never()).addPrepared(any());
            ArgumentCaptor<OnServerResponseEventListener> reply =
                    ArgumentCaptor.forClass(OnServerResponseEventListener.class);
            verify(transport).send(same(reports.constructed().get(0)), reply.capture());
            BacktraceResult success = new BacktraceResult();
            reply.getValue().onEvent(success);
            reply.getValue().onEvent(success);
        }
        InOrder order = inOrder(record, legacy);
        order.verify(record).close();
        order.verify(legacy).delete(record);
        verify(record).close();
        verify(legacy).delete(record);
    }

    @Test
    public void failedDeliveryUnlocksRecordAndIgnoresDuplicateSuccess() {
        BacktraceDatabaseRecord record = mock(BacktraceDatabaseRecord.class);
        when(database.addPrepared(any())).thenReturn(record);
        OnServerResponseEventListener callback = mock(OnServerResponseEventListener.class);
        client.send(new ApplicationReport(), callback);
        ArgumentCaptor<OnServerResponseEventListener> reply =
                ArgumentCaptor.forClass(OnServerResponseEventListener.class);
        verify(transport).send(any(), reply.capture());

        BacktraceResult failed = new BacktraceResult(null, "offline", BacktraceResultStatus.ServerError);
        reply.getValue().onEvent(failed);
        reply.getValue().onEvent(new BacktraceResult());
        verify(record).close();
        verify(database, never()).delete(any());
        verify(callback).onEvent(failed);
        verifyNoMoreInteractions(callback);
    }
}
