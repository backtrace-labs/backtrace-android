package backtraceio.library.models;

import backtraceio.library.BacktraceClient;
import backtraceio.library.events.OnServerResponseEventListener;
import backtraceio.library.logger.BacktraceLogger;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Backtrace UncaughtExceptionHandler which will be invoked when a Thread abruptly terminates due
 * to an uncaught exception
 */
public class BacktraceExceptionHandler implements Thread.UncaughtExceptionHandler {

    private static final String LOG_TAG = BacktraceExceptionHandler.class.getSimpleName();
    private static final Map<String, Object> customAttributes = new HashMap<String, Object>() {
        {
            put(BacktraceAttributeConsts.ErrorType, BacktraceAttributeConsts.UnhandledExceptionAttributeType);
        }
    };
    private final Thread.UncaughtExceptionHandler rootHandler;
    private final CountDownLatch signal = new CountDownLatch(1);
    private final BacktraceClient client;

    private BacktraceExceptionHandler(BacktraceClient client) {
        BacktraceLogger.d(LOG_TAG, "BacktraceExceptionHandler initialization");
        this.client = client;
        rootHandler = rootHandlerOf(Thread.getDefaultUncaughtExceptionHandler());
        Thread.setDefaultUncaughtExceptionHandler(this);
    }

    /**
     * Enabling again, for example from an Activity that is recreated after a rotation,
     * has to replace the Backtrace handler that is already installed.
     * Chaining to it would report the same uncaught exception once per call.
     */
    private static Thread.UncaughtExceptionHandler rootHandlerOf(Thread.UncaughtExceptionHandler installed) {
        if (installed instanceof BacktraceExceptionHandler) {
            return ((BacktraceExceptionHandler) installed).rootHandler;
        }
        return installed;
    }

    public static void setCustomAttributes(Map<String, Object> attributes) {
        BacktraceExceptionHandler.customAttributes.putAll(attributes);
    }

    /**
     * Enable catching unexpected exceptions by BacktraceClient.
     * Calling it again replaces the client that was enabled before:
     * an uncaught exception is reported once, by the client passed to the latest call.
     *
     * @param client current Backtrace client instance
     *               which will be used to send information about exception
     */
    public static void enable(BacktraceClient client) {
        new BacktraceExceptionHandler(client);
    }

    /**
     * Called when a thread stops because of an uncaught exception
     *
     * @param thread    thread that is about to exit
     * @param throwable uncaught exception
     */
    @Override
    public void uncaughtException(final Thread thread, final Throwable throwable) {
        OnServerResponseEventListener callback = getCallbackToDefaultHandler(thread, throwable);

        BacktraceLogger.e(LOG_TAG, "Sending uncaught exception to Backtrace API", throwable);

        this.client.send(throwable, customAttributes, callback);

        BacktraceLogger.d(LOG_TAG, "Uncaught exception sent to Backtrace API");

        try {
            BacktraceLogger.d(LOG_TAG, "Default uncaught exception handler");
            signal.await();
        } catch (Exception ex) {
            BacktraceLogger.e(LOG_TAG, "Exception during waiting for response", ex);
        }
    }

    private OnServerResponseEventListener getCallbackToDefaultHandler(final Thread thread, final Throwable throwable) {
        return backtraceResult -> {
            BacktraceLogger.d(LOG_TAG, "Root handler event callback");
            rootHandler.uncaughtException(thread, throwable);
            signal.countDown();
        };
    }
}
