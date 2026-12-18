package backtraceio.library.common;

import backtraceio.library.logger.BacktraceLogger;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** Builds multipart/form-data reports and streams file attachments. */
public class MultiFormRequestHelper {
    private static final String LOG_TAG = MultiFormRequestHelper.class.getSimpleName();
    private static final String CRLF = "\r\n";
    // The original static API has no request identity.
    // Its header and independently written parts must agree even when callers interleave requests or switch threads.
    private static final Request LEGACY_REQUEST = new Request();

    /** Each HTTP report owns one immutable boundary from header construction through the closing delimiter. */
    public static final class Request {
        private final String boundary = "backtrace-" + UUID.randomUUID();

        public String getContentType() {
            return "multipart/form-data;boundary=" + boundary;
        }

        public void writeTo(OutputStream output, String json, List<String> attachments) throws IOException {
            if (output == null) {
                BacktraceLogger.w(LOG_TAG, "Output stream is null");
                return;
            }
            writeJson(output, json);
            writeFiles(output, attachments);
            finish(output);
        }

        private void writeJson(OutputStream output, String json) throws IOException {
            if (BacktraceStringHelper.isNullOrEmpty(json) || output == null) {
                BacktraceLogger.w(LOG_TAG, "JSON or output stream is empty");
                return;
            }
            startPart(output, "upload_file");
            writeText(output, CRLF);
            writeText(output, json);
            writeText(output, CRLF);
        }

        private void writeFiles(OutputStream output, List<String> attachments) throws IOException {
            if (attachments == null || output == null) {
                BacktraceLogger.w(LOG_TAG, "Attachments or output stream is null");
                return;
            }
            for (String path : attachments) {
                if (path == null) {
                    BacktraceLogger.w(LOG_TAG, "Attachment path is null");
                    continue;
                }
                String name = FileHelper.getFileNameFromPath(path);
                String type = URLConnection.guessContentTypeFromName(name);
                startPart(output, "attachment_" + name);
                writeText(output, "Content-Type: " + (type == null ? "application/octet-stream" : type) + CRLF + CRLF);
                streamFile(output, path);
                writeText(output, CRLF);
            }
        }

        private void startPart(OutputStream output, String name) throws IOException {
            if (!FileHelper.isValidAttachmentName(name)) {
                throw new IOException("Invalid control character in attachment name");
            }
            StringBuilder quoted = new StringBuilder(name.length());
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c == '"' || c == '\\') {
                    quoted.append('\\');
                }
                quoted.append(c);
            }
            name = quoted.toString();
            writeText(output, "--" + boundary + CRLF);
            writeText(output, "Content-Disposition: form-data; name=\"" + name + "\";filename=\"" + name + "\"" + CRLF);
        }

        private void finish(OutputStream output) throws IOException {
            if (output == null) {
                BacktraceLogger.w(LOG_TAG, "Output stream is null");
                return;
            }
            writeText(output, "--" + boundary + "--" + CRLF);
        }
    }

    private static void writeText(OutputStream output, String text) throws IOException {
        output.write(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Content type for multipart bodies assembled with the legacy static methods. */
    public static String getContentType() {
        return LEGACY_REQUEST.getContentType();
    }

    public static void addEndOfRequest(OutputStream outputStream) throws IOException {
        LEGACY_REQUEST.finish(outputStream);
    }

    public static void addJson(OutputStream outputStream, String json) throws IOException {
        LEGACY_REQUEST.writeJson(outputStream, json);
    }

    public static void addFiles(OutputStream outputStream, List<String> attachments) throws IOException {
        LEGACY_REQUEST.writeFiles(outputStream, attachments);
    }

    /** Copy one file to a caller-owned stream. */
    public static void streamFile(OutputStream outputStream, String absolutePath) throws IOException {
        if (outputStream == null || absolutePath == null) {
            BacktraceLogger.w(LOG_TAG, "Absolute path or output stream is null");
            return;
        }
        try (FileInputStream input = new FileInputStream(absolutePath)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                outputStream.write(buffer, 0, count);
            }
        }
    }
}
