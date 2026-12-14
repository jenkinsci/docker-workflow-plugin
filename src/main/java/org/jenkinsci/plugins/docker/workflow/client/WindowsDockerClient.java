package org.jenkinsci.plugins.docker.workflow.client;

import com.google.common.base.Optional;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.Node;
import hudson.os.WindowsUtil;
import hudson.util.ArgumentListBuilder;

import java.io.*;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public class WindowsDockerClient extends DockerClient {
    private static final Logger LOGGER = Logger.getLogger(WindowsDockerClient.class.getName());

    private final Launcher launcher;
    private final Node node;

    public WindowsDockerClient(@NonNull Launcher launcher, @CheckForNull Node node, @CheckForNull String toolName) {
        super(launcher, node, toolName);
        this.launcher = launcher;
        this.node = node;
    }

    @Override
    public String run(@NonNull EnvVars launchEnv, @NonNull String image, @CheckForNull String args, @CheckForNull String workdir, @NonNull Map<String, String> volumes, @NonNull Collection<String> volumesFromContainers, @NonNull EnvVars containerEnv, @NonNull String user, @NonNull String... command) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder("docker", "run", "-d", "-t");
        List<String> options = args == null ? Collections.emptyList() : new ArgumentListBuilder().addTokenized(args).toList();

        if (workdir != null) {
            argb.add("-w", workdir);
        }
        for (Map.Entry<String, String> volume : volumes.entrySet()) {
            argb.add("-v", volume.getKey() + ":" + volume.getValue());
        }
        for (String containerId : volumesFromContainers) {
            argb.add("--volumes-from", containerId);
        }
        List<String> environment = new ArrayList<>();
        containerEnv.forEach((name, value) -> environment.add(name + "=" + value));
        WindowsEnvFile.Prepared envFile = WindowsEnvFile.prepare(launcher, environment, options);
        Exception launchFailure = null;
        LaunchResult result;
        try {
            envFile.addArguments(argb);
            // Last, so that user options can override the options above, e.g. -w or -e.
            argb.add(options);
            argb.add(image).add(command);
            result = launch(launchEnv, false, null, argb);
        } catch (IOException e) {
            launchFailure = e;
            throw envFile.sanitizeLaunchFailure(e);
        } catch (InterruptedException e) {
            launchFailure = e;
            throw e;
        } catch (RuntimeException e) {
            launchFailure = e;
            throw e;
        } finally {
            envFile.finishLaunch(null, launchFailure);
        }
        if (result.getStatus() == 0) {
            return result.getOut();
        }
        throw new IOException(String.format("Failed to run image '%s'. Error: %s", image,
                envFile.sanitizeDiagnostic(result.getErr())));
    }

    @Override
    public Proc exec(Launcher.ProcStarter starter, String executable, String container, @CheckForNull String workspace,
                     boolean hasWorkdir, boolean hasEnv, Collection<String> environment) throws IOException {
        if (!hasEnv) {
            return super.exec(starter, executable, container, workspace, hasWorkdir, false, environment);
        }
        WindowsEnvFile.Prepared envFile;
        try {
            envFile = WindowsEnvFile.prepare(launcher, environment, List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while preparing the Docker environment.", e);
        }
        Proc proc = null;
        Exception launchFailure = null;
        try {
            ArgumentListBuilder envArgs = new ArgumentListBuilder();
            envFile.addArguments(envArgs);
            proc = execWithEnvironment(starter, executable, container, workspace, hasWorkdir, true, envArgs);
            return proc;
        } catch (IOException e) {
            launchFailure = e;
            throw envFile.sanitizeLaunchFailure(e);
        } catch (RuntimeException e) {
            launchFailure = e;
            throw e;
        } finally {
            envFile.finishLaunch(proc, launchFailure);
        }
    }

    @Override
    protected String quoteExecArgument(String value) {
        return WindowsUtil.quoteArgument(value);
    }

    @Override
    protected void addExecCommand(ArgumentListBuilder args, Launcher.ProcStarter starter,
                                  @CheckForNull String shellWorkdir) {
        List<String> commands = starter.cmds();
        boolean batch = commands.size() >= 3 && "cmd".equals(commands.get(0))
                && "/c".equalsIgnoreCase(commands.get(1));
        if (!batch && shellWorkdir == null) {
            super.addExecCommand(args, starter, null);
            return;
        }
        boolean[] masks = starter.masks();
        int start = 0;
        if (batch) {
            for (; start < 2; start++) {
                args.add(commands.get(start), masks != null && start < masks.length && masks[start]);
            }
        } else {
            args.add("cmd", "/c");
        }
        if (shellWorkdir != null) {
            args.add("cd", "/d", "\"" + shellWorkdir + "\"", "&&");
        }
        if (batch) {
            args.add("call");
        }
        // JENKINS-75102: Docker exec requires different escaping for Windows batch commands.
        for (int i = start; i < commands.size(); i++) {
            String command = commands.get(i);
            args.add(batch ? command.replaceAll("\"\"(.*)\"\"", "\"$1\"") : command,
                    masks != null && i < masks.length && masks[i]);
        }
    }

    @Override
    public List<String> listProcess(@NonNull EnvVars launchEnv, @NonNull String containerId) throws IOException, InterruptedException {
        LaunchResult result = launch(launchEnv, false, null, "docker", "top", containerId);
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
                if (stringTokenizer.countTokens() < 1) {
                    throw new IOException("Unexpected `docker top` output : "+line);
                }

                processes.add(stringTokenizer.nextToken()); // COMMAND
            }
        }
        return processes;
    }

    @Override
    public Optional<String> getContainerIdIfContainerized() throws IOException, InterruptedException {
        if (node == null ||
            launch(new EnvVars(), true, null, "sc.exe", "query", "cexecsvc").getStatus() != 0) {
            return Optional.absent();
        }

        LaunchResult getComputerName = launch(new EnvVars(), true, null, "hostname");
        if(getComputerName.getStatus() != 0) {
            throw new IOException("Failed to get hostname.");
        }

        String shortID = getComputerName.getOut().toLowerCase();
        LaunchResult getLongIdResult = launch(new EnvVars(), true, null, "docker", "inspect", shortID, "--format={{.Id}}");
        if(getLongIdResult.getStatus() != 0) {
            LOGGER.log(Level.INFO, "Running inside of a container but cannot determine container ID from current environment.");
            return Optional.absent();
        }

        return Optional.of(getLongIdResult.getOut());
    }

    @Override
    public String whoAmI() throws IOException, InterruptedException {
        try (ByteArrayOutputStream userId = new ByteArrayOutputStream()) {
            launcher.launch().cmds("whoami").quiet(true).stdout(userId).start().joinWithTimeout(CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener());
            return userId.toString(Charset.defaultCharset().name()).trim();
        }
    }

    private LaunchResult launch(EnvVars env, boolean quiet, FilePath workDir, String... args) throws IOException, InterruptedException {
        return launch(env, quiet, workDir, new ArgumentListBuilder(args));
    }
    private LaunchResult launch(EnvVars env, boolean quiet, FilePath workDir, ArgumentListBuilder argb) throws IOException, InterruptedException {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.log(Level.FINE, "Executing command \"{0}\"", argb);
        }

        Launcher.ProcStarter procStarter = launcher.launch();
        if (workDir != null) {
            procStarter.pwd(workDir);
        }

        LaunchResult result = new LaunchResult();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        result.setStatus(procStarter.quiet(quiet).cmds(argb).envs(env).stdout(out).stderr(err).start().joinWithTimeout(CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener()));
        final String charsetName = Charset.defaultCharset().name();
        result.setOut(out.toString(charsetName));
        result.setErr(err.toString(charsetName));

        return result;
    }
}
