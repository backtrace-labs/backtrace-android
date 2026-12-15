package backtraceio.library.database;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import backtraceio.library.BacktraceClient;
import backtraceio.library.BacktraceCredentials;
import backtraceio.library.BacktraceDatabase;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceResult;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class BacktraceDatabaseTest {
    @Rule
    public TemporaryFolder files = new TemporaryFolder(
            InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());

    private Context context;
    private String dbPath;
    private BacktraceDatabase database;
    private BacktraceClient client;
    private BacktraceCredentials credentials;
    private final String testMessage = "Example test string";

    @Before
    public void setUp() {
        this.context = InstrumentationRegistry.getInstrumentation().getContext();
        this.dbPath = files.getRoot().getAbsolutePath();
        this.database = new BacktraceDatabase(this.context, dbPath);
        this.credentials = new BacktraceCredentials("https://test.sp.backtrace.io", "1231231231231");
        this.client = new BacktraceClient(this.context, this.credentials);
        this.database.start();
        this.database.clear();
    }

    @After
    public void after() {
        this.database.clear();
        this.database.disableNativeIntegration();
    }

    @Test
    public void shouldNotCrashWhenNativeIntegrationIsNotEnabled() {
        assertEquals(false, this.database.addNativeAttribute("key", "value"));
    }

    @Test
    public void shouldAddAnAttributeToNativeIntegration() {
        this.database.setupNativeIntegration(this.client, this.credentials);
        assertEquals(true, this.database.addNativeAttribute("key", "value"));
    }

    @Test
    public void shouldNotAddAnAttributeToNativeIntegrationWithComplexAttributeValue() {
        this.database.setupNativeIntegration(this.client, this.credentials);
        assertEquals(false, this.database.addNativeAttribute("key", new HashMap<>()));
    }

    @Test
    public void shouldPreventAddingAnAttributeWithNullableKey() {
        this.database.setupNativeIntegration(this.client, this.credentials);
        assertEquals(false, this.database.addNativeAttribute(null, "value"));
    }

    @Test
    public void shouldPreventAddingAnAttributeWithNullableValue() {
        this.database.setupNativeIntegration(this.client, this.credentials);
        assertEquals(false, this.database.addNativeAttribute("key", null));
    }

    @Test
    public void isDatabaseEmpty() {
        assertEquals(0, database.getDatabaseSize());
        assertEquals(0, database.count());
    }

    @Test
    public void addSingleRecord() {
        assertEquals(0, database.getDatabaseSize());
        assertEquals(0, database.count());

        // GIVEN
        final BacktraceReport report = new BacktraceReport(testMessage);

        // WHEN
        database.add(report, null);

        // THEN
        assertEquals(report, database.get().iterator().next().getBacktraceData().getReport());
        assertEquals(
                testMessage, database.get().iterator().next().getBacktraceData().getReport().message);
        assertEquals(1, database.count());
    }

    @Test
    public void addWithAttributes() {
        // GIVEN
        final String key = "Example key";
        final String value = "Example value";
        final BacktraceReport report = new BacktraceReport(testMessage);
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(key, value);

        // WHEN
        final BacktraceDatabaseRecord record = database.add(report, attributes);
        final BacktraceData dataFromDatabase = record.getBacktraceData();

        // THEN
        assertEquals(value, dataFromDatabase.getAttributes().get(key));
    }

    @Test
    public void deleteSingleRecord() {
        final BacktraceReport report = new BacktraceReport(testMessage);
        final BacktraceReport report2 = new BacktraceReport(new Exception("Example exception"));

        final BacktraceDatabaseRecord record = database.add(report, null);
        final BacktraceDatabaseRecord record2 = database.add(report2, null);
        assertEquals(2, database.count());

        database.delete(record);
        assertEquals(1, database.count());

        final BacktraceDatabaseRecord recordFromDatabase =
                database.get().iterator().next();
        assertEquals(record2, recordFromDatabase);
        assertEquals(report2, recordFromDatabase.getBacktraceData().getReport());
        assertEquals(
                report2.exception.getMessage(),
                recordFromDatabase.getBacktraceData().getReport().exception.getMessage());
    }

    @Test
    public void clearDatabase() {
        assertEquals(0, database.getDatabaseSize());
        assertEquals(0, database.count());

        assertNotNull(database.add(new BacktraceReport("first"), null));
        assertNotNull(database.add(new BacktraceReport("second"), null));
        assertEquals(2, database.count());

        database.clear();
        File[] files = new File(this.dbPath).listFiles(new FileFilter() {
            @Override
            public boolean accept(File pathname) {
                return pathname.isFile();
            }
        });
        assertEquals(0, files.length);
        assertEquals(0, database.getDatabaseSize());
        assertEquals(0, database.count());
    }

    @Test
    public void flushDatabase() throws InterruptedException {

        // GIVEN
        final CountDownLatch retired = new CountDownLatch(3);
        database = new BacktraceDatabase(context, dbPath) {
            @Override
            public void delete(BacktraceDatabaseRecord record) {
                super.delete(record);
                retired.countDown();
            }
        };
        BacktraceCredentials credentials = new BacktraceCredentials("http://127.0.0.1:1/json");
        BacktraceClient backtraceClient = new BacktraceClient(context, credentials, this.database);

        BacktraceReport report = new BacktraceReport(testMessage);
        BacktraceReport report2 = new BacktraceReport(testMessage);
        BacktraceReport report3 = new BacktraceReport(testMessage);

        BacktraceDatabaseRecord record = database.add(report, null);
        BacktraceDatabaseRecord record2 = database.add(report2, null);
        BacktraceDatabaseRecord record3 = database.add(report3, null);

        final AtomicInteger requests = new AtomicInteger();
        backtraceClient.setOnRequestHandler(data -> {
            requests.incrementAndGet();
            return new BacktraceResult();
        });

        record.close();
        record2.close();
        record3.close();

        // WHEN
        database.flush();

        // THEN
        assertTrue("Timed out waiting for flushed records to retire", retired.await(10, TimeUnit.SECONDS));
        assertEquals(3, requests.get());
        assertEquals(0, database.count());
    }

    @Test
    public void recordLimit() {
        // GIVEN
        BacktraceDatabaseSettings settings = new BacktraceDatabaseSettings(dbPath);
        settings.setMaxRecordCount(1);
        this.database = new BacktraceDatabase(this.context, settings);
        this.database.start();
        this.database.clear();

        BacktraceReport report = new BacktraceReport("first");
        BacktraceReport report2 = new BacktraceReport("second");

        // WHEN
        BacktraceDatabaseRecord record = database.add(report, null);
        record.close();

        BacktraceDatabaseRecord record2 = database.add(report2, null);
        record2.close();

        // THEN
        assertEquals(1, database.count());
        assertEquals(
                report2.message,
                database.get().iterator().next().getBacktraceData().getReport().message);
    }

    @Test
    public void addEmptyFileAndStartDatabase() throws IOException {
        // GIVEN
        File file =
                new File(new File(this.dbPath, String.format("%s-record.json", UUID.randomUUID())).getAbsolutePath());
        file.createNewFile();

        // WHEN
        BacktraceDatabase database = new BacktraceDatabase(this.context, this.dbPath);
        database.start();

        // THEN
        assertEquals(database.count(), 0);
    }
}
