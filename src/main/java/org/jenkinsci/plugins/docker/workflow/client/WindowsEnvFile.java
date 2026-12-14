package org.jenkinsci.plugins.docker.workflow.client;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Launcher;
import hudson.Proc;
import hudson.os.WindowsUtil;
import hudson.remoting.VirtualChannel;
import hudson.util.ArgumentListBuilder;
import hudson.util.VersionNumber;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.agents.ControllerToAgentCallable;
import jenkins.util.Timer;

/** Environment transport shared by the Windows Docker run and exec launchers. */
final class WindowsEnvFile {
    private static final Logger LOGGER = Logger.getLogger(WindowsEnvFile.class.getName());
    private static final String DIRECTORY_PREFIX = "jenkins-docker-env-";
    private static final String DATA_FILE = "env";
    private static final String CLEANUP_MARKER = "completed";
    private static final long ORPHAN_MAX_AGE_MILLIS = TimeUnit.DAYS.toMillis(1);
    // Docker run: CLI support by 1.6.2, no special API requirement.
    // Docker exec: CLI 20.10.0+ and API 1.25+.
    private static final VersionNumber MINIMUM_ENV_FILE_VERSION = new VersionNumber("20.10.0");

    private final Launcher launcher;
    private final DockerClient client;
    private @CheckForNull Boolean envFileSupport;

    WindowsEnvFile(Launcher launcher, DockerClient client) {
        this.launcher = launcher;
        this.client = client;
    }

    Prepared prepare(Collection<String> environment, List<String> options)
            throws IOException, InterruptedException {
        EnvironmentArguments arguments = partitionEnvironment(environment, options);
        if (arguments.fileEntries.isEmpty()) {
            return new Prepared(null, null, arguments.inlineEntries);
        }
        if (!supportsEnvFile()) {
            return inlineFallback(environment);
        }
        StringBuilder contents = new StringBuilder();
        for (String entry : arguments.fileEntries) {
            contents.append(entry).append('\n');
        }
        VirtualChannel channel = launcher.getChannel();
        if (channel == null) {
            LOGGER.warning("Could not create a private Docker environment file on the Windows agent; "
                    + "falling back to inline -e arguments.");
            return inlineFallback(environment);
        }
        try {
            return new Prepared(channel, channel.call(new CreateFile(contents.toString())), arguments.inlineEntries);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("Could not create a private Docker environment file on the Windows agent; "
                    + "falling back to inline -e arguments (" + safeSetupReason(e) + ").");
            return inlineFallback(environment);
        }
    }

    private boolean supportsEnvFile() throws IOException, InterruptedException {
        if (envFileSupport == null) {
            VersionNumber cliVersion = client.version();
            envFileSupport = cliVersion != null && !cliVersion.isOlderThan(MINIMUM_ENV_FILE_VERSION);
            if (!envFileSupport) {
                LOGGER.warning("Docker CLI version " + (cliVersion == null ? "unknown" : cliVersion)
                        + " does not meet the --env-file requirement; falling back to inline -e arguments.");
            }
        }
        return envFileSupport;
    }

    private static Prepared inlineFallback(Collection<String> environment) {
        return new Prepared(null, null, List.copyOf(environment));
    }

    static EnvironmentArguments partitionEnvironment(Collection<String> environment, List<String> options) {
        Set<String> inlineOverrides = inlineOverrideNames(options);
        Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> duplicateNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String entry : environment) {
            if (!seen.add(name(entry))) {
                duplicateNames.add(name(entry));
            }
        }

