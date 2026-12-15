package backtraceio.library.common;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;
import backtraceio.library.logger.BacktraceLogger;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Scanner;
import java.util.Set;

/**
 * Helper class for access to files
 */
public class FileHelper {

    private static final String LOG_TAG = FileHelper.class.getSimpleName();

    /***
     * Get file name with extension from file path
     * @param absolutePath absolute path to file
     * @return file name with extension
     */
    static String getFileNameFromPath(String absolutePath) {
        return absolutePath.substring(absolutePath.lastIndexOf("/") + 1);
    }

    static boolean isValidAttachmentName(String name) {
        for (int index = 0; index < name.length(); index++) {
            if (Character.isISOControl(name.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    /***
     * Remove from path list invalid paths like empty or incorrect paths or not existing files
     * @param context application context
     * @param paths list of paths to files
     * @return filtered list of file paths
     */
    public static ArrayList<String> filterOutFiles(Context context, List<String> paths) {
        Set<String> result = new HashSet<>();
        if (paths == null || context == null) {
            return new ArrayList<>(result);
        }
        paths = new ArrayList<>(new HashSet<>(paths)); // get only unique elements

        for (String path : paths) {
            if (path == null || path.isEmpty() || !isValidAttachmentName(getFileNameFromPath(path))) {
                continue;
            }
            try {
                File file = new File(path).getCanonicalFile();
                if (!file.isFile() || !file.canRead()) {
                    continue;
                }
                if (isPathToInternalStorage(context, file)
                        || PermissionHelper.isPermissionForReadExternalStorageGranted(context)) {
                    result.add(path);
                }
            } catch (IOException | SecurityException ignored) {
                BacktraceLogger.w(LOG_TAG, "Cannot verify attachment path");
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * Get file extension
     *
     * @param file file whose extension will be returned
     * @return file extension
     */
    public static String getFileExtension(File file) {

        String name = file.getName()
                .substring(
                        Math.max(file.getName().lastIndexOf('/'), file.getName().lastIndexOf('\\')) < 0
                                ? 0
                                : Math.max(
                                        file.getName().lastIndexOf('/'),
                                        file.getName().lastIndexOf('\\')));
        int lastIndexOf = name.lastIndexOf(".");
        if (lastIndexOf == -1) {
            return ""; // empty extension
        }
        return name.substring(lastIndexOf + 1); // doesn't return "." with extension
    }

    /***
     * Check does file exist
     * @param absoluteFilePath absolute path to the file to be checked
     * @return true if file exists
     */
    public static boolean isFileExists(String absoluteFilePath) {
        return new File(absoluteFilePath).exists();
    }

    private static boolean isPathToInternalStorage(Context context, File canonicalFile) throws IOException {
        String dataDir = context.getApplicationInfo().dataDir;
        return isChildOf(canonicalFile, dataDir == null ? null : new File(dataDir))
                || isChildOf(canonicalFile, context.getCacheDir())
                || isChildOf(canonicalFile, context.getFilesDir());
    }

    private static boolean isChildOf(File canonicalFile, File root) throws IOException {
        if (root == null) {
            return false;
        }
        File canonicalRoot = root.getCanonicalFile();
        for (File parent = canonicalFile.getParentFile(); parent != null; parent = parent.getParentFile()) {
            if (canonicalRoot.equals(parent)) {
                return true;
            }
        }
        // Android can bind-mount one sandbox at both /data/data and /data/user/0.
        // Canonical paths resolve symlinks, but the two mount names can remain distinct.
        StructStat rootIdentity = statDirectory(canonicalRoot);
        if (rootIdentity != null) {
            for (File parent = canonicalFile.getParentFile(); parent != null; parent = parent.getParentFile()) {
                StructStat parentIdentity = statDirectory(parent);
                if (parentIdentity != null
                        && parentIdentity.st_dev == rootIdentity.st_dev
                        && parentIdentity.st_ino == rootIdentity.st_ino) {
                    return true;
                }
            }
        }
        return false;
    }

    private static StructStat statDirectory(File directory) {
        try {
            return Os.stat(directory.getPath());
        } catch (ErrnoException ignored) {
            // An inaccessible directory cannot establish app ownership.
            return null;
        }
    }

    public static String readFile(File file) {
        try {
            Scanner scanner = new Scanner(file);
            StringBuilder sb = new StringBuilder();

            while (scanner.hasNext()) {
                sb.append(scanner.nextLine());
            }

            scanner.close();

            return sb.toString();
        } catch (Exception e) {
            Log.e(LOG_TAG, e.getMessage());
            return null;
        }
    }
}
