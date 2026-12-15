package backtraceio.library.common;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MultipartRequestBodyTest {
    @Rule
    public TemporaryFolder root = new TemporaryFolder();

    private String boundary(String type) {
        String prefix = "multipart/form-data;boundary=";
        assertTrue(type.startsWith(prefix));
        String value = type.substring(prefix.length());
        assertTrue(value.matches("[A-Za-z0-9-]{1,70}"));
        UUID generated = UUID.fromString(value.substring("backtrace-".length()));
        assertEquals(4, generated.version());
        assertEquals(2, generated.variant());
        return value;
    }

    private void text(ByteArrayOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
    }

    private void part(ByteArrayOutputStream out, String delimiter, String name, String type, byte[] value)
            throws IOException {
        text(
                out,
                "--" + delimiter + "\r\nContent-Disposition: form-data; name=\"" + name + "\";filename=\"" + name
                        + "\"\r\n");
        if (type != null) {
            text(out, "Content-Type: " + type + "\r\n");
        }
        text(out, "\r\n");
        out.write(value);
        text(out, "\r\n");
    }

    @Test
    public void serializesExtensionlessUnknownAndKnownAttachmentsByteForByte() throws IOException {
        MultiFormRequestHelper.Request request = new MultiFormRequestHelper.Request();
        String delimiter = boundary(request.getContentType());
        String json = "{\"note\":\"\u2603\"}";
        File tape = root.newFile("bt-breadcrumbs-0");
        File unknown = root.newFile("empty.btunknownext");
        File png = root.newFile("capture.png");
        byte[] tapeBytes = new byte[9201];
        for (int i = 0; i < tapeBytes.length; i++) tapeBytes[i] = (byte) i;
        byte[] oldDelimiter = "\r\n--*****\r\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(oldDelimiter, 0, tapeBytes, 4089, oldDelimiter.length);
        Files.write(tape.toPath(), tapeBytes);
        byte[] pngBytes = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        Files.write(png.toPath(), pngBytes);
        ByteArrayOutputStream actual = new ByteArrayOutputStream();
        request.writeTo(actual, json, Arrays.asList(tape.getPath(), unknown.getPath(), png.getPath()));

        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        part(expected, delimiter, "upload_file", null, json.getBytes(StandardCharsets.UTF_8));
        part(expected, delimiter, "attachment_bt-breadcrumbs-0", "application/octet-stream", tapeBytes);
        part(expected, delimiter, "attachment_empty.btunknownext", "application/octet-stream", new byte[0]);
        part(expected, delimiter, "attachment_capture.png", "image/png", pngBytes);
        text(expected, "--" + delimiter + "--\r\n");
        assertArrayEquals(expected.toByteArray(), actual.toByteArray());
    }

    @Test
    public void nestedWritesHaveIndependentMatchingHeadersAndClosingDelimiters() throws IOException {
        MultiFormRequestHelper.Request first = new MultiFormRequestHelper.Request();
        MultiFormRequestHelper.Request second = new MultiFormRequestHelper.Request();
        String a = boundary(first.getContentType()), b = boundary(second.getContentType());
        assertNotEquals(a, b);
        ByteArrayOutputStream outer = new ByteArrayOutputStream(), inner = new ByteArrayOutputStream();
        OutputStream interleaved = new OutputStream() {
            boolean invoked;

            @Override
            public void write(int value) throws IOException {
                outer.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int size) throws IOException {
                if (!invoked) {
                    invoked = true;
                    second.writeTo(inner, "second", Collections.emptyList());
                }
                outer.write(bytes, offset, size);
            }
        };
        first.writeTo(interleaved, "first", Collections.emptyList());
        ByteArrayOutputStream firstExpected = new ByteArrayOutputStream(), secondExpected = new ByteArrayOutputStream();
        part(firstExpected, a, "upload_file", null, "first".getBytes(StandardCharsets.UTF_8));
        text(firstExpected, "--" + a + "--\r\n");
        part(secondExpected, b, "upload_file", null, "second".getBytes(StandardCharsets.UTF_8));
        text(secondExpected, "--" + b + "--\r\n");
        assertArrayEquals(firstExpected.toByteArray(), outer.toByteArray());
        assertArrayEquals(secondExpected.toByteArray(), inner.toByteArray());
    }

    @Test
    public void legacyStaticApiKeepsAConsistentHeaderAndTerminatorAcrossRequests() throws IOException {
        String first = boundary(MultiFormRequestHelper.getContentType());
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        MultiFormRequestHelper.addJson(stream, "{}");
        String second = boundary(MultiFormRequestHelper.getContentType());
        MultiFormRequestHelper.addFiles(stream, Collections.emptyList());
        MultiFormRequestHelper.addEndOfRequest(stream);
        assertEquals(first, second);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        part(expected, first, "upload_file", null, "{}".getBytes(StandardCharsets.UTF_8));
        text(expected, "--" + first + "--\r\n");
        assertArrayEquals(expected.toByteArray(), stream.toByteArray());
    }

    @Test
    public void fileCopyUsesBoundedWritesAndKeepsTheOutputOpen() throws IOException {
        File source = root.newFile("large-report");
        byte[] bytes = new byte[1024 * 1024 + 17];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        Files.write(source.toPath(), bytes);
        ByteArrayOutputStream sink = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                assertTrue(len > 0 && len <= 4096);
                super.write(b, off, len);
            }

            @Override
            public void close() {
                fail("Caller owns the output");
            }
        };
        MultiFormRequestHelper.streamFile(sink, source.getPath());
        assertArrayEquals(bytes, sink.toByteArray());
    }

    // Linux and Darwin expose the open regular file inode through their descriptor directories.
    // Count only the test file: other JVM threads can open or close unrelated descriptors.
    private int descriptorsFor(File directory, File target) throws IOException {
        long inode = ((Number) Files.getAttribute(target.toPath(), "unix:ino")).longValue();
        File[] descriptors = directory.listFiles();
        assertNotNull(descriptors);
        int count = 0;
        for (File descriptor : descriptors) {
            try {
                if (((Number) Files.getAttribute(descriptor.toPath(), "unix:ino")).longValue() == inode
                        && Files.size(descriptor.toPath()) == target.length()) count++;
            } catch (IOException retired) {
                // The descriptor used to enumerate the directory has already closed.
            }
        }
        return count;
    }

    @Test
    public void realFileDescriptorClosesOnSuccessfulAndFailedWrites() throws IOException {
        File directory = new File("/proc/self/fd");
        if (!directory.isDirectory()) directory = new File("/dev/fd");
        assumeTrue("Requires a Unix descriptor directory", directory.isDirectory());
        final File descriptors = directory;
        File source = root.newFile("descriptor");
        Files.write(source.toPath(), new byte[] {12, 0, (byte) 255});
        assertEquals(0, descriptorsFor(descriptors, source));
        for (boolean shouldFail : new boolean[] {false, true}) {
            IOException failure = new IOException("test destination stopped");
            AtomicBoolean observedOpen = new AtomicBoolean();
            OutputStream receiver = new OutputStream() {
                @Override
                public void write(int value) {
                    fail("A chunk write was expected");
                }

                @Override
                public void write(byte[] buffer, int offset, int size) throws IOException {
                    assertEquals(1, descriptorsFor(descriptors, source));
                    observedOpen.set(true);
                    if (shouldFail) throw failure;
                }

                @Override
                public void close() {
                    fail("Caller owns the output");
                }
            };
            try {
                MultiFormRequestHelper.streamFile(receiver, source.getPath());
                assertFalse(shouldFail);
            } catch (IOException actual) {
                assertTrue(shouldFail);
                assertSame(failure, actual);
            }
            assertTrue(observedOpen.get());
            assertEquals(0, descriptorsFor(descriptors, source));
        }
    }

    @Test
    public void safelyHandlesDispositionNames() throws IOException {
        MultiFormRequestHelper.Request request = new MultiFormRequestHelper.Request();
        File safe = root.newFile("snow-☃-quoted-\"-slash-\\.binary");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        request.writeTo(body, "{}", Collections.singletonList(safe.getPath()));
        String wire = new String(body.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(wire.contains("snow-☃-quoted-\\\"-slash-\\\\.binary"));
        for (String name : Arrays.asList("carriage\rreturn", "line\nfeed", "tab\tname")) {
            File rejected = root.newFile(name);
            try {
                request.writeTo(new ByteArrayOutputStream(), "{}", Collections.singletonList(rejected.getPath()));
                fail("Expected invalid disposition name");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("control character"));
            }
        }
    }
}
