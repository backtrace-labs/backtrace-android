package backtraceio.library;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import backtraceio.library.models.BacktraceStackFrame;
import backtraceio.library.models.BacktraceStackTrace;
import java.util.List;
import org.junit.Test;

public class BacktraceStackTraceTest {

    @Test
    public void initialize() {
        // GIVEN
        Exception e = new Exception();
        StackTraceElement[] stackTraceElements = new StackTraceElement[2];
        stackTraceElements[0] = new StackTraceElement("BacktraceExampleClass", "exampleMethod", "exampleFile", 1);
        stackTraceElements[1] = new StackTraceElement("ExampleClass", "", "", 2);
        e.setStackTrace(stackTraceElements);

        // WHEN
        BacktraceStackTrace backtraceStackTrace = new BacktraceStackTrace(e);

        // THEN
        assertEquals(backtraceStackTrace.getStackFrames().size(), 2);
    }

    @Test
    public void initializeFilterBacktraceClasses() {
        // GIVEN
        Exception e = new Exception();
        StackTraceElement[] stackTraceElements = new StackTraceElement[2];
        stackTraceElements[0] = new StackTraceElement("backtraceio.library.BacktraceClient", "exampleMethod", "BacktraceClient.java", 1);
        stackTraceElements[1] = new StackTraceElement("ExampleClass", "exampleMethod", "exampleFile", 2);
        e.setStackTrace(stackTraceElements);

        // WHEN
        BacktraceStackTrace backtraceStackTrace = new BacktraceStackTrace(e);

        // THEN
        assertEquals(backtraceStackTrace.getStackFrames().size(), 1);
    }

    @Test
    public void preservesBacktraceNamedApplicationOriginsWithTheirLines() {
        Exception error = new Exception();
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("io.example.timings.Panel", "first", "BacktracePanel.java", 14),
            new StackTraceElement("backtraceio.library.BacktraceClient", "internal", "BacktraceClient.java", 90),
            new StackTraceElement("backtraceio.libraryexample.Host", "second", "BacktraceHost.kt", 15),
            new StackTraceElement("example.App", "resume", null, -1)
        });

        List<BacktraceStackFrame> frames =
                new BacktraceStackTrace(error).getStackFrames();
        assertEquals(3, frames.size());
        assertEquals("io.example.timings.Panel.first", frames.get(0).functionName);
        assertEquals(Integer.valueOf(14), frames.get(0).line);
        assertEquals("backtraceio.libraryexample.Host.second", frames.get(1).functionName);
        assertEquals(Integer.valueOf(15), frames.get(1).line);
        assertNull(frames.get(2).sourceCodeFileName);
    }

    @Test
    public void initializeWithNullException() {
        // WHEN
        BacktraceStackTrace backtraceStackTrace = new BacktraceStackTrace(null);

        // THEN
        assertNotNull(backtraceStackTrace);
        assertNull(backtraceStackTrace.getException());
    }

    @Test
    public void initializeWithNullFileNameInStackTraceElement() {
        // GIVEN
        Exception e = new Exception();
        StackTraceElement[] stackTraceElements = new StackTraceElement[1];
        stackTraceElements[0] = new StackTraceElement("ExampleClass", "exampleMethod", null, 1);
        e.setStackTrace(stackTraceElements);

        // WHEN
        BacktraceStackTrace backtraceStackTrace = new BacktraceStackTrace(e);

        // THEN
        assertNotNull(backtraceStackTrace);
        assertEquals(backtraceStackTrace.getStackFrames().size(), 1);
        assertNull(backtraceStackTrace.getStackFrames().get(0).sourceCodeFileName);
    }
}
