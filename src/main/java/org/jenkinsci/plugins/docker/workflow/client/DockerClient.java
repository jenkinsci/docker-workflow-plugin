/*
 * The MIT License
 *
 * Copyright (c) 2015, CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package org.jenkinsci.plugins.docker.workflow.client;

import com.google.common.base.Optional;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.Proc;
import hudson.model.Node;
import hudson.util.ArgumentListBuilder;
import hudson.util.VersionNumber;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jenkinsci.plugins.docker.commons.fingerprint.ContainerRecord;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Simple docker client for Pipeline.
 * 
 * @author <a href="mailto:tom.fennelly@gmail.com">tom.fennelly@gmail.com</a>
 */
public class DockerClient {

    private static final Logger LOGGER = Logger.getLogger(DockerClient.class.getName());

    /**
     * Maximum amount of time (in seconds) to wait for {@code docker} client operations which are supposed to be more or less instantaneous.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static int CLIENT_TIMEOUT = Integer.getInteger(DockerClient.class.getName() + ".CLIENT_TIMEOUT", 180); // TODO 2.4+ SystemProperties

    /**
     * Skip removal of container after a container has been stopped.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static boolean SKIP_RM_ON_STOP = Boolean.getBoolean(DockerClient.class.getName() + ".SKIP_RM_ON_STOP");

    /** @deprecated no longer used, creation dates are parsed as full RFC 3339 timestamps */
    @Deprecated
    public static final String DOCKER_DATE_TIME_FORMAT = "yyyy-MM-dd'T'HH:mm:ss";
    
    private final Launcher launcher;
    private final @CheckForNull Node node;
    private final @CheckForNull String toolName;

    /**
     * The command that keeps a Unix container alive while steps run in it: {@code defaultCmd} unless the agent sets
     * {@code DEFAULT_DOCKER_COMMAND}, e.g. to {@code sleep infinity} for images that don't ship {@code cat}.
     */
    public static String[] getUnixCommand(@NonNull EnvVars env, @NonNull String defaultCmd) {
        String cmd = Util.fixEmptyAndTrim(env.get("DEFAULT_DOCKER_COMMAND"));
        return (cmd != null ? cmd : defaultCmd).split("\\s+");
    }

    /**
     * The name {@link #listProcess} reports for a command: the base name of its executable, cut to 15 characters
     * like {@code ps -o comm} does.
     */
    @Restricted(NoExternalUse.class)
    public static String processName(@NonNull String executable) {
        String name = executable.substring(executable.lastIndexOf('/') + 1);
        return name.length() > 15 ? name.substring(0, 15) : name;
    }

    public static DockerClient create(Launcher launcher, @CheckForNull Node node, @CheckForNull String toolName) {
        return launcher.isUnix() ? new DockerClient(launcher, node, toolName) : new WindowsDockerClient(launcher, node, toolName);
    }

    public DockerClient(@NonNull Launcher launcher, @CheckForNull Node node, @CheckForNull String toolName) {
        this.launcher = launcher;
        this.node = node;
        this.toolName = toolName;
    }

    /**
     * Run a docker image.
     *
     * @param launchEnv Docker client launch environment.
     * @param image The image name.
     * @param args Any additional arguments for the {@code docker run} command, added after the other options so they take precedence.
     * @param workdir The working directory in the container, or {@code null} for default.
     * @param volumes Volumes to be bound. Supply an empty list if no volumes are to be bound.
     * @param volumesFromContainers Mounts all volumes from the given containers.
     * @param containerEnv Environment variables to set in container.
     * @param user The <strong>uid:gid</strong> to execute the container command as. Use {@link #whoAmI()}.
     * @param command The command to execute in the image container being run.
     * @return The container ID.
     */
    public String run(@NonNull EnvVars launchEnv, @NonNull String image, @CheckForNull String args, @CheckForNull String workdir, @NonNull Map<String, String> volumes, @NonNull Collection<String> volumesFromContainers, @NonNull EnvVars containerEnv, @NonNull String user, @NonNull String... command) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder();

        argb.add("run", "-t", "-d");

        // Username might be empty because we are running on Windows
        if (!user.isEmpty()) {
            argb.add("-u", user);
        }
        if (workdir != null) {
            argb.add("-w", workdir);
        }
        for (Map.Entry<String, String> volume : volumes.entrySet()) {
            argb.add("-v", volume.getKey() + ":" + volume.getValue() + ":rw,z");
        }
        for (String containerId : volumesFromContainers) {
            argb.add("--volumes-from", containerId);
        }
        for (Map.Entry<String, String> variable : containerEnv.entrySet()) {
            argb.add("-e");
            argb.addMasked(variable.getKey()+"="+variable.getValue());
        }
        // Last, so that they can override the options above, e.g. -w or -e.
        if (args != null) {
            argb.addTokenized(args);
        }
        argb.add(image).add(command);

