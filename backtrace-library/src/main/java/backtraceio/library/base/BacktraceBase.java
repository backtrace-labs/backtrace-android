package backtraceio.library.base;

import android.content.Context;
import androidx.annotation.NonNull;
import backtraceio.library.BacktraceCredentials;
import backtraceio.library.BacktraceDatabase;
import backtraceio.library.breadcrumbs.BacktraceBreadcrumbs;
import backtraceio.library.breadcrumbs.BreadcrumbSnapshot;
import backtraceio.library.common.CollectionUtils;
import backtraceio.library.enums.BacktraceBreadcrumbLevel;
import backtraceio.library.enums.BacktraceBreadcrumbType;
import backtraceio.library.enums.UnwindingMode;
import backtraceio.library.events.OnBeforeSendEventListener;
import backtraceio.library.events.OnServerErrorEventListener;
import backtraceio.library.events.OnServerResponseEventListener;
import backtraceio.library.events.RequestHandler;
import backtraceio.library.interfaces.Api;
import backtraceio.library.interfaces.Breadcrumbs;
import backtraceio.library.interfaces.Client;
import backtraceio.library.interfaces.Database;
import backtraceio.library.interfaces.Metrics;
import backtraceio.library.interfaces.PreparedDatabase;
import backtraceio.library.logger.BacktraceLogger;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceResult;
import backtraceio.library.models.database.BacktraceDatabaseRecord;
import backtraceio.library.models.database.BacktraceDatabaseSettings;
import backtraceio.library.models.json.BacktraceReport;
import backtraceio.library.models.json.BacktraceStaticAttributes;
import backtraceio.library.models.json.PreparedReportSnapshot;
import backtraceio.library.models.types.BacktraceResultStatus;
import backtraceio.library.services.BacktraceApi;
import backtraceio.library.services.BacktraceMetrics;
import backtraceio.library.services.ReportExceptionTransformer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Base Backtrace Android client
 */
public class BacktraceBase implements Client {

    private static final String LOG_TAG = BacktraceBase.class.getSimpleName();
    /**
     * Backtrace client version
     */
    public static String version = backtraceio.library.BuildConfig.VERSION_NAME;

    static {
        NativeLibraryLoader.load();
    }

    /**
     * Backtrace database instance
     */
    public final Database database;
    /**
     * Get custom client attributes. Every argument stored in dictionary will be
     * send to Backtrace API
     */
    public final Map<String, Object> attributes;

    /**
     * File attachments to attach to crashes and reports.
     */
    public final List<String> attachments;

    private final BacktraceCredentials credentials;
    private final ReportExceptionTransformer reportExceptionTransformer = new ReportExceptionTransformer();
    /**
     * Backtrace metrics instance
     */
    public Metrics metrics = null;
    /**
     * Application context
     */
    protected Context context;

