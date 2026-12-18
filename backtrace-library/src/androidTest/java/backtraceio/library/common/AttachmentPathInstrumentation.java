package backtraceio.library.common;

import android.Manifest;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.system.Os;
import backtraceio.library.models.BacktraceData;
import backtraceio.library.models.BacktraceDataAttachmentsFileHelper;
import backtraceio.library.models.json.BacktraceReport;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Exercises the SDK's send-time selector with actual files and Android's real per-app path spellings. */
@androidx.test.filters.SdkSuppress(minSdkVersion = 26)
public final class AttachmentPathInstrumentation {
    @org.junit.Test
    public void checksRealAppStoragePaths() throws Exception {
        Context target = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .getTargetContext();
        Path directory = Files.createTempDirectory(target.getNoBackupFilesDir().toPath(), "bt-attachment-check");
        try {
            check(target, directory);
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    static void check(Context app, Path fixture) throws Exception {
        try {
            checkPaths(app, fixture);
        } finally {
            // Unlink the test's three directory entries before the outer fixture audits its tree.
            for (String name : Arrays.asList("loop", "scope/through-link", "root-alias")) {
                Path link = fixture.resolve(name);
                if (Files.isSymbolicLink(link)) Files.delete(link);
            }
        }
    }

    private static void checkPaths(Context app, Path fixture) throws Exception {
        Policy denied = new Policy(app, null, false);
        Path noBackup = app.getNoBackupFilesDir().getCanonicalFile().toPath();
        Path owned = Files.write(fixture.resolve("bt-breadcrumbs-0"), new byte[] {0, 1, (byte) 255});
        String relative =
                noBackup.relativize(owned.toFile().getCanonicalFile().toPath()).toString();
        require(!relative.startsWith(".."), "owned record must be under actual no-backup root");
        Path invalidName = Files.write(fixture.resolve("invalid\nname.txt"), new byte[] {42});
        require(
                valid(denied, invalidName.toString(), owned.toString())
                        .equals(Collections.singletonList(owned.toString())),
                "an invalid multipart filename must not prevent another attachment from being sent");
        String canonical = owned.toFile().getCanonicalPath();
        String declared = new File(app.getNoBackupFilesDir(), relative).getPath();
        Set<String> inputs = new HashSet<>(Arrays.asList(canonical, declared));
        // The physical UE report stored /data/data/... while Context reported /data/user/0/...
        // Exercise both actual spellings on the Android owner user, whichever the runner returns.
        if (android.os.Process.myUid() < 100000) {
            File legacyRoot = new File("/data/data", app.getPackageName());
            File userRoot = new File("/data/user/0", app.getPackageName());
            File legacy = new File(legacyRoot, "no_backup/" + relative);
            File perUser = new File(userRoot, "no_backup/" + relative);
            require(
                    Files.isSameFile(legacy.toPath(), owned) && Files.isSameFile(perUser.toPath(), owned),
                    "both owner-user aliases must refer to the actual on-device fixture");
            inputs.add(legacy.getPath());
            inputs.add(perUser.getPath());
            Policy ownerRoots = new Policy(app, userRoot, false);
            require(
                    valid(ownerRoots, legacy.getPath()).equals(Collections.singletonList(legacy.getPath()))
                            && ownerRoots.readPermissionChecks == 0,
                    "legacy report path with per-user context root");
        }
        Path alias = fixture.resolve("root-alias");
        Os.symlink(fixture.toString(), alias.toString());
        inputs.add(alias.resolve(owned.getFileName()).toString());
        require(inputs.size() >= 2, "two independent spellings of the same app-owned file");
        Set<String> selected = new HashSet<>(valid(denied, inputs.toArray(new String[0])));
        require(
                selected.equals(inputs) && denied.readPermissionChecks == 0,
                "all app aliases bypass external permission");

        Path trusted = Files.createDirectory(fixture.resolve("scope"));
        Path sibling = Files.createDirectory(fixture.resolve("scope-other"));
        Path outside = Files.write(sibling.resolve("outside.txt"), new byte[] {12});
        Path escape = trusted.resolve("through-link");
        Os.symlink(outside.toString(), escape.toString());
        Policy scoped = new Policy(app, trusted.toFile(), false);
        require(
                valid(scoped, outside.toString(), escape.toString()).isEmpty(),
                "lookalike prefix or link cannot grant access");
        require(scoped.readPermissionChecks == 2, "both paths require external permission");

        File externalRoot = app.getExternalFilesDir(null);
        require(externalRoot != null, "external test storage must be mounted");
        File external = File.createTempFile("bt-scope-", ".tmp", externalRoot);
        try {
            Files.write(external.toPath(), new byte[] {29, 42});
            require(external.canRead(), "public selector must enforce policy even for a readable external test file");
            require(
                    valid(denied, external.getPath()).isEmpty() && denied.readPermissionChecks == 1,
                    "retain external permission requirement");
            Policy granted = new Policy(app, null, true);
            require(
                    valid(granted, external.getPath()).equals(Collections.singletonList(external.getPath()))
                            && granted.readPermissionChecks == 1,
                    "retain permitted readable external attachments");
        } finally {
            Files.delete(external.toPath());
        }
        Path loop = fixture.resolve("loop");
        Os.symlink(loop.toString(), loop.toString());
        require(
                valid(denied, loop.toString(), fixture.resolve("absent").toString(), fixture.toString())
                        .isEmpty(),
                "unresolvable, absent and nonregular paths must not pass");
    }

    private static List<String> valid(Context context, String... paths) {
        BacktraceReport report = new BacktraceReport("attachment-scope-contract");
        report.attachmentPaths = Arrays.asList(paths);
        BacktraceData data = new BacktraceData(
                report.uuid.toString(),
                null,
                1L,
                "java",
                "scope-contract",
                Collections.emptyMap(),
                "test",
                new String[0],
                report,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap());
        return BacktraceDataAttachmentsFileHelper.getValidAttachments(context, data);
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    private static final class Policy extends ContextWrapper {
        private final File rootOverride;
        private final boolean externalRead;
        int readPermissionChecks;

        Policy(Context base, File rootOverride, boolean externalRead) {
            super(base);
            this.rootOverride = rootOverride;
            this.externalRead = externalRead;
        }

        @Override
        public ApplicationInfo getApplicationInfo() {
            if (rootOverride == null) return super.getApplicationInfo();
            ApplicationInfo info = new ApplicationInfo(super.getApplicationInfo());
            info.dataDir = rootOverride.getPath();
            return info;
        }

        @Override
        public File getCacheDir() {
            return rootOverride == null ? super.getCacheDir() : rootOverride;
        }

        @Override
        public File getFilesDir() {
            return rootOverride == null ? super.getFilesDir() : rootOverride;
        }

        @Override
        public int checkSelfPermission(String permission) {
            if (Manifest.permission.READ_EXTERNAL_STORAGE.equals(permission)) {
                readPermissionChecks++;
                return externalRead ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
            }
            return super.checkSelfPermission(permission);
        }
    }
}