        LaunchResult result = launch(launchEnv, false, null, argb);
        if (result.getStatus() == 0) {
            return result.getOut();
        } else {
            throw new IOException(String.format("Failed to run image '%s'. Error: %s", image, result.getErr()));
        }
    }

    /** Run a Pipeline process in a container using its original launcher settings. */
    public Proc exec(Launcher.ProcStarter starter, String executable, String container, @CheckForNull String workspace,
                     boolean hasWorkdir, boolean hasEnv, Collection<String> environment) throws IOException {
        return exec(starter, executable, container, workspace, null, hasWorkdir, hasEnv, environment);
    }

    public Proc exec(Launcher.ProcStarter starter, String executable, String container, @CheckForNull String workspace,
                     @CheckForNull String user, boolean hasWorkdir, boolean hasEnv, Collection<String> environment) throws IOException {
        ArgumentListBuilder envArgs = new ArgumentListBuilder();
        if (!hasEnv) {
            envArgs.add("env");
        }
        for (String entry : environment) {
            if (hasEnv) {
                envArgs.add("--env");
            }
            envArgs.addMasked(quoteExecArgument(entry));
        }
        return execWithEnvironment(starter, executable, container, workspace, user, hasWorkdir, hasEnv, envArgs);
    }

    protected final Proc execWithEnvironment(Launcher.ProcStarter starter, String executable, String container,
                                            @CheckForNull String workspace, @CheckForNull String user, boolean hasWorkdir, boolean hasEnv,
                                            ArgumentListBuilder envArgs) throws IOException {
        ArgumentListBuilder args = new ArgumentListBuilder(executable, "exec");
        if (user != null && !user.isEmpty()) {
            args.add("--user", user);
        }
        String shellWorkdir = null;
        FilePath workingDirectory = starter.pwd();
        if (workspace != null && workingDirectory != null) {
            String path = workingDirectory.getRemote();
            if (!path.equals(workspace)) {
                if (hasWorkdir) {
                    args.add("--workdir", quoteExecArgument(path));
                } else {
                    shellWorkdir = path;
                }
                // The Docker exec process itself runs on the agent at the workspace, not at the
                // container-only working directory used by the nested command.
                starter.pwd(new FilePath(workingDirectory.getChannel(), workspace));
            }
        }
        if (!hasEnv) {
            args.add(container);
        }
        boolean[] envMasks = envArgs.toMaskArray();
        List<String> env = envArgs.toList();
        for (int i = 0; i < env.size(); i++) {
            args.add(env.get(i), envMasks[i]);
        }
        if (hasEnv) {
            args.add(container);
        }
        addExecCommand(args, starter, shellWorkdir);
        return launcher.launch(starter.cmds(args.toList()).masks(args.toMaskArray()));
    }

    protected String quoteExecArgument(String value) {
        return value;
    }

    protected void addExecCommand(ArgumentListBuilder args, Launcher.ProcStarter starter,
                                  @CheckForNull String shellWorkdir) {
        if (shellWorkdir != null) {
            String safePath = shellWorkdir.replace("'", "'\"'\"'");
            args.add("sh", "-c", "cd '" + safePath + "'; exec \"$@\"", "--");
        }
        addOriginalExecCommand(args, starter);
    }

    private static void addOriginalExecCommand(ArgumentListBuilder args, Launcher.ProcStarter starter) {
        List<String> commands = starter.cmds();
        boolean[] masks = starter.masks();
        for (int i = 0; i < commands.size(); i++) {
            args.add(commands.get(i), masks != null && i < masks.length && masks[i]);
        }
    }

    public List<String> listProcess(@NonNull EnvVars launchEnv, @NonNull String containerId) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, false, "top", containerId, "-eo", "pid,comm");
        if (result.getStatus() != 0) {
            throw new IOException(String.format("Failed to run top '%s'. Error: %s", containerId, result.getErr()));
        }
        List<String> processes = new ArrayList<>();
        try (Reader r = new StringReader(result.getOut());
             BufferedReader in = new BufferedReader(r)) {
            String line;
            in.readLine(); // ps header
            while ((line = in.readLine()) != null) {
                final StringTokenizer stringTokenizer = new StringTokenizer(line, " ");
                if (stringTokenizer.countTokens() < 2) {
                    throw new IOException("Unexpected `docker top` output : "+line);
                }
                stringTokenizer.nextToken(); // PID
                processes.add(stringTokenizer.nextToken()); // COMMAND
            }
        }
        return processes;
    }

    /**
     * Get the latest output of a container, for diagnostics.
     *
     * @param launchEnv Docker client launch environment.
     * @param containerId The container ID.
     * @return what the container printed to stdout, then to stderr; or {@code null} if {@code docker logs} failed
     */
    public @CheckForNull String logs(@NonNull EnvVars launchEnv, @NonNull String containerId) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "logs", "--tail", "100", containerId);
        if (result.getStatus() != 0) {
            return null;
        }
        if (result.getOut().isEmpty() || result.getErr().isEmpty()) {
            return result.getOut() + result.getErr();
        }
        return result.getOut() + "\n" + result.getErr();
    }

    /**
     * Stop a container.
     * 
     * <p>                              
     * Also removes ({@link #rm(EnvVars, String)}) the container if property
     * SKIP_RM_ON_STOP is unset or equals false.
     * 
     * @param launchEnv Docker client launch environment.
     * @param containerId The container ID.
     */
    public void stop(@NonNull EnvVars launchEnv, @NonNull String containerId) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, false, "stop", "-t", "1", containerId);
        if (result.getStatus() != 0) {
            if (isNoSuchContainer(result)) {
                LOGGER.log(Level.FINE, "container {0} is already gone", containerId);
                return;
            }
            throw new IOException(String.format("Failed to kill container '%s'. Error: %s", containerId, result.getErr()));
        }
        if (!SKIP_RM_ON_STOP) {
            rm(launchEnv, containerId);
        }
    }

    /**
     * Remove a container.
     * 
     * @param launchEnv Docker client launch environment.
     * @param containerId The container ID.
     */
    public void rm(@NonNull EnvVars launchEnv, @NonNull String containerId) throws IOException, InterruptedException {
        LaunchResult result;
        result = launch(launchEnv, false, "rm", "-f", "--volumes", containerId);
        if (result.getStatus() != 0) {
            if (isNoSuchContainer(result)) {
                LOGGER.log(Level.FINE, "container {0} is already gone", containerId);
                return;
            }
            throw new IOException(String.format("Failed to rm container '%s'. Error: %s", containerId, result.getErr()));
        }
    }

    /** Whether a failed {@code docker stop} or {@code docker rm} failed only because the container no longer exists, e.g. after {@code --rm}. */
    private static boolean isNoSuchContainer(@NonNull LaunchResult result) {
        return result.getErr().toLowerCase(Locale.ENGLISH).contains("no such container");
    }

    /**
     * Remove an image.
     *
     * @param launchEnv Docker client launch environment.
     * @param imageId The image id or name.
     */
    public void rmi(@NonNull EnvVars launchEnv, @NonNull String imageId) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, false, "rmi", "-f", imageId);
        if (result.getStatus() != 0) {
            throw new IOException(String.format("Failed to rmi image '%s'. Error: %s", imageId, result.getErr()));
        }
    }

    /**
     * Inspect a docker image/container.
     * @param launchEnv Docker client launch environment.
     * @param objectId The image/container ID.
     * @param fieldPath The data path of the data required e.g. {@code .NetworkSettings.IPAddress}.
     * @return The inspected field value. Null if the command failed
     */
    public @CheckForNull String inspect(@NonNull EnvVars launchEnv, @NonNull String objectId, @NonNull String fieldPath) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "inspect", "-f", String.format("{{%s}}", fieldPath), objectId);
        if (result.getStatus() == 0) {
            return result.getOut();
        } else {
            return null;
        }
    }
    
    /**
     * Inspect a docker image/container.
     * @param launchEnv Docker client launch environment.
     * @param objectId The image/container ID.
     * @param fieldPath The data path of the data required e.g. {@code .NetworkSettings.IPAddress}.
     * @return The inspected field value. May be an empty string
     * @throws IOException Execution error. Also fails if cannot retrieve the requested field from the request
     * @throws InterruptedException Interrupted
     * @since 1.1
     */
    public @NonNull String inspectRequiredField(@NonNull EnvVars launchEnv, @NonNull String objectId, 
            @NonNull String fieldPath) throws IOException, InterruptedException {
        final String fieldValue = inspect(launchEnv, objectId, fieldPath);
        if (fieldValue == null) {
            throw new IOException("Cannot retrieve " + fieldPath + " from 'docker inspect " + objectId + "'");
        }
        return fieldValue;
    }
    
    private @CheckForNull Date getCreatedDate(@NonNull EnvVars launchEnv, @NonNull String objectId) throws IOException, InterruptedException {
        String createdString = inspect(launchEnv, objectId, "json .Created");
        if (createdString == null) {
            return null;
        }
        String s = createdString.substring(1, createdString.length() - 1); // remove enclosing quotes
        try {
            return Date.from(OffsetDateTime.parse(s).toInstant());
        } catch (DateTimeParseException e) {
            throw new IOException(String.format("Error parsing created date '%s' for object '%s'.", s, objectId), e);
        }
    }

    /**
     * Get the docker version.
     *
     * @return The {@link VersionNumber} instance if the version string matches the expected format,
     * otherwise {@code null}.
     */
    public @CheckForNull VersionNumber version() throws IOException, InterruptedException {
        return version(new EnvVars());
    }

    /**
     * Get the docker version, launching docker with the given environment (e.g. {@code DOCKER_HOST}).
     *
     * @return The {@link VersionNumber} instance if the version string matches the expected format,
     * otherwise {@code null}.
     */
    public @CheckForNull VersionNumber version(@NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "--version");
        if (result.getStatus() == 0) {
            return parseVersionNumber(result.getOut());
        } else {
            return null;
        }
    }
    
    /**
     * Whether the docker executable is podman, e.g. through podman-docker.
     * Its version numbers are podman's own, so they say nothing about Docker features.
     */
    public boolean isPodman() throws IOException, InterruptedException {
        return isPodman(new EnvVars());
    }

    /**
     * Like {@link #isPodman()}, launching docker with the given environment.
     */
    public boolean isPodman(@NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "--version");
        return result.getStatus() == 0 && result.getOut().trim().startsWith("podman ");
    }

    private static final Pattern pattern = Pattern.compile("^(\\D+)(\\d+)\\.(\\d+)\\.(\\d+)(.*)");
    /**
     * Parse a Docker version string (e.g. "Docker version 1.5.0, build a8a31ef").
     * @param versionString The version string to parse.
     * @return The {@link VersionNumber} instance if the version string matched the
     * expected format, otherwise {@code null}.
     */
    protected static VersionNumber parseVersionNumber(@NonNull String versionString) {
        Matcher matcher = pattern.matcher(versionString.trim());
        if (matcher.matches()) {
            String major = matcher.group(2);
            String minor = matcher.group(3);
            String maint = matcher.group(4);
            return new VersionNumber(String.format("%s.%s.%s", major, minor, maint));
        } else {
            return null;
        }        
    }

    private LaunchResult launch(@NonNull EnvVars launchEnv, boolean quiet, @NonNull String... args) throws IOException, InterruptedException {
        return launch(launchEnv, quiet, null, args);
    }
    private LaunchResult launch(@NonNull EnvVars launchEnv, boolean quiet, FilePath pwd, @NonNull String... args) throws IOException, InterruptedException {
        return launch(launchEnv, quiet, pwd, new ArgumentListBuilder(args));
    }
    private LaunchResult launch(@NonNull EnvVars launchEnv, boolean quiet, FilePath pwd, @NonNull ArgumentListBuilder args) throws IOException, InterruptedException {
        // Prepend the docker command
        args.prepend(DockerTool.getExecutable(toolName, node, launcher.getListener(), launchEnv));

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.log(Level.FINE, "Executing docker command {0}", args.toString());
        }

        Launcher.ProcStarter procStarter = launcher.launch();

        if (pwd != null) {
            procStarter.pwd(pwd);
        }

        LaunchResult result = new LaunchResult();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        result.setStatus(procStarter.quiet(quiet).cmds(args).envs(launchEnv).stdout(out).stderr(err).start().joinWithTimeout(CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener()));
        final String charsetName = Charset.defaultCharset().name();
        result.setOut(out.toString(charsetName));
        result.setErr(err.toString(charsetName));
        return result;
    }

    private String executeCommand(String... command) throws IOException, InterruptedException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        launcher.launch().cmds(command).quiet(true).stdout(output).start().joinWithTimeout(CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener());
        return output.toString(Charset.defaultCharset()).trim();
    }

    /**
     * Who is executing this {@link DockerClient} instance.
     *
     * @return a {@link String} containing the <strong>uid:gid</strong>.
     */
    public String whoAmI() throws IOException, InterruptedException {
        if (!launcher.isUnix()) {
            // Windows does not support username
            return "";
        }

        String userId = executeCommand("id", "-u");
        String groupId = executeCommand("id", "-g");

        return String.format("%s:%s", userId, groupId);
    }

    /**
     * Whether the daemon runs rootless, asked through the same docker executable and environment as the other calls
     * (so {@code DOCKER_HOST} and tool installations are honored).
     * Rootless Docker lists {@code name=rootless} in its security options; podman reports it in its host info.
     * In both cases root in the container is the agent user on the host, so {@code -u uid:gid} would map to an unrelated
     * subordinate id that can't write the workspace (JENKINS-74995).
     */
    public boolean isRootless(@NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        if (!launcher.isUnix()) {
            return false;
        }
        if (isPodmanExecutable(launchEnv)) {
            LaunchResult result = launch(launchEnv, true, "info", "-f", "{{.Host.Security.Rootless}}");
            return result.getStatus() == 0 && result.getOut().trim().equals("true");
        }
        LaunchResult result = launch(launchEnv, true, "info", "-f", "{{json .SecurityOptions}}");
        return result.getStatus() == 0 && result.getOut().contains("name=rootless");
    }

    /**
     * Whether the docker executable is podman, using the given environment.
     */
    public boolean isPodmanExecutable(@NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "--version");
        return result.getStatus() == 0 && result.getOut().trim().startsWith("podman ");
    }

    private static final Pattern hostnameMount = Pattern.compile("(?<=/containers/)[a-z0-9]{64}(?=/hostname)|(?<=/containers/overlay-containers/)[a-z0-9]{64}(?=/userdata/hostname)");

    /**
     * Checks if this {@link DockerClient} instance is running inside a container and returns the id of the container
     * if so.
     *
     * @return an optional string containing the <strong>container id</strong>, or <strong>absent</strong> if
     * it isn't containerized.
     * @see <a href="http://stackoverflow.com/a/25729598/12916">Discussion</a>
     */
    public Optional<String> getContainerIdIfContainerized() throws IOException, InterruptedException {
        if (node == null) {
            return Optional.absent();
        }
        FilePath cgroupFile = node.createPath("/proc/self/cgroup");
        if (cgroupFile != null && cgroupFile.exists()) {
            Optional<String> containerId = ControlGroup.getContainerId(cgroupFile);
            if (containerId.isPresent()) {
                return containerId;
            }
        }
        // cgroup v2
        FilePath mountInfo = node.createPath("/proc/1/mountinfo");
        if (mountInfo != null && mountInfo.exists()) {
            try (InputStream is = mountInfo.read(); Reader r = new InputStreamReader(is, StandardCharsets.UTF_8); BufferedReader br = new BufferedReader(r)) {
                String line;
                while ((line = br.readLine()) != null) {
                    Matcher m = hostnameMount.matcher(line);
                    if (m.find()) {
                        return Optional.of(m.group());
                    }
                }
            }
        }
        return Optional.absent();
    }

    public ContainerRecord getContainerRecord(@NonNull EnvVars launchEnv, String containerId) throws IOException, InterruptedException {
        String host = inspectRequiredField(launchEnv, containerId, ".Config.Hostname");
        String containerName = inspectRequiredField(launchEnv, containerId, ".Name");
        Date created = getCreatedDate(launchEnv, containerId);
        String image = inspectRequiredField(launchEnv, containerId, ".Image");

        // TODO get tags and add for ContainerRecord
        return new ContainerRecord(host, containerId, image, containerName,
                (created != null ? created.getTime() : 0L), 
                Collections.<String,String>emptyMap());
    }

    /**
     * Inspect the mounts of a container.
     * These might have been declared {@code VOLUME}s, or mounts defined via {@code --volume}.
     * @param launchEnv Docker client launch environment.
     * @param containerID The container ID.
     * @return a list of filesystem paths inside the container
     * @throws IOException Execution error. Also fails if cannot retrieve the requested field from the request
     * @throws InterruptedException Interrupted
     */
    public List<String> getVolumes(@NonNull EnvVars launchEnv, String containerID) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, true, "inspect", "-f", "{{range.Mounts}}{{.Destination}}\n{{end}}", containerID);
        if (result.getStatus() != 0) {
            return Collections.emptyList();
        }

        String volumes = result.getOut();
        if (volumes.isEmpty()) {
            return Collections.emptyList();
        }
        return Arrays.asList(volumes.replace("\\", "/").split("\\n"));
    }
}