        List<String> fileEntries = new ArrayList<>();
        List<String> inlineEntries = new ArrayList<>();
        for (String entry : environment) {
            String name = name(entry);
            // Docker applies all inline options after the file, regardless of command-line order.
            boolean preserveInlinePrecedence = inlineOverrides == null
                    || inlineOverrides.contains(name) || duplicateNames.contains(name);
            if (preserveInlinePrecedence || !canSerialize(entry)) {
                inlineEntries.add(entry);
            } else {
                fileEntries.add(entry);
            }
        }
        return new EnvironmentArguments(fileEntries, inlineEntries);
    }

    static final class EnvironmentArguments {
        final List<String> fileEntries;
        final List<String> inlineEntries;

        private EnvironmentArguments(List<String> fileEntries, List<String> inlineEntries) {
            this.fileEntries = fileEntries;
            this.inlineEntries = inlineEntries;
        }
    }

    static boolean canSerialize(String entry) {
        int separator = entry.indexOf('=');
        if (separator <= 0 || !entry.substring(0, separator).matches("[A-Za-z_][A-Za-z0-9_.-]*")) {
            return false;
        }
        // Newlines and NUL cannot round-trip in a Docker env file. Jenkins expands $ in inline arguments.
        if (entry.indexOf('\r') >= 0 || entry.indexOf('\n') >= 0 || entry.indexOf('\0') >= 0 || entry.indexOf('$') >= 0) {
            return false;
        }
        // Docker's line scanner has a size limit; preserve trailing whitespace through the existing inline path.
        return entry.equals(entry.stripTrailing())
                && StandardCharsets.UTF_8.newEncoder().canEncode(entry)
                && entry.getBytes(StandardCharsets.UTF_8).length < 64 * 1024 - 1;
    }

    private static String name(String entry) {
        int separator = entry.indexOf('=');
        return separator < 0 ? entry : entry.substring(0, separator);
    }

    /** Returns null when options cannot be inspected reliably, requiring all entries to remain inline. */
    private static @CheckForNull Set<String> inlineOverrideNames(List<String> options) {
        if (options.stream().anyMatch(option -> option.indexOf('$') >= 0)) {
            return null; // Jenkins expands macros in argv after we see it.
        }
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < options.size(); i++) {
            String option = options.get(i);
            if (option.equals("-e") || option.equals("--env")) {
                if (++i == options.size()) {
                    return null;
                }
                names.add(name(options.get(i)));
            } else if (option.startsWith("--env=")) {
                names.add(name(option.substring("--env=".length())));
            } else if (option.startsWith("-e") && !option.startsWith("--")) {
                String argument = option.substring(2);
                names.add(name(argument.startsWith("=") ? argument.substring(1) : argument));
            } else if (option.startsWith("-") && !option.startsWith("--") && option.indexOf('e') >= 0) {
                return null; // A short option group may contain -e.
            }
        }
        return names;
    }

    public static final class Prepared {
        private final VirtualChannel channel;
        private final String path;
        private final List<String> inline;

        Prepared(VirtualChannel channel, String path, List<String> inline) {
            this.channel = channel;
            this.path = path;
            this.inline = inline;
        }

        public boolean usesFile() {
            return path != null;
        }

        public void addArguments(ArgumentListBuilder args) {
            if (path != null) {
                args.add("--env-file");
                args.addMasked(WindowsUtil.quoteArgument(path));
            }
            for (String entry : inline) {
                args.add("-e");
                args.addMasked(WindowsUtil.quoteArgument(entry));
            }
        }

        public IOException sanitizeLaunchFailure(IOException failure) {
            if (!usesFile()) {
                return failure;
            }
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null) {
                    Matcher error = Pattern.compile("CreateProcess error=(\\d+)").matcher(cause.getMessage());
                    if (error.find()) {
                        return new IOException("Could not launch Docker: CreateProcess error=" + error.group(1)
                                + ("206".equals(error.group(1)) ? " (command line too long)." : "."));
                    }
                }
            }
            return new IOException("Could not launch Docker with the private environment file ("
                    + failure.getClass().getSimpleName() + ").");
        }

        public String sanitizeDiagnostic(String diagnostic) {
            if (!usesFile()) {
                return diagnostic;
            }
            String result = diagnostic;
            for (String variant : List.of(path, path.replace("\\", "/"), path.replace("\\", "\\\\"))) {
                result = Pattern.compile(Pattern.quote(variant), Pattern.CASE_INSENSITIVE)
                        .matcher(result).replaceAll("[masked]");
            }
            return result;
        }

        /** Called once per launch; a returned asynchronous process hands deletion to its watcher. */
        public void finishLaunch(@CheckForNull Proc process) {
            if (!usesFile()) {
                return;
            }
            if (process != null) {
                watch(process, 0);
            } else {
                delete(0);
            }
        }

        private void delete(int attempt) {
            try {
                channel.call(new DeleteFile(path));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                retryDelete(attempt);
            } catch (IOException | RuntimeException e) {
                retryDelete(attempt);
            }
        }

        private void retryDelete(int attempt) {
            if (attempt < 2) {
                Timer.get().schedule(() -> delete(attempt + 1), 2, TimeUnit.SECONDS);
            } else {
                LOGGER.warning("Could not remove a private Docker environment file from the Windows agent.");
            }
        }

        private void watch(Proc proc, int failures) {
            Timer.get().schedule(() -> {
                boolean alive;
                try {
                    alive = proc.isAlive();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    retryWatch(proc, failures);
                    return;
                } catch (IOException | RuntimeException e) {
                    retryWatch(proc, failures);
                    return;
                }
                if (alive) {
                    watch(proc, 0);
                } else {
                    delete(0);
                }
            }, 5, TimeUnit.SECONDS);
        }

        private void retryWatch(Proc proc, int failures) {
            if (failures < 2) {
                watch(proc, failures + 1);
            } else {
                warnUnconfirmedExit();
            }
        }

        private static void warnUnconfirmedExit() {
            LOGGER.warning("Could not confirm Docker CLI exit; a private environment file may remain on the Windows agent.");
        }
    }

    private record CreateFile(String contents) implements ControllerToAgentCallable<String, IOException> {
        @Override public String toString() {
            return "Create private Docker environment file";
        }

        @Override public String call() throws IOException {
            Path root = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            if (root.toString().indexOf('$') >= 0) {
                throw new IOException("Unsupported private temporary directory.");
            }
            recoverCompletedFiles(root);
            Path directory = Files.createTempDirectory(root, DIRECTORY_PREFIX);
            try {
                AclFileAttributeView acl = acl(directory);
                acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                        .setPrincipal(acl.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
                requirePrivate(directory);
                Path file = directory.resolve(DATA_FILE);
                Files.createFile(file);
                AclFileAttributeView fileAcl = acl(file);
                fileAcl.setAcl(acl.getAcl());
                requirePrivate(file);
                Files.writeString(file, contents, StandardCharsets.UTF_8, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                return file.toString();
            } catch (IOException | RuntimeException e) {
                try {
                    removeCompleted(directory);
                } catch (IOException cleanupFailure) {
                    LOGGER.warning("Could not clean up a private Docker environment file after setup failed.");
                }
                throw new IOException(safeSetupReason(e));
            }
        }
    }

    private static String safeSetupReason(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AccessDeniedException) {
                return "access denied";
            }
            if (cause instanceof FileSystemException) {
                return "file system error";
            }
            String message = cause.getMessage();
            if ("access denied".equals(message)
                    || "file system error".equals(message)
                    || "The agent temporary file system does not support Windows ACLs.".equals(message)
                    || "Unexpected access to private Docker environment path.".equals(message)
                    || "Unsupported private temporary directory.".equals(message)) {
                return message;
            }
        }
        return "agent or remoting error (" + failure.getClass().getSimpleName() + ")";
    }

    private static AclFileAttributeView acl(Path path) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("The agent temporary file system does not support Windows ACLs.");
        }
        return view;
    }

    private static void requirePrivate(Path path) throws IOException {
        AclFileAttributeView view = acl(path);
        List<AclEntry> entries = view.getAcl();
        UserPrincipal owner = view.getOwner();
        if (entries.isEmpty() || entries.stream().anyMatch(entry -> !entry.principal().equals(owner))) {
            throw new IOException("Unexpected access to private Docker environment path.");
        }
    }

    private record DeleteFile(String path) implements ControllerToAgentCallable<Void, IOException> {
        @Override public String toString() {
            return "Delete private Docker environment file";
        }

        @Override public Void call() throws IOException {
            removeCompleted(Path.of(path).getParent());
            return null;
        }
    }

    private static void removeCompleted(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path marker = directory.resolve(CLEANUP_MARKER);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(marker);
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
                // Another cleanup may already be processing the same completed launch.
            }
        }
        Files.deleteIfExists(directory.resolve(DATA_FILE));
        Files.deleteIfExists(marker);
        Files.deleteIfExists(directory);
    }

    private static void recoverCompletedFiles(Path root) {
        try (var directories = Files.newDirectoryStream(root, DIRECTORY_PREFIX + "*")) {
            for (Path directory : directories) {
                BasicFileAttributes attributes = Files.readAttributes(
                        directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                boolean completed = attributes.isDirectory()
                        && Files.isRegularFile(directory.resolve(CLEANUP_MARKER), LinkOption.NOFOLLOW_LINKS);
                boolean orphaned = attributes.isDirectory()
                        && attributes.lastModifiedTime().toMillis()
                                < System.currentTimeMillis() - ORPHAN_MAX_AGE_MILLIS;
                if (completed || orphaned) {
                    try {
                        requirePrivate(directory);
                        removeCompleted(directory);
                    } catch (IOException e) {
                        LOGGER.warning("Could not recover a completed Docker environment file.");
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.warning("Could not check for completed Docker environment files on the Windows agent.");
        }
    }
}
