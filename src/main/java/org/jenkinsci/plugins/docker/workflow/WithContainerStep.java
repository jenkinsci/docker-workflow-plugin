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
package org.jenkinsci.plugins.docker.workflow;

import com.google.common.base.Optional;
import com.google.inject.Inject;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.LauncherDecorator;
import hudson.Proc;
import hudson.Util;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.os.WindowsUtil;
import hudson.slaves.WorkspaceList;
import hudson.util.VersionNumber;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClientExecutable;
import org.jenkinsci.plugins.docker.workflow.client.DockerClient;
import org.jenkinsci.plugins.docker.workflow.client.WindowsDockerClient;
import org.jenkinsci.plugins.docker.workflow.declarative.DeclarativeDockerUtils;
import org.jenkinsci.plugins.docker.workflow.declarative.GlobalConfig;
import org.jenkinsci.plugins.workflow.steps.AbstractStepDescriptorImpl;
import org.jenkinsci.plugins.workflow.steps.AbstractStepExecutionImpl;
import org.jenkinsci.plugins.workflow.steps.AbstractStepImpl;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepContextParameter;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class WithContainerStep extends AbstractStepImpl {
    
    private static final Logger LOGGER = Logger.getLogger(WithContainerStep.class.getName());

    /** How long to keep checking for the expected command when the container starts with something else, e.g. an ENTRYPOINT script. */
    private static final int ENTRYPOINT_WAIT_SECONDS = 5;

    /**
     * Whether {@link Launcher#kill} stops the processes of an interrupted step in a Windows container, keeping the
     * container running (see {@code kill-windows.ps1}). Set to {@code false} to leave the processes running instead.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static boolean WINDOWS_KILL_PROCESSES = Boolean.parseBoolean(System.getProperty(WithContainerStep.class.getName() + ".WINDOWS_KILL_PROCESSES", "true"));

    /** Seconds to wait for each {@code docker} command run by {@link Launcher#kill} for a Windows container. */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static int WINDOWS_KILL_TIMEOUT = Integer.getInteger(WithContainerStep.class.getName() + ".WINDOWS_KILL_TIMEOUT", 10);

    /**
     * When Jenkins itself runs in a container, {@code inside} normally passes {@code --volumes-from} that container, which
     * shares all of its volumes. Set to {@code true} to only mount the workspace and its temporary directory instead.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static boolean DISABLE_VOLUMES_FROM = Boolean.getBoolean(WithContainerStep.class.getName() + ".DISABLE_VOLUMES_FROM");

    /**
     * Docker on Windows can't bind mount a directory on a drive other than {@code C:}, so a workspace on {@code D:} can't
     * be mounted on its own (JENKINS-74912). Set to {@code true} to mount the workspace's whole drive instead. Off by
     * default, since that exposes everything else on the drive to the container.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static boolean WINDOWS_MOUNT_WORKSPACE_DRIVE = Boolean.getBoolean(WithContainerStep.class.getName() + ".WINDOWS_MOUNT_WORKSPACE_DRIVE");

    /**
     * {@code inside} normally starts the container with {@code -u} set to the agent's {@code uid:gid}. Set to {@code true}
     * to start it as the image's own user instead, so its entrypoint can do setup that needs that user, and run each
     * step as the agent's {@code uid:gid} through {@code docker exec --user}. Linux containers only.
     */
    @SuppressFBWarnings(value="MS_SHOULD_BE_FINAL", justification="mutable for scripts")
    @Restricted(NoExternalUse.class)
    public static boolean EXEC_AS_AGENT_USER = Boolean.getBoolean(WithContainerStep.class.getName() + ".EXEC_AS_AGENT_USER");

    static final String WINDOWS_KILL_SCRIPT = "kill-windows.ps1";

    /** Shells tried, in order, to run {@link #WINDOWS_KILL_SCRIPT}: Windows PowerShell, then PowerShell 7 (e.g. nanoserver). */
    static final List<String> WINDOWS_KILL_SHELLS = List.of("powershell", "pwsh");
    /** Exit status of {@code docker exec} when the executable is not in the container; the script itself exits 0 or 2. */
    static final int SHELL_NOT_FOUND = 127;

    /** Variables which tell the docker CLI which daemon to talk to, such as those set by {@code withDockerServer}. */
    static final List<String> DOCKER_CLIENT_VARIABLES = List.of("DOCKER_HOST", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH", "DOCKER_CONTEXT");

    private final @NonNull String image;
    private String args;
    private String toolName;

    @DataBoundConstructor public WithContainerStep(@NonNull String image) {
        this.image = image;
    }

    @NonNull
    public String getImage() {
        return image;
    }

    @DataBoundSetter
    public void setArgs(String args) {
        this.args = Util.fixEmpty(args);
    }

    public String getArgs() {
        return args;
    }

    public String getToolName() {
        return toolName;
    }

    @DataBoundSetter public void setToolName(String toolName) {
        this.toolName = Util.fixEmpty(toolName);
    }

    static void destroy(String container, @NonNull Launcher launcher, Node node, EnvVars launcherEnv, String toolName, @CheckForNull ContainerClient containerClient) throws Exception { // package-private for WithContainerStepDecoratorTest
        new DockerClient(launcher, node, toolName, containerClient).stop(launcherEnv, container);
    }

    static boolean isNerdctl(@CheckForNull ContainerClient containerClient, @CheckForNull String toolName) {
        return containerClient == ContainerClient.NERDCTL && Util.fixEmptyAndTrim(toolName) == null;
    }

    /**
     * Checks Docker's minimum version thresholds unless an explicit {@code nerdctl} client is active
     * (without a named {@code DockerTool}), because {@code nerdctl} numbers its own versions independently.
     */
    static void checkDockerVersion(
            @CheckForNull VersionNumber dockerVersion,
            boolean isUnix,
            @NonNull TaskListener listener,
            @CheckForNull ContainerClient containerClient,
            @CheckForNull String toolName) throws AbortException {
        if (isNerdctl(containerClient, toolName)) {
            return;
        }
        if (dockerVersion != null) {
            if (dockerVersion.isOlderThan(new VersionNumber("1.7"))) {
                throw new AbortException("The docker version is less than v1.7. Pipeline functions requiring 'docker exec' (e.g. 'docker.inside') or SELinux labeling will not work.");
            } else if (dockerVersion.isOlderThan(new VersionNumber("1.8"))) {
                listener.error("The docker version is less than v1.8. Running a 'docker.inside' from inside a container will not work.");
            } else if (dockerVersion.isOlderThan(new VersionNumber("1.13"))) {
                if (!isUnix) {
                    throw new AbortException("The docker version is less than v1.13. Running a 'docker.inside' from inside a Windows container will not work.");
                }
            }
        } else {
            listener.error("Failed to parse docker version. Please note there is a minimum docker version requirement of v1.7.");
        }
    }

    private static String workspaceSeparator() {
        return System.getProperty(WorkspaceList.class.getName(), "@");
    }

    /**
     * Where {@link #WINDOWS_KILL_SCRIPT} is written: the workspace's {@code @tmp} sibling, which is mounted in the container.
     * Not {@code ws + "@tmp"}: on Windows the workspace path ends with a slash (see {@code Execution.getPath}).
     */
    static @CheckForNull FilePath windowsKillDirectory(FilePath workspace) {
        FilePath tmp = WorkspaceList.tempDir(workspace);
        return tmp == null ? null : tmp.child("docker-workflow");
    }

    /** The {@code docker exec} command running {@link #WINDOWS_KILL_SCRIPT} in a Windows container. */
    static List<String> windowsKillCommand(String executable, String container, String shell, String script, String cookie, String separator) {
        return List.of(executable, "exec", container,
                shell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script,
                "-Cookie", cookie, "-Separator", separator);
    }

    static String windowsKillScript() throws IOException {
        try (InputStream in = WithContainerStep.class.getResourceAsStream("WithContainerStep/" + WINDOWS_KILL_SCRIPT)) {
            if (in == null) {
                throw new IOException("missing resource " + WINDOWS_KILL_SCRIPT);
            }
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    // TODO switch to GeneralNonBlockingStepExecution
    public static class Execution extends AbstractStepExecutionImpl {
        private static final long serialVersionUID = 1;
        @Inject(optional=true) private transient WithContainerStep step;
        @StepContextParameter private transient Launcher launcher;
        @StepContextParameter private transient TaskListener listener;
        @StepContextParameter private transient FilePath workspace;
        @StepContextParameter private transient EnvVars env;
        @StepContextParameter private transient Computer computer;
        @StepContextParameter private transient Node node;
        @SuppressWarnings("rawtypes") // TODO not compiling on cloudbees.ci
        @StepContextParameter private transient Run run;
        private String container;
        private String toolName;
        /** Null when resuming a build serialized before client selection existed. */
        private @CheckForNull ContainerClient containerClient;

        public Execution() {
        }

        @Override public boolean start() throws Exception {
            EnvVars envReduced = new EnvVars(env);
            EnvVars envHost = computer.getEnvironment();
            envReduced.entrySet().removeAll(envHost.entrySet());

            // Remove PATH during cat.
            envReduced.remove("PATH");
            envReduced.remove("");

            LOGGER.log(Level.FINE, "reduced environment: {0}", envReduced);
            workspace.mkdirs(); // otherwise it may be owned by root when created for -v
            String ws = getPath(workspace);
            toolName = step.toolName;
            containerClient = GlobalConfig.currentContainerClient();
            DockerClient dockerClient = launcher.isUnix()
                ? new DockerClient(launcher, node, toolName, containerClient)
                : new WindowsDockerClient(launcher, node, toolName, containerClient);

            VersionNumber dockerVersion = dockerClient.version(env);
            checkDockerVersion(dockerVersion, launcher.isUnix(), listener, containerClient, toolName);

            FilePath tempDir = tempDir(workspace);
            tempDir.mkdirs();
            String tmp = getPath(tempDir);

            Map<String, String> volumes = new LinkedHashMap<String, String>();
            Collection<String> volumesFromContainers = new LinkedHashSet<String>();
            Optional<String> containerId = dockerClient.getContainerIdIfContainerized();
            if (containerId.isPresent() && !DISABLE_VOLUMES_FROM) {
                listener.getLogger().println(node.getDisplayName() + " seems to be running inside container " + containerId.get());
                final Collection<String> mountedVolumes = dockerClient.getVolumes(env, containerId.get());
                final String[] dirs = {ws, tmp};
                for (String dir : dirs) {
                    // check if there is any volume which contains the directory
                    boolean found = false;
                    for (String vol : mountedVolumes) {
                        boolean dirStartsWithVol = launcher.isUnix()
                            ? dir.startsWith(vol) // Linux
                            : dir.toLowerCase().startsWith(vol.toLowerCase()); // Windows

                        if (dirStartsWithVol) {
                            volumesFromContainers.add(containerId.get());
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        listener.getLogger().println("but " + dir + " could not be found among " + mountedVolumes);
                        volumes.put(dir, dir);
                    }
                }
            } else {
                if (containerId.isPresent()) {
                    listener.getLogger().println(node.getDisplayName() + " seems to be running inside container " + containerId.get() + ", but --volumes-from is disabled, so only the workspace is mounted");
                } else {
                    listener.getLogger().println(node.getDisplayName() + " does not seem to be running inside a container");
                }

                char wsDrive = launcher.isUnix() || ws.length() < 2 || ws.charAt(1) != ':' ? 'C' : Character.toUpperCase(ws.charAt(0));
                if (wsDrive != 'C' && WINDOWS_MOUNT_WORKSPACE_DRIVE) {
                    listener.getLogger().println("Workspace is on drive " + wsDrive + ":, mounting the whole drive");
                    // JENKINS-74912 Docker for Windows does not support mounting non-root non-C volumes.
                    // Target mount must not end with '/'. Note tmp will be on the same drive.
                    volumes.put(wsDrive + ":/", wsDrive + ":");
                } else {
                    if (wsDrive != 'C') {
                        listener.getLogger().println("Workspace is on drive " + wsDrive + ":, which Docker may not be able to mount; set "
                            + WithContainerStep.class.getName() + ".WINDOWS_MOUNT_WORKSPACE_DRIVE=true to mount the whole drive instead");
                    }
                    volumes.put(ws, ws);
                    volumes.put(tmp, tmp);
                }
            }

            String[] command = launcher.isUnix() ? DockerClient.getUnixCommand(envHost, "cat") : new String[] {"cmd.exe"};
            // docker top lists process names, not full command lines
            String expectedProcess = DockerClient.processName(command[0]);
            // Look the user up before starting the container, so a failure here leaves nothing to clean up.
            String whoAmI = dockerClient.whoAmI();
            String args = (DeclarativeDockerUtils.additionalRunArgsFor(run) + " " + Util.fixNull(step.args)).trim();
            if (dockerClient.isRootless(env)) {
                // Root in a rootless container is the agent user on the host, so don't map to the agent's uid:gid.
                listener.getLogger().println("Docker daemon runs rootless, so not passing -u " + whoAmI);
                whoAmI = "";
                if (dockerClient.isPodmanExecutable(env) && !args.contains("--userns")) {
                    args = args.isEmpty() ? "--userns=keep-id" : "--userns=keep-id " + args;
                }
            }
            // Opt-in: the container runs as the image's own user, so its entrypoint can do setup that needs it,
            // and the steps run as the agent user through docker exec --user instead.
            String execUser = EXEC_AS_AGENT_USER && launcher.isUnix() ? whoAmI : null;
            container = dockerClient.run(env, step.image, args, ws, volumes, volumesFromContainers, envReduced, execUser != null ? "" : whoAmI, /* expected to hang until killed */ command);
            List<String> ps;
            try {
                ps = dockerClient.listProcess(env, container);
                // An ENTRYPOINT that does some setup before `exec "$@"` may not have reached the command yet (JENKINS-54389).
                for (int i = 0; i < ENTRYPOINT_WAIT_SECONDS && !ps.contains(expectedProcess); i++) {
                    Thread.sleep(1000);
                    ps = dockerClient.listProcess(env, container);
                }
            } catch (IOException x) {
                printLogs(dockerClient, container);
                throw x;
            }
            if (!ps.contains(expectedProcess)) {
                printLogs(dockerClient, container);
                listener.error(
                    "The container started but didn't run the expected command. " +
                        "Please double check your ENTRYPOINT does execute the command passed as docker run argument, " +
                        "as required by official docker images (see https://github.com/docker-library/official-images#consistency for entrypoint consistency requirements).\n" +
                        "Alternatively you can force image entrypoint to be disabled by adding option `--entrypoint=''`.");
            }

            ImageAction.add(step.image, run);
            getContext().newBodyInvoker().
                    withContext(BodyInvoker.mergeLauncherDecorators(getContext().get(LauncherDecorator.class), new Decorator(container, envHost, ws, toolName, dockerVersion, dockerClient.isPodman(env), dockerClientEnv(env), execUser, containerClient))).
                    withCallback(new Callback(container, toolName, containerClient)).
                    start();
            return false;
        }

        private static EnvVars dockerClientEnv(EnvVars env) {
            EnvVars dockerEnv = new EnvVars();
            for (String key : DOCKER_CLIENT_VARIABLES) {
                String value = env.get(key);
                if (value != null) {
                    dockerEnv.put(key, value);
                }
            }
            return dockerEnv;
        }

        /** Best effort: shows why a container did not start as expected, e.g. an error from its ENTRYPOINT. */
        private void printLogs(DockerClient dockerClient, String id) throws InterruptedException {
            try {
                String logs = dockerClient.logs(env, id);
                if (logs != null && !logs.isEmpty()) {
                    listener.getLogger().println("Output of container " + id + ":");
                    listener.getLogger().println(logs);
                }
            } catch (IOException x) {
                LOGGER.log(Level.FINE, "could not get the logs of container " + id, x);
            }
        }

        private String getPath(FilePath filePath)
            throws IOException, InterruptedException {
            if (launcher.isUnix()) {
                return filePath.getRemote();
            } else {
                return filePath.toURI().getPath().substring(1).replace("\\", "/");
            }
        }

        // TODO use 1.652 use WorkspaceList.tempDir
        private static FilePath tempDir(FilePath ws) {
            return ws.sibling(ws.getName() + workspaceSeparator() + "tmp");
        }

        @Override public void stop(@NonNull Throwable cause) throws Exception {
            if (container != null) {
                LOGGER.log(Level.FINE, "stopping container " + container, cause);
                destroy(container, launcher, getContext().get(Node.class), env, toolName, containerClient);
            }
        }

    }

    static class Decorator extends LauncherDecorator implements Serializable { // package-private for WithContainerStepDecoratorTest

        private static final long serialVersionUID = 1;
        private final String container;
        private final String[] envHost;
        private final String ws;
        private final @CheckForNull String toolName;
        private final boolean hasEnv;
        private final boolean hasWorkdir;
        /** Null when loading an old serialized Decorator. */
        private final @CheckForNull String[] dockerEnv;
        /** The {@code uid:gid} steps are run as through {@code docker exec --user}; null or empty to leave it to the container. */
        private final @CheckForNull String user;
        /** Null when loading an old serialized Decorator. */
        private final @CheckForNull ContainerClient containerClient;

        Decorator(String container, EnvVars envHost, String ws, @CheckForNull String toolName, VersionNumber dockerVersion, boolean podman) {
            this(container, envHost, ws, toolName, dockerVersion, podman, new EnvVars());
        }

        Decorator(String container, EnvVars envHost, String ws, @CheckForNull String toolName, VersionNumber dockerVersion, boolean podman, EnvVars dockerEnv) {
            this(container, envHost, ws, toolName, dockerVersion, podman, dockerEnv, null);
        }

        Decorator(String container, EnvVars envHost, String ws, @CheckForNull String toolName, VersionNumber dockerVersion, boolean podman, EnvVars dockerEnv, @CheckForNull String user) {
            this(container, envHost, ws, toolName, dockerVersion, podman, dockerEnv, user, ContainerClient.DOCKER);
        }

        Decorator(String container, EnvVars envHost, String ws, @CheckForNull String toolName, VersionNumber dockerVersion, boolean podman, EnvVars dockerEnv, @CheckForNull String user, @CheckForNull ContainerClient containerClient) {
            this.container = container;
            this.user = user;
            this.containerClient = containerClient;
            this.envHost = Util.mapToEnv(envHost);
            this.dockerEnv = Util.mapToEnv(dockerEnv);
            this.ws = ws;
            this.toolName = toolName;
            if (podman) { // dockerVersion is podman's own: exec has --env since its first release, --workdir since 1.0.0
                this.hasEnv = true;
                this.hasWorkdir = dockerVersion != null && dockerVersion.compareTo(new VersionNumber("1.0.0")) >= 0;
            } else if (isNerdctl(containerClient, toolName)) { // nerdctl numbers its own versions; exec supports --env and --workdir
                this.hasEnv = true;
                this.hasWorkdir = true;
            } else {
                this.hasEnv = dockerVersion != null && dockerVersion.compareTo(new VersionNumber("1.13.0")) >= 0;
                this.hasWorkdir = dockerVersion != null && dockerVersion.compareTo(new VersionNumber("17.12")) >= 0;
            }
        }

        @NonNull
        @Override public Launcher decorate(@NonNull final Launcher launcher, @NonNull final Node node) {
            return new Launcher.DecoratedLauncher(launcher) {
                @Override public Proc launch(Launcher.ProcStarter starter) throws IOException {
                    String executable;
                    try {
                        executable = getExecutable();
                    } catch (InterruptedException x) {
                        throw new IOException(x);
                    }
                    List<String> prefix = new ArrayList<>(Arrays.asList(executable, "exec"));
                    List<Boolean> masksPrefixList = new ArrayList<>(Arrays.asList(false, false));
                    if (user != null && !user.isEmpty()) {
                        prefix.add("--user");
                        masksPrefixList.add(false);
                        prefix.add(user);
                        masksPrefixList.add(false);
                    }
                    // Without --workdir a Windows command is run as `cmd /c cd /d "dir" && ...`.
                    List<String> windowsCd = null;
                    if (ws != null) {
                        FilePath cwd = starter.pwd();
                        if (cwd != null) {
                            String path = cwd.getRemote();
                            if (!path.equals(ws)) {
                                if (hasWorkdir) {
                                    prefix.add("--workdir");
                                    masksPrefixList.add(false);
                                    if (super.isUnix()) {
                                        prefix.add(path);
                                    } else {
                                        prefix.add(WindowsUtil.quoteArgument(path));
                                    }
                                    masksPrefixList.add(false);
                                } else {
                                    if (super.isUnix()) {
                                        String safePath = path.replace("'", "'\"'\"'");
                                        starter.cmds().addAll(0, Arrays.asList("sh", "-c", "cd '" + safePath + "'; exec \"$@\"", "--"));
                                        boolean[] m = starter.masks();
                                        if (m != null) { // keep the caller's masks lined up with its own arguments
                                            boolean[] shifted = new boolean[m.length + 4];
                                            System.arraycopy(m, 0, shifted, 4, m.length);
                                            starter.masks(shifted);
                                        }
                                    } else {
                                        windowsCd = Arrays.asList("cd", "/d", "\"" + path + "\"", "&&");
                                    }
                                }
                                // Both reach path in the container; docker exec itself runs on the host, where it may not exist.
                                starter.pwd(new FilePath(cwd.getChannel(), ws));
                            }
                        }
                    } // otherwise we are loading an old serialized Decorator
                    Set<String> envReduced = new TreeSet<String>(Arrays.asList(starter.envs()));
                    envReduced.removeAll(Arrays.asList(envHost));

                    // Remove PATH or invalid variable (empty name, e.g. "=build") during `exec` as well.
                    Iterator<String> it = envReduced.iterator();
                    while (it.hasNext()) {
                        final String envVar = it.next();
                        if (envVar.startsWith("PATH=") || envVar.trim().startsWith("=")) {
                            it.remove();
                        }
                    }
                    LOGGER.log(Level.FINE, "(exec) reduced environment: {0}", envReduced);
                    if (hasEnv) {
                        for (String e : envReduced) {
                            prefix.add("--env");
                            masksPrefixList.add(false);
                            if (super.isUnix()) {
                                prefix.add(e);
                            } else {
                                prefix.add(WindowsUtil.quoteArgument(e));
                            }
                            masksPrefixList.add(true);
                        }
                        prefix.add(container);
                        masksPrefixList.add(false);
                    } else {
                        prefix.add(container);
                        masksPrefixList.add(false);
                        prefix.add("env");
                        masksPrefixList.add(false);
                        if (super.isUnix()) {
                            prefix.addAll(envReduced);
                        } else {
                            prefix.addAll(envReduced.stream()
                                                    .map(v -> WindowsUtil.quoteArgument(v))
                                                    .collect(Collectors.toList()));
                        }
                        masksPrefixList.addAll(envReduced.stream()
                                                         .map(v -> true)
                                                         .collect(Collectors.toList()));
                    }

                    List<String> original = starter.cmds();
                    boolean[] originalMasks = starter.masks();
                    if (originalMasks == null) {
                        originalMasks = new boolean[original.size()];
                    }

                    List<String> cmds = new ArrayList<>(prefix);
                    List<Boolean> cmdMasks = new ArrayList<>(masksPrefixList);
                    int rest = 0;
                    if (!super.isUnix() && original.size() >= 3 && "cmd".equals(original.get(0)) && "/c".equalsIgnoreCase(original.get(1))) {
                        // JENKINS-75102 Docker exec on Windows processes character escaping differently.
                        // Modify launch to work with special characters in a way that docker exec can handle.
                        cmds.addAll(original.subList(0, 2));
                        cmdMasks.add(originalMasks.length > 0 && originalMasks[0]);
                        cmdMasks.add(originalMasks.length > 1 && originalMasks[1]);
                        if (windowsCd != null) {
                            cmds.addAll(windowsCd);
                            windowsCd.forEach(c -> cmdMasks.add(false));
                        }
                        cmds.add("call");
                        cmdMasks.add(false);
                        for (int i = 2; i < original.size(); i++) {
                            cmds.add(original.get(i).replaceAll("\"\"(.*)\"\"", "\"$1\""));
                            cmdMasks.add(i < originalMasks.length && originalMasks[i]);
                        }
                        rest = original.size();
                    } else if (windowsCd != null) {
                        cmds.addAll(Arrays.asList("cmd", "/c"));
                        cmds.addAll(windowsCd);
                        for (int i = 0; i < 2 + windowsCd.size(); i++) {
                            cmdMasks.add(false);
                        }
                    }
                    for (int i = rest; i < original.size(); i++) {
                        cmds.add(original.get(i));
                        cmdMasks.add(i < originalMasks.length && originalMasks[i]);
                    }
                    starter.cmds(cmds);

                    boolean[] masks = new boolean[cmdMasks.size()];
                    for (int i = 0; i < masks.length; i++) {
                        masks[i] = cmdMasks.get(i);
                    }
                    starter.masks(masks);

                    // Steps such as sshagent launch without the build environment, which docker exec still needs to reach the right daemon.
                    if (dockerEnv != null && dockerEnv.length > 0) {
                        List<String> envs = new ArrayList<>(Arrays.asList(starter.envs()));
                        for (String pair : dockerEnv) {
                            String key = pair.substring(0, pair.indexOf('=') + 1);
                            if (envs.stream().noneMatch(e -> e.startsWith(key))) {
                                envs.add(pair);
                            }
                        }
                        starter.envs(envs.toArray(new String[0]));
                    }

                    return super.launch(starter);
                }
                @Override public void kill(Map<String,String> modelEnvVars) throws IOException, InterruptedException {
                    if (!super.isUnix()) {
                        killWindows(modelEnvVars);
                        return;
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    String executable = getExecutable();
                    // For this code to be able to successfully kill processes:
                    // 1: The image must contain `ps`, which notably excludes slim variants of Debian.
                    // 2. The version of `ps` being used must support `-o command`. Busybox does not (so no Alpine!).
                    //    `-o args` seems to be a more portable equivalent, but even then, see JENKINS-52881.
                    // 3. The version of `ps` being used must support the `e` output modifier to include environment
                    //    variables in the command's output. Otherwise, the output only includes `jsc=<cookie here>` and
                    //    `JENKINS_SERVER_COOKIE=$jsc`, but the output must include `JENKINS_SERVER_COOKIE=<cookie here>
                    //    for this code to work.
                    // In practice, this means that this code only works with images that include procps.
                    if (getInner().launch().cmds(executable, "exec", container, "ps", "-A", "-o", "pid,command", "e").envs(dockerEnv()).stdout(baos).quiet(true).start().joinWithTimeout(DockerClient.CLIENT_TIMEOUT, TimeUnit.SECONDS, listener) != 0) {
                        throw new IOException("failed to run ps");
                    }
                    List<String> pids = new ArrayList<String>();
                    LINE: for (String line : baos.toString(Charset.defaultCharset().name()).split("\n")) {
                        for (Map.Entry<String,String> entry : modelEnvVars.entrySet()) {
                            // TODO this is imprecise: false positive when argv happens to match KEY=value even if environment does not. Cf. trick in BourneShellScript.
                            if (!line.contains(entry.getKey() + "=" + entry.getValue())) {
                                continue LINE;
                            }
                        }
                        line = line.trim();
                        int spc = line.indexOf(' ');
                        if (spc == -1) {
                            continue;
                        }
                        pids.add(line.substring(0, spc));
                    }
                    LOGGER.log(Level.FINE, "killing {0}", pids);
                    if (!pids.isEmpty()) {
                        List<String> cmds = new ArrayList<>(Arrays.asList(executable, "exec", container, "kill"));
                        cmds.addAll(pids);
                        if (getInner().launch().cmds(cmds).envs(dockerEnv()).quiet(true).start().joinWithTimeout(DockerClient.CLIENT_TIMEOUT, TimeUnit.SECONDS, listener) != 0) {
                            throw new IOException("failed to run kill");
                        }
                    }
                }
                /**
                 * Windows counterpart of the {@code ps}/{@code kill} code above, which cannot work in Windows containers.
                 * Never throws {@link IOException}: an exception here would be attached to the interruption of the step
                 * (JENKINS-75636), and the step must still be able to end.
                 */
                private void killWindows(Map<String,String> modelEnvVars) throws InterruptedException {
                    String cookie = modelEnvVars.get("JENKINS_SERVER_COOKIE");
                    if (cookie == null || ws == null) {
                        LOGGER.log(Level.FINE, "not killing processes matching {0} in {1}", new Object[] {modelEnvVars, container});
                        return;
                    }
                    if (!WINDOWS_KILL_PROCESSES) {
                        LOGGER.log(Level.FINE, "not killing processes in {0}, disabled", container);
                        return;
                    }
                    try {
                        killWindowsProcesses(cookie);
                    } catch (IOException | RuntimeException x) {
                        LOGGER.log(Level.WARNING, "failed to stop the processes of a step in container " + container, x);
                        listener.getLogger().println("Could not stop the processes of the step in container " + container + ": " + x.getMessage());
                    }
                }
                /**
                 * Kills the processes of the step but not durable-task's wrapper, so the step ends normally and
                 * the container stays usable. The script is written to the workspace's temporary directory,
                 * which is mounted in the container at the same path.
                 */
                private void killWindowsProcesses(String cookie) throws IOException, InterruptedException {
                    FilePath workspace = node.createPath(ws);
                    if (workspace == null) {
                        throw new IOException(node.getDisplayName() + " is offline");
                    }
                    FilePath dir = windowsKillDirectory(workspace);
                    if (dir == null) {
                        throw new IOException("no temporary directory for " + ws);
                    }
                    dir.mkdirs();
                    // A file per call: with parallel branches in one container, several kills can run at once.
                    FilePath script = dir.createTextTempFile("kill-windows", ".ps1", windowsKillScript());
                    try {
                        runWindowsKillScript(script.getRemote(), cookie);
                    } finally {
                        try {
                            script.delete();
                        } catch (IOException x) {
                            LOGGER.log(Level.FINE, "could not delete " + script, x);
                        }
                    }
                }
                private void runWindowsKillScript(String script, String cookie) throws IOException, InterruptedException {
                    String executable = getExecutable();
                    List<String> failures = new ArrayList<>();
                    for (String shell : WINDOWS_KILL_SHELLS) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        int status = getInner().launch().cmds(windowsKillCommand(executable, container, shell, script, cookie, workspaceSeparator())).envs(dockerEnv()).stdout(out).stderr(out).quiet(true).start().joinWithTimeout(WINDOWS_KILL_TIMEOUT, TimeUnit.SECONDS, listener);
                        String output = out.toString(Charset.defaultCharset()).trim();
                        if (status == 0) {
                            LOGGER.log(Level.FINE, "killed processes in {0} using {1}:\n{2}", new Object[] {container, shell, output});
                            return;
                        }
                        failures.add(shell + " exited with " + status + ": " + output);
                        if (status != SHELL_NOT_FOUND) {
                            // The shell ran (or docker exec failed or timed out): another shell would not help.
                            throw new IOException(String.join("; ", failures));
                        }
                    }
                    throw new IOException("the image needs powershell.exe or pwsh.exe to stop the processes of an interrupted step (" + String.join("; ", failures) + ")");
                }
                private String[] dockerEnv() {
                    return dockerEnv != null ? dockerEnv : new String[0];
                }
                private String getExecutable() throws IOException, InterruptedException {
                    EnvVars env = new EnvVars();
                    for (String pair : envHost) {
                        env.addLine(pair);
                    }
                    return ContainerClientExecutable.resolve(containerClient, toolName, node, getListener(), env);
                }
            };
        }

    }

    private static class Callback extends BodyExecutionCallback.TailCall {

        private static final long serialVersionUID = 1;
        private final String container;
        private final String toolName;
        /** Null when resuming a build serialized before client selection existed. */
        private final @CheckForNull ContainerClient containerClient;

        Callback(String container, String toolName, @CheckForNull ContainerClient containerClient) {
            this.container = container;
            this.toolName = toolName;
            this.containerClient = containerClient;
        }

        @Override protected void finished(StepContext context) throws Exception {
            Launcher launcher = context.get(Launcher.class);
            if (launcher != null) {
                destroy(container, launcher, context.get(Node.class), context.get(EnvVars.class), toolName, containerClient);
            }
        }

    }

    @Extension public static class DescriptorImpl extends AbstractStepDescriptorImpl {

        public DescriptorImpl() {
            super(Execution.class);
        }

        @Override public String getFunctionName() {
            return "withDockerContainer";
        }

        @NonNull
        @Override public String getDisplayName() {
            return "Run build steps inside a Docker container";
        }

        @Override public boolean takesImplicitBlockArgument() {
            return true;
        }

        @Override public boolean isAdvanced() {
            return true;
        }

    }

}
