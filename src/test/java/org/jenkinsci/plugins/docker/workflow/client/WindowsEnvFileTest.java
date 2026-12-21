package org.jenkinsci.plugins.docker.workflow.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.Functions;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.remoting.LocalChannel;
import hudson.remoting.VirtualChannel;
import hudson.util.ArgumentListBuilder;
import hudson.util.VersionNumber;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WindowsEnvFileTest {
    private final Launcher launcher = new Launcher.LocalLauncher(TaskListener.NULL);
    private final WindowsEnvFile envFiles = envFiles(launcher, "27.0.0");
    @TempDir Path tmp;

    private static WindowsEnvFile envFiles(Launcher launcher, String version) {
        return new WindowsEnvFile(launcher, new DockerClient(launcher, null, null) {
            @Override public VersionNumber version() {
                return version == null ? null : new VersionNumber(version);
            }
        });
    }

    @Test
    void preservesDiagnosticsWithoutExposingEnvironment() {
        WindowsEnvFile.Prepared env = new WindowsEnvFile.Prepared(null, "C:\\private\\env",
                List.of("PASSWORD=secret", "MULTI=first\nsecond"));
        assertEquals("daemon unavailable", env.sanitizeDiagnostic("daemon unavailable"));
        assertEquals("cannot read [masked]: secret first second",
                env.sanitizeDiagnostic("cannot read C:\\private\\env: secret first second"));
        IOException error = env.sanitizeLaunchFailure(new IOException("command secret: CreateProcess error=2"));
        assertEquals("Could not launch Docker: CreateProcess error=2.", error.getMessage());
        assertFalse(error.toString().contains("secret"));
    }

    @Test
    void preservesEnvironmentValuesInDockerDiagnostics() {
        WindowsEnvFile.Prepared env = new WindowsEnvFile.Prepared(null, "private-env-file",
                List.of("LONG=long-secret", "SHORT=1"));
        assertEquals("cannot use long-secret; build 1.0",
                env.sanitizeDiagnostic("cannot use long-secret; build 1.0"));
    }

    @Test
    void asynchronousCleanupWaitsForExitAndRetainsFileWhenStatusFails() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            LocalChannel channel = new LocalChannel(executor);
            Path runningDir = Files.createDirectory(tmp.resolve("running"));
            Path failedDir = Files.createDirectory(tmp.resolve("unknown"));
            Path runningFile = Files.writeString(runningDir.resolve("env"), "test");
            Path failedFile = Files.writeString(failedDir.resolve("env"), "test");
            AtomicBoolean alive = new AtomicBoolean(true);
            CountDownLatch checked = new CountDownLatch(1);
            CountDownLatch errors = new CountDownLatch(3);
            Proc running = process(() -> { checked.countDown(); return alive.get(); });
            Proc unknown = process(() -> { errors.countDown(); throw new IOException("status unavailable"); });
            new WindowsEnvFile.Prepared(channel, runningFile.toString(), List.of()).finishLaunch(running);
            new WindowsEnvFile.Prepared(channel, failedFile.toString(), List.of()).finishLaunch(unknown);
            assertTrue(checked.await(15, TimeUnit.SECONDS), "process was not checked");
            assertTrue(Files.exists(runningFile), "file deleted while process was alive");
            alive.set(false);
            assertTrue(errors.await(25, TimeUnit.SECONDS), "status retries did not run");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Files.exists(runningFile) && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertFalse(Files.exists(runningFile), "file retained after confirmed exit");
            assertTrue(Files.exists(failedFile), "file deleted despite unknown process state");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deletesFileAfterSynchronousLaunch() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Path directory = Files.createDirectory(tmp.resolve("synchronous-launch"));
            Path file = Files.writeString(directory.resolve("env"), "test");
            new WindowsEnvFile.Prepared(new LocalChannel(executor), file.toString(), List.of())
                    .finishLaunch(null);
            assertFalse(Files.exists(file));
        } finally {
            executor.shutdownNow();
        }
    }

    private interface ProcessStatus {
        boolean isAlive() throws IOException;
    }

    private static Proc process(ProcessStatus status) {
        return new Proc() {
            @Override public boolean isAlive() throws IOException { return status.isAlive(); }
            @Override public void kill() {}
            @Override public int join() { return 0; }
            @Override public InputStream getStdout() { return InputStream.nullInputStream(); }
            @Override public InputStream getStderr() { return InputStream.nullInputStream(); }
            @Override public OutputStream getStdin() { return OutputStream.nullOutputStream(); }
        };
    }

    @Test
    void selectsCompatibleValues() {
        assertTrue(WindowsEnvFile.canSerialize("EMPTY="));
        assertTrue(WindowsEnvFile.canSerialize("VALUE= \t\u00e9=\"C:\\dir\\file\""));
        assertFalse(WindowsEnvFile.canSerialize("MULTI=first\r\nsecond"));
        assertFalse(WindowsEnvFile.canSerialize("CR=first\rsecond"));
        assertFalse(WindowsEnvFile.canSerialize("EXPANSION=${OTHER}"));
        assertFalse(WindowsEnvFile.canSerialize("#COMMENT=value"));
        assertFalse(WindowsEnvFile.canSerialize("BIG=" + "\u00e9".repeat(33_000)));
    }

    @Test
    void partitionsEnvironmentByCompatibilityAndPrecedence() {
        WindowsEnvFile.EnvironmentArguments args = WindowsEnvFile.partitionEnvironment(
                List.of("SAFE=value", "EMPTY=", "MULTI=first\nsecond", "EXPAND=$VAR",
                        "MODE=plugin", "DUP=first", "dup=second", "SPACE=value "),
                List.of("--env=mode=user"));

        assertEquals(List.of("SAFE=value", "EMPTY="), args.fileEntries);
        assertEquals(List.of("MULTI=first\nsecond", "EXPAND=$VAR", "MODE=plugin",
                "DUP=first", "dup=second", "SPACE=value "), args.inlineEntries);
    }

    @Test
    void keepsEverythingInlineWhenOptionsCannotBeInspected() {
        List<String> environment = List.of("FIRST=value", "SECOND=value");
        for (List<String> options : List.of(List.of("--env", "$VARIABLE"), List.of("-e"), List.of("-te"))) {
            WindowsEnvFile.EnvironmentArguments args = WindowsEnvFile.partitionEnvironment(environment, options);
            assertTrue(args.fileEntries.isEmpty());
            assertEquals(environment, args.inlineEntries);
        }
    }

    @Test
    void preservesInlineConflictsWithoutCreatingAFile() throws Exception {
        WindowsEnvFile.Prepared env = envFiles.prepare(
                List.of("MODE=synthetic-secret", "MULTI=first\nsecond"),
                List.of("--env=mode=original"));
        assertFalse(env.usesFile());
        ArgumentListBuilder args = new ArgumentListBuilder();
        env.addArguments(args);
        assertEquals(List.of("-e", "MODE=synthetic-secret", "-e", "\"MULTI=first\nsecond\""), args.toList());
        assertArrayEquals(new boolean[] {false, true, false, true}, args.toMaskArray());
        assertFalse(args.toString().contains("synthetic-secret"));
    }

    @Test
    void fallsBackToInlineArgumentsWhenPrivateFileCannotBeCreated() throws Exception {
        Launcher launcherWithoutChannel = new Launcher.LocalLauncher(TaskListener.NULL) {
            @Override public VirtualChannel getChannel() {
                return null;
            }
        };
        List<String> environment = List.of("SAFE=value", "MULTI=first\nsecond");
        WindowsEnvFile.Prepared env = envFiles(launcherWithoutChannel, "27.0.0").prepare(environment, List.of());

        assertFalse(env.usesFile());
        ArgumentListBuilder args = new ArgumentListBuilder();
        env.addArguments(args);
        assertEquals(List.of("-e", "SAFE=value", "-e", "\"MULTI=first\nsecond\""), args.toList());
        assertArrayEquals(new boolean[] {false, true, false, true}, args.toMaskArray());
    }

    @Test
    void fallsBackToInlineArgumentsWhenDockerCliDoesNotSupportEnvFile() throws Exception {
        List<String> environment = List.of("SAFE=value", "MULTI=first\nsecond");
        WindowsEnvFile.Prepared env = envFiles(launcher, "19.03.15").prepare(environment, List.of());

        assertFalse(env.usesFile());
        ArgumentListBuilder args = new ArgumentListBuilder();
        env.addArguments(args);
        assertEquals(List.of("-e", "SAFE=value", "-e", "\"MULTI=first\nsecond\""), args.toList());
        assertArrayEquals(new boolean[] {false, true, false, true}, args.toMaskArray());
    }

    @Test
    void checksMinimumVersionBeforeCreatingFile() throws Exception {
        AtomicInteger fileAttempts = new AtomicInteger();
        Launcher noChannel = new Launcher.LocalLauncher(TaskListener.NULL) {
            @Override public VirtualChannel getChannel() {
                fileAttempts.incrementAndGet();
                return null;
            }
        };
        for (String version : List.of("1.6.2", "1.13.0", "19.03.15", "20.10.0", "27.0.0")) {
            WindowsEnvFile files = envFiles(noChannel, version);
            files.prepare(List.of("SAFE=value"), List.of());
            int expected = version.equals("20.10.0") || version.equals("27.0.0") ? 1 : 0;
            assertEquals(expected, fileAttempts.getAndSet(0), version);
        }
        WindowsEnvFile unknown = envFiles(noChannel, null);
        unknown.prepare(List.of("SAFE=value"), List.of());
        assertEquals(0, fileAttempts.get());
    }

    @Test
    void skipsVersionCheckWhenAllEntriesMustBeInline() throws Exception {
        WindowsEnvFile files = new WindowsEnvFile(launcher, new DockerClient(launcher, null, null) {
            @Override public VersionNumber version() {
                throw new AssertionError("Version check is unnecessary");
            }
        });
        assertFalse(files.prepare(List.of("MODE=secret"), List.of("-e", "MODE=user")).usesFile());
        assertFalse(files.prepare(List.of("MULTI=first\nsecond"), List.of()).usesFile());
    }

    @Test
    void protectsUniqueFilesAndMasksThePath() throws Exception {
        assumeTrue(Functions.isWindows());
        List<String> entries = List.of("EMPTY=", "DOC=\u00e9=quoted\"\\", "MULTI=first\nsecond");
        WindowsEnvFile.Prepared first = envFiles.prepare(entries, List.of());
        WindowsEnvFile.Prepared second = envFiles.prepare(entries, List.of());
        Path firstPath = envPath(first);
        Path secondPath = envPath(second);
        try {
            assertNotEquals(firstPath, secondPath);
            assertEquals("EMPTY=\nDOC=\u00e9=quoted\"\\\n", Files.readString(firstPath));
            for (Path protectedPath : List.of(firstPath, firstPath.getParent())) {
                AclFileAttributeView acl = Files.getFileAttributeView(protectedPath, AclFileAttributeView.class);
                assertFalse(acl.getAcl().isEmpty());
                for (var entry : acl.getAcl()) {
                    assertEquals(acl.getOwner(), entry.principal());
                }
            }
        } finally {
            first.finishLaunch(null);
            second.finishLaunch(null);
        }
        assertFalse(Files.exists(firstPath));
        assertFalse(Files.exists(secondPath));
    }

    @Test
    void recoversOldOrphanedFile() throws Exception {
        assumeTrue(Functions.isWindows());
        WindowsEnvFile.Prepared orphan = envFiles.prepare(List.of("VALUE=test"), List.of());
        Path orphanPath = envPath(orphan);
        WindowsEnvFile.Prepared current = null;
        try {
            Files.setLastModifiedTime(orphanPath.getParent(), FileTime.from(Instant.now().minusSeconds(25 * 60 * 60)));
            current = envFiles.prepare(List.of("VALUE=another"), List.of());
            assertFalse(Files.exists(orphanPath));
        } finally {
            if (current != null) {
                current.finishLaunch(null);
            }
            Files.deleteIfExists(orphanPath);
            Files.deleteIfExists(orphanPath.getParent());
        }
    }

    private static Path envPath(WindowsEnvFile.Prepared env) {
        ArgumentListBuilder args = new ArgumentListBuilder();
        env.addArguments(args);
        assertEquals("--env-file", args.toList().get(0));
        assertFalse(args.toMaskArray()[0]);
        assertTrue(args.toMaskArray()[1]);
        String argument = args.toList().get(1);
        return Path.of(argument.startsWith("\"") ? argument.substring(1, argument.length() - 1) : argument);
    }
}