    /**
     * Instance of BacktraceApi that allows to send data to Backtrace API
     */
    private Api backtraceApi;
    /**
     * Event which will be executed before sending data to Backtrace API
     */
    private OnBeforeSendEventListener beforeSendEventListener = null;
    /**
     * Is Proguard symbolication enabled? We have to inform the Backtrace API
     */
    private boolean isProguardEnabled = false;

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     */
    public BacktraceBase(Context context, BacktraceCredentials credentials) {
        this(context, credentials, (Database) null);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param attachments File attachment paths to consider for reports
     */
    public BacktraceBase(Context context, BacktraceCredentials credentials, List<String> attachments) {
        this(context, credentials, (Database) null, attachments);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param attributes  additional information about current application
     */
    public BacktraceBase(Context context, BacktraceCredentials credentials, Map<String, Object> attributes) {
        this(context, credentials, (Database) null, attributes);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param attributes  additional information about current application
     * @param attachments File attachment paths to consider for reports
     */
    public BacktraceBase(
            Context context,
            BacktraceCredentials credentials,
            Map<String, Object> attributes,
            List<String> attachments) {
        this(context, credentials, (Database) null, attributes, attachments);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context          context of current state of the application
     * @param credentials      Backtrace credentials to access Backtrace API
     * @param databaseSettings Backtrace database settings
     */
    public BacktraceBase(
            Context context, BacktraceCredentials credentials, BacktraceDatabaseSettings databaseSettings) {
        this(context, credentials, new BacktraceDatabase(context, databaseSettings));
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context          context of current state of the application
     * @param credentials      Backtrace credentials to access Backtrace API
     * @param databaseSettings Backtrace database settings
     * @param attachments      File attachment paths to consider for reports
     */
    public BacktraceBase(
            Context context,
            BacktraceCredentials credentials,
            BacktraceDatabaseSettings databaseSettings,
            List<String> attachments) {
        this(context, credentials, new BacktraceDatabase(context, databaseSettings), attachments);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context          context of current state of the application
     * @param credentials      Backtrace credentials to access Backtrace API
     * @param databaseSettings Backtrace database settings
     * @param attributes       additional information about current application
     */
    public BacktraceBase(
            Context context,
            BacktraceCredentials credentials,
            BacktraceDatabaseSettings databaseSettings,
            Map<String, Object> attributes) {
        this(context, credentials, new BacktraceDatabase(context, databaseSettings), attributes);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context          context of current state of the application
     * @param credentials      Backtrace credentials to access Backtrace API
     * @param databaseSettings Backtrace database settings
     * @param attributes       additional information about current application
     * @param attachments      File attachment paths to consider for reports
     */
    public BacktraceBase(
            Context context,
            BacktraceCredentials credentials,
            BacktraceDatabaseSettings databaseSettings,
            Map<String, Object> attributes,
            List<String> attachments) {
        this(context, credentials, new BacktraceDatabase(context, databaseSettings), attributes, attachments);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param database    Backtrace database
     */
    public BacktraceBase(Context context, BacktraceCredentials credentials, Database database) {
        this(context, credentials, database, (Map<String, Object>) null);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param database    Backtrace database
     * @param attachments File attachment paths to consider for reports
     */
    public BacktraceBase(
            Context context, BacktraceCredentials credentials, Database database, List<String> attachments) {
        this(context, credentials, database, null, attachments);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param database    Backtrace database
     * @param attributes  additional information about current application
     */
    public BacktraceBase(
            Context context, BacktraceCredentials credentials, Database database, Map<String, Object> attributes) {
        this(context, credentials, database, attributes, null);
    }

    /**
     * Initialize new client instance with BacktraceCredentials
     *
     * @param context     context of current state of the application
     * @param credentials Backtrace credentials to access Backtrace API
     * @param database    Backtrace database
     * @param attributes  additional information about current application
     * @param attachments File attachment paths to consider for reports
     */
    public BacktraceBase(
            Context context,
            BacktraceCredentials credentials,
            Database database,
            Map<String, Object> attributes,
            List<String> attachments) {
        this.context = context;
        this.credentials = credentials;
        this.attributes = CollectionUtils.copyMap(attributes);
        BacktraceStaticAttributes.init(this.context);
        this.attachments = initializeAttachments(attachments);
        this.database = database != null ? database : new BacktraceDatabase();
        this.setBacktraceApi(new BacktraceApi(this.context, credentials));
        this.database.start();
        this.metrics = new BacktraceMetrics(context, this.attributes, backtraceApi, credentials);
    }

    public native void crash();

    @NonNull
    private static List<String> initializeAttachments(List<String> attachments) {
        if (attachments == null) {
            return new ArrayList<>();
        }
        return CollectionUtils.copyList(attachments);
    }

    private void setBacktraceApi(Api backtraceApi) {
        this.backtraceApi = backtraceApi;
        if (this.database != null) {
            this.database.setApi(this.backtraceApi);
        }
    }

    /**
     * Synchronously installs the native crash handler (Backtrace database integration is required to enable this feature).
     *
     * <p>Configure initial native attributes, attachments, and breadcrumbs before calling this method.
     * Native crashes that occur before this method completes cannot be captured.
     *
     * <p>Call this method from exactly one application-controlled thread.
     * It may be invoked on a background thread, but doing so delays native crash coverage until initialization completes.
     * Do not call it concurrently with
     * {@link #disableNativeIntegration()}.
     *
     * <p>The handler library is located using the path already selected by Android's native linker;
     * Backtrace does not open or parse the host APK while resolving the crash-handler library.
     * Native integration is optional: a path-resolution or bridge failure disables it and returns
     * control normally, leaving managed crash reporting operational.
     *
     * <p>See <a href="https://docs.saucelabs.com/error-reporting/platform-integrations/android/native-crash-integration/">
     * Native Crash Integration for Android</a> for resolution precedence, failure semantics,
     * threading, lifecycle, and compatibility details.
     */
    public void enableNativeIntegration() {
        tryEnableNativeIntegration();
    }

    /**
     * Same as {@link #enableNativeIntegration()}, but reports whether the native crash handler was
     * actually installed, since the void API returns normally on a contained setup failure.
     *
     * @return {@code true} when native integration is enabled
     */
    public boolean tryEnableNativeIntegration() {
        return Boolean.TRUE.equals(this.database.setupNativeIntegration(this, this.credentials));
    }

    /**
     * Same as {@link #enableNativeIntegration(boolean)}, but reports whether the native crash
     * handler was actually installed.
     *
     * @param enableClientSideUnwinding Enable client side unwinding
     * @return {@code true} when native integration is enabled
     */
    public boolean tryEnableNativeIntegration(boolean enableClientSideUnwinding) {
        return Boolean.TRUE.equals(
                this.database.setupNativeIntegration(this, this.credentials, enableClientSideUnwinding));
    }

    /**
     * Same as {@link #enableNativeIntegration(boolean, UnwindingMode)}, but reports whether the
     * native crash handler was actually installed.
     *
     * @param enableClientSideUnwinding Enable client side unwinding
     * @param unwindingMode             Unwinding mode to use for client side unwinding
     * @return {@code true} when native integration is enabled
     */
    public boolean tryEnableNativeIntegration(boolean enableClientSideUnwinding, UnwindingMode unwindingMode) {
        return Boolean.TRUE.equals(
                this.database.setupNativeIntegration(this, this.credentials, enableClientSideUnwinding, unwindingMode));
    }

    /**
     * Synchronously installs the native crash handler (Backtrace database integration is required to enable this feature).
     *
     * <p>See {@link #enableNativeIntegration()} for threading and coverage requirements.
     *
     * @param enableClientSideUnwinding Enable client side unwinding
     */
    public void enableNativeIntegration(boolean enableClientSideUnwinding) {
        this.database.setupNativeIntegration(this, this.credentials, enableClientSideUnwinding);
    }

    /**
     * Synchronously installs the native crash handler (Backtrace database integration is required to enable this feature).
     *
     * <p>See {@link #enableNativeIntegration()} for threading and coverage requirements.
     *
     * @param enableClientSideUnwinding Enable client side unwinding
     * @param unwindingMode             Unwinding mode to use for client side
     *                                  unwinding
     */
    public void enableNativeIntegration(boolean enableClientSideUnwinding, UnwindingMode unwindingMode) {
        this.database.setupNativeIntegration(this, this.credentials, enableClientSideUnwinding, unwindingMode);
    }

    public void disableNativeIntegration() {
        this.database.disableNativeIntegration();
    }

    /**
     * Inform Backtrace API that we are using Proguard symbolication
     */
    public void enableProguard() {
        this.isProguardEnabled = true;
    }

    /**
     * Add a file attachment path to be included with crash reports and submissions.
     *
     * @param attachmentPath the file path to attach to reports
     */
    public void addAttachment(String attachmentPath) {
        this.attachments.add(attachmentPath);

        if (database != null) {
            database.addNativeAttachment(attachmentPath);
        }
    }

    /**
     * Get the set of file attachment paths that will be included with crash reports
     * and submissions.
     *
     * @return a set of file attachment paths
     */
    public List<String> getAttachments() {
        return this.attachments;
    }

    /**
     * Get custom attributes
     *
     * @return map with custom attributes
     */
    public Map<String, Object> getAttributes() {
        return attributes;
    }

    /**
     * Adds a new attribute to Backtrace Client. If the native integration is
     * enabled, adds the attribute
     * to the native report attributes if:
     * - the value exists (is not a null)
     * - is not an object (the attribute value is primitive type like String, or
     * Int)
     *
     * Note: native crash reports omit attributes with an empty-string value
     * (managed reports are unaffected).
     *
     * @param key   attribute name
     * @param value attribute value.
     */
    public void addAttribute(String key, Object value) {
        attributes.put(key, value);
        if (database == null) {
            return;
        }

        database.addNativeAttribute(key, value);
    }

    /**
     * Adds new attributes to Backtrace Client. If the native integration is
     * enabled, adds attributes
     * to the native report attributes if:
     * - the value exists (is not a null)
     * - is not an object (the attribute value is primitive type like String, or
     * Int)
     *
     * @param attributes Map of attributes
     */
    public void addAttribute(Map<String, Object> attributes) {
        if (attributes == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            addAttribute(entry.getKey(), entry.getValue());
        }
    }

    /**
     * Set event executed before sending data to Backtrace API
     *
     * @param eventListener object with method which will be executed
     */
    public void setOnBeforeSendEventListener(OnBeforeSendEventListener eventListener) {
        this.beforeSendEventListener = eventListener;
    }

    /**
     * Set an event executed when received bad request, unauthorize request or other
     * information from server
     *
     * @param eventListener object with method which will be executed
     */
    public void setOnServerErrorEventListener(OnServerErrorEventListener eventListener) {
        this.backtraceApi.setOnServerError(eventListener);
    }

    /**
     * Custom request handler for sending Backtrace reports to server
     *
     * @param requestHandler object with method which will be executed
     */
    public void setOnRequestHandler(RequestHandler requestHandler) {
        this.backtraceApi.setRequestHandler(requestHandler);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context context of current state of the application
     * @return true if we successfully enabled breadcrumbs
     */
    public boolean enableBreadcrumbs(Context context) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                   context of current state of the application
     * @param maxBreadcrumbLogSizeBytes breadcrumb log size limit in bytes, should
     *                                  be a power of 2
     * @return true if we successfully enabled breadcrumbs
     * @note {@code breadcrumbTypesToEnable} only affects automatic breadcrumb receivers.
     *       User created breadcrumbs will always be enabled
     */
    public boolean enableBreadcrumbs(Context context, int maxBreadcrumbLogSizeBytes) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, maxBreadcrumbLogSizeBytes);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                 context of current state of the application
     * @param breadcrumbTypesToEnable a set containing which breadcrumb types to
     *                                enable
     * @return true if we successfully enabled breadcrumbs
     * @note {@code breadcrumbTypesToEnable} only affects automatic breadcrumb receivers.
     *       User created breadcrumbs will always be enabled
     */
    public boolean enableBreadcrumbs(Context context, EnumSet<BacktraceBreadcrumbType> breadcrumbTypesToEnable) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, breadcrumbTypesToEnable);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                   context of current state of the application
     * @param breadcrumbTypesToEnable   a set containing which breadcrumb types to
     *                                  enable
     * @param maxBreadcrumbLogSizeBytes breadcrumb log size limit in bytes, should
     *                                  be a power of 2
     * @return true if we successfully enabled breadcrumbs
     * @note {@code breadcrumbTypesToEnable} only affects automatic breadcrumb receivers.
     *       User created breadcrumbs will always be enabled
     */
    public boolean enableBreadcrumbs(
            Context context, EnumSet<BacktraceBreadcrumbType> breadcrumbTypesToEnable, int maxBreadcrumbLogSizeBytes) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, breadcrumbTypesToEnable, maxBreadcrumbLogSizeBytes);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context            context of current state of the application
     * @param minBreadcrumbLevel the minimum severity level a breadcrumb must
     *                           have to be recorded. Breadcrumbs with a level
     *                           below this threshold will be dropped.
     * @return true if we successfully enabled breadcrumbs
     */
    public boolean enableBreadcrumbs(Context context, BacktraceBreadcrumbLevel minBreadcrumbLevel) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, minBreadcrumbLevel);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                 context of current state of the application
     * @param breadcrumbTypesToEnable a set containing which breadcrumb types to
     *                                enable
     * @param minBreadcrumbLevel      the minimum severity level a breadcrumb
     *                                must have to be recorded. Breadcrumbs with
     *                                a level below this threshold will be
     *                                dropped.
     * @return true if we successfully enabled breadcrumbs
     * @note {@code breadcrumbTypesToEnable} only affects automatic breadcrumb receivers.
     *       User created breadcrumbs will always be enabled (subject to the minBreadcrumbLevel
     *       threshold)
     */
    public boolean enableBreadcrumbs(
            Context context,
            EnumSet<BacktraceBreadcrumbType> breadcrumbTypesToEnable,
            BacktraceBreadcrumbLevel minBreadcrumbLevel) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, breadcrumbTypesToEnable, minBreadcrumbLevel);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                   context of current state of the application
     * @param maxBreadcrumbLogSizeBytes breadcrumb log size limit in bytes, should
     *                                  be a power of 2
     * @param minBreadcrumbLevel        the minimum severity level a breadcrumb
     *                                  must have to be recorded. Breadcrumbs
     *                                  with a level below this threshold will be
     *                                  dropped.
     * @return true if we successfully enabled breadcrumbs
     */
    public boolean enableBreadcrumbs(
            Context context, int maxBreadcrumbLogSizeBytes, BacktraceBreadcrumbLevel minBreadcrumbLevel) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().enableBreadcrumbs(context, maxBreadcrumbLogSizeBytes, minBreadcrumbLevel);
    }

    /**
     * Enable logging of breadcrumbs and submission with crash reports
     *
     * @param context                   context of current state of the application
     * @param breadcrumbTypesToEnable   a set containing which breadcrumb types to
     *                                  enable
     * @param maxBreadcrumbLogSizeBytes breadcrumb log size limit in bytes, should
     *                                  be a power of 2
     * @param minBreadcrumbLevel        the minimum severity level a breadcrumb
     *                                  must have to be recorded. Breadcrumbs
     *                                  with a level below this threshold will be
     *                                  dropped.
     * @return true if we successfully enabled breadcrumbs
     * @note {@code breadcrumbTypesToEnable} only affects automatic breadcrumb receivers.
     *       User created breadcrumbs will always be enabled (subject to the {@code minBreadcrumbLevel}
     *       threshold)
     */
    public boolean enableBreadcrumbs(
            Context context,
            EnumSet<BacktraceBreadcrumbType> breadcrumbTypesToEnable,
            int maxBreadcrumbLogSizeBytes,
            BacktraceBreadcrumbLevel minBreadcrumbLevel) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs()
                .enableBreadcrumbs(context, breadcrumbTypesToEnable, maxBreadcrumbLogSizeBytes, minBreadcrumbLevel);
    }

    /**
     * Gets the current minimum breadcrumb level threshold. Breadcrumbs with a
     * level below this value are dropped when the breadcrumb is added.
     *
     * @return the current minimum breadcrumb level, or null if breadcrumbs are
     *         not available
     */
    public BacktraceBreadcrumbLevel getMinBreadcrumbLevel() {
        if (!isBreadcrumbsAvailable()) {
            return null;
        }
        return database.getBreadcrumbs().getMinBreadcrumbLevel();
    }

    /**
     * Clear breadcrumb logs
     */
    public boolean clearBreadcrumbs() {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().clearBreadcrumbs();
    }

    /**
     * Add a breadcrumb of type "Manual" and level "Info" with the provided message
     * string
     *
     * @param message a message which describes this breadcrumb (1KB max)
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message);
    }

    /**
     * Add a breadcrumb of type "Manual" and the desired level with the provided
     * message string
     *
     * @param message a message which describes this breadcrumb (1KB max)
     * @param level   the severity level of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, BacktraceBreadcrumbLevel level) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, level);
    }

    /**
     * Add a breadcrumb of type "Manual" and level "Info" with the provided message
     * string and attributes
     *
     * @param message    a message which describes this breadcrumb (1KB max)
     * @param attributes key-value pairs to provide additional information about
     *                   this breadcrumb (1KB max, including some overhead per
     *                   key-value pair)
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, Map<String, Object> attributes) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, attributes);
    }

    /**
     * Add a breadcrumb of type "Manual" and the desired level with the provided
     * message string and attributes
     *
     * @param message    a message which describes this breadcrumb (1KB max)
     * @param attributes key-value pairs to provide additional information about
     *                   this breadcrumb (1KB max, including some overhead per
     *                   key-value pair)
     * @param level      the severity level of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, Map<String, Object> attributes, BacktraceBreadcrumbLevel level) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, attributes, level);
    }

    /**
     * Add a breadcrumb of the desired type and level "Info" with the provided
     * message string
     *
     * @param message a message which describes this breadcrumb (1KB max)
     * @param type    broadly describes the category of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, BacktraceBreadcrumbType type) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, type);
    }

    /**
     * Add a breadcrumb of the desired level and type with the provided message
     * string
     *
     * @param message a message which describes this breadcrumb (1KB max)
     * @param type    broadly describes the category of this breadcrumb
     * @param level   the severity level of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, BacktraceBreadcrumbType type, BacktraceBreadcrumbLevel level) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, type, level);
    }

    /**
     * Add a breadcrumb of the desired type and level "Info" with the provided
     * message string and attributes
     *
     * @param message    a message which describes this breadcrumb (1KB max)
     * @param attributes key-value pairs to provide additional information about
     *                   this breadcrumb (1KB max, including some overhead per
     *                   key-value pair)
     * @param type       broadly describes the category of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(String message, Map<String, Object> attributes, BacktraceBreadcrumbType type) {
        if (isBreadcrumbsAvailable()) {
            return database.getBreadcrumbs().addBreadcrumb(message, attributes, type);
        }
        return false;
    }

    /**
     * Add a breadcrumb of the desired level and type with the provided message
     * string and attributes
     *
     * @param message    a message which describes this breadcrumb (1KB max)
     * @param attributes key-value pairs to provide additional information about
     *                   this breadcrumb (1KB max, including some overhead per
     *                   key-value pair)
     * @param type       broadly describes the category of this breadcrumb
     * @param level      the severity level of this breadcrumb
     * @return true if the breadcrumb was successfully added
     */
    public boolean addBreadcrumb(
            String message,
            Map<String, Object> attributes,
            BacktraceBreadcrumbType type,
            BacktraceBreadcrumbLevel level) {
        if (!isBreadcrumbsAvailable()) {
            return false;
        }
        return database.getBreadcrumbs().addBreadcrumb(message, attributes, type, level);
    }

    public void nativeCrash() {
        crash();
    }

    /**
     * Force a native crash report and minidump submission.
     *
     * <p>A safe no-op when native integration is not enabled: after a contained setup failure, or
     * after {@link #disableNativeIntegration()}, the request is logged and dropped instead of
     * reaching an uninitialized native backend.
     *
     * @param message error message attached to the report
     */
    public void dumpWithoutCrash(String message) {
        dumpWithoutCrash(message, false);
    }

    public void dumpWithoutCrash(String message, boolean setMainThreadAsFaultingThread) {
        try {
            dumpWithoutCrashNative(message, setMainThreadAsFaultingThread);
        } catch (RuntimeException | LinkageError failure) {
            BacktraceLogger.e(
                    LOG_TAG,
                    "BT_NATIVE_DUMP_UNAVAILABLE: Cannot create a native dump because native"
                            + " integration is unavailable. Failure type: "
                            + failureType(failure));
        }
    }

    private static String failureType(Throwable failure) {
        if (failure == null) {
            return "unknown";
        }
        String type = failure.getClass().getName();
        return type == null || type.trim().isEmpty() ? "unknown" : type;
    }

    private native void dumpWithoutCrashNative(String message, boolean setMainThreadAsFaultingThread);

    /**
     * Sending an exception to Backtrace API
     *
     * @param report current BacktraceReport
     */
    public void send(BacktraceReport report) {
        send(report, null);
    }

    /**
     * Sending an exception to Backtrace API
     *
     * @param sourceReport current BacktraceReport
     */
    public void send(BacktraceReport sourceReport, final OnServerResponseEventListener callback) {
        if (sourceReport == null) {
            return;
        }
        if (!(database instanceof PreparedDatabase) || !((PreparedDatabase) database).supportsPreparedReports()) {
            sendWithLegacyDatabase(sourceReport, callback);
            return;
        }
        PreparedDatabase storage = (PreparedDatabase) database;
        Breadcrumbs breadcrumbs = database.getBreadcrumbs();
        BacktraceBreadcrumbs ownedBreadcrumbs =
                database instanceof BacktraceDatabase && breadcrumbs instanceof BacktraceBreadcrumbs
                        ? (BacktraceBreadcrumbs) breadcrumbs
                        : null;
        // The transformer annotates exception reports with their trace and parent identifiers.
        for (BacktraceReport report :
                reportExceptionTransformer.transformReportWithInnerExceptions(sourceReport.copyForSubmission())) {
            BreadcrumbSnapshot candidate = null;
            boolean captureFailed = false;
            if (ownedBreadcrumbs != null) {
                addReportAttachments(report);
                if (ownedBreadcrumbs.isEnabled()) {
                    candidate = ownedBreadcrumbs.snapshotForReport(report);
                    captureFailed = candidate == null;
                }
            } else {
                if (breadcrumbs != null) {
                    breadcrumbs.processReportBreadcrumbs(report);
                }
                addReportAttachments(report);
            }
            BacktraceData accepted = report.toBacktraceData(context, attributes, isProguardEnabled);
            if (beforeSendEventListener != null) {
                accepted = beforeSendEventListener.onEvent(accepted);
            }
            if (accepted == null || accepted.getReport() == null) {
                if (callback != null) {
                    callback.onEvent(new BacktraceResult(report, "report_filtered", BacktraceResultStatus.ServerError));
                }
                continue;
            }
            BacktraceData prepared;
            try {
                prepared = PreparedReportSnapshot.copyOf(accepted);
            } catch (RuntimeException failure) {
                // A listener can supply a value that the SDK cannot serialize.
                if (callback != null) {
                    callback.onEvent(new BacktraceResult(
                            report, "report_preparation_failed", BacktraceResultStatus.ServerError));
                }
                continue;
            }
            if (ownedBreadcrumbs != null) {
                BreadcrumbSnapshot.selectAfterFilter(prepared, candidate, captureFailed);
            }
            BacktraceDatabaseRecord record;
            try {
                record = storage.addPrepared(prepared);
                if (prepared.pendingBreadcrumbs != null && (record == null || !record.ownsBreadcrumbSnapshot())) {
                    prepared.pendingBreadcrumbs.unavailable(prepared);
                }
            } finally {
                // Storage has consumed the capture bytes; transport only needs the owned file path.
                prepared.pendingBreadcrumbs = null;
            }
            backtraceApi.send(prepared, getDatabaseCallback(record, callback, true));
        }
    }

    private void sendWithLegacyDatabase(BacktraceReport sourceReport, final OnServerResponseEventListener callback) {
        Breadcrumbs breadcrumbs = this.database.getBreadcrumbs();
        for (BacktraceReport report :
                this.reportExceptionTransformer.transformReportWithInnerExceptions(sourceReport)) {
            if (breadcrumbs != null) {
                breadcrumbs.processReportBreadcrumbs(report);
            }
            addReportAttachments(report);

            BacktraceData backtraceData = new BacktraceData(this.context, report, this.attributes);
            backtraceData.symbolication = this.isProguardEnabled ? "proguard" : null;

            final BacktraceDatabaseRecord record = this.database.add(report, this.attributes, this.isProguardEnabled);

            if (this.beforeSendEventListener != null) {
                backtraceData = this.beforeSendEventListener.onEvent(backtraceData);
            }

            this.backtraceApi.send(backtraceData, this.getDatabaseCallback(record, callback, false));
        }
    }

    private OnServerResponseEventListener getDatabaseCallback(
            final BacktraceDatabaseRecord record,
            final OnServerResponseEventListener customCallback,
            boolean prepared) {
        return new OnServerResponseEventListener() {
            private final AtomicBoolean completed = new AtomicBoolean();

            @Override
            public void onEvent(BacktraceResult backtraceResult) {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                if (record != null) {
                    boolean delivered = backtraceResult != null && backtraceResult.status == BacktraceResultStatus.Ok;
                    // Prepared records stay leased until deletion. Legacy stores expect close before delete.
                    if (!delivered || !prepared) {
                        record.close();
                    }
                    if (delivered) {
                        database.delete(record);
                    }
                }

                if (customCallback != null) {
                    customCallback.onEvent(backtraceResult);
                }
            }
        };
    }

    private void addReportAttachments(BacktraceReport report) {
        if (this.getAttachments() != null) {
            report.attachmentPaths.addAll(this.getAttachments());
        }
    }

    private boolean isBreadcrumbsAvailable() {
        return database != null && database.getBreadcrumbs() != null;
    }

    /**
     * Determine if Reports should be generated for inner exceptions. By default the
     * value is set to false.
     *
     * @param sendInnerExceptions boolean flag that enabled/disable sending inner
     *                            exceptions
     */
    public void sendInnerExceptions(boolean sendInnerExceptions) {
        this.reportExceptionTransformer.sendInnerExceptions(sendInnerExceptions);
    }

    /**
     * Determine if Reports should be generated for suppressed exceptions. By
     * default the value is set to false.
     *
     * @param sendSuppressedExceptions boolean flag that enabled/disable sending
     *                                 suppressed exceptions
     */
    public void sendSuppressedExceptions(boolean sendSuppressedExceptions) {
        this.reportExceptionTransformer.sendSuppressedExceptions(sendSuppressedExceptions);
    }
}
