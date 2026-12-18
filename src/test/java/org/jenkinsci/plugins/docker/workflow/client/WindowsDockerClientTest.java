package org.jenkinsci.plugins.docker.workflow.client;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.os.WindowsUtil;
import hudson.util.StreamTaskListener;
import org.jenkinsci.plugins.docker.commons.fingerprint.ContainerRecord;
import org.jenkinsci.plugins.docker.workflow.DockerTestUtil;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.jvnet.hudson.test.Issue;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class WindowsDockerClientTest {

    private DockerClient dockerClient;

    @Before
    public void setup() {
        TaskListener taskListener = StreamTaskListener.fromStderr();
        Launcher.LocalLauncher launcher = new Launcher.LocalLauncher(taskListener);

        dockerClient = new WindowsDockerClient(launcher, null, null);
    }

    @Test
    public void execPreservesLauncherSettingsAndMasksBatchArguments() throws Exception {
        Proc process = new Proc() {
            @Override public boolean isAlive() { return false; }
            @Override public void kill() {}
            @Override public int join() { return 0; }
            @Override public InputStream getStdout() { return InputStream.nullInputStream(); }
            @Override public InputStream getStderr() { return InputStream.nullInputStream(); }
            @Override public OutputStream getStdin() { return OutputStream.nullOutputStream(); }
        };
        Launcher launcher = new Launcher.LocalLauncher(TaskListener.NULL) {
            @Override public Proc launch(ProcStarter starter) {
                return process;
            }
        };
        FilePath cwd = new FilePath(new File("work dir"));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        Launcher.ProcStarter starter = launcher.launch()
                .cmds("cmd", "/c", "\"\"batch path.bat\"\"", "secret")
                .masks(false, false, false, true)
                .pwd(cwd).stdout(stdout).quiet(true);
        String env = "MULTILINE=first\nsecond";

        Assert.assertSame(process, new WindowsDockerClient(launcher, null, null)
                .exec(starter, "custom-docker", "container", "workspace", true, true, List.of(env)));
        Assert.assertEquals(List.of("custom-docker", "exec", "--workdir", WindowsUtil.quoteArgument(cwd.getRemote()),
                "-e", WindowsUtil.quoteArgument(env), "container", "cmd", "/c", "call", "\"batch path.bat\"", "secret"), starter.cmds());
        Assert.assertArrayEquals(new boolean[] {false, false, false, false, false, true, false, false, false, false, false, true},
                starter.masks());
        Assert.assertEquals("workspace", starter.pwd().getRemote());
        Assert.assertSame(stdout, starter.stdout());
        Assert.assertTrue(starter.quiet());
    }

    @Test
    public void interruptedRunDeletesEnvironmentFile() throws Exception {
        DockerTestUtil.assumeWindows();
        AtomicReference<Path> envFile = new AtomicReference<>();
        Proc process = new Proc() {
            @Override public boolean isAlive() { return false; }
            @Override public void kill() {}
            @Override public int join() throws InterruptedException { throw new InterruptedException("test"); }
            @Override public InputStream getStdout() { return InputStream.nullInputStream(); }
            @Override public InputStream getStderr() { return InputStream.nullInputStream(); }
            @Override public OutputStream getStdin() { return OutputStream.nullOutputStream(); }
        };
        Launcher launcher = new Launcher.LocalLauncher(TaskListener.NULL) {
            @Override public Proc launch(ProcStarter starter) {
                List<String> args = starter.cmds();
                String path = args.get(args.indexOf("--env-file") + 1);
                envFile.set(Path.of(path.startsWith("\"") ? path.substring(1, path.length() - 1) : path));
                return process;
            }
        };
        WindowsDockerClient client = new WindowsDockerClient(launcher, null, null);
        try {
            client.run(new EnvVars(), "example.invalid/image", null, null, Map.of(), List.of(),
                    new EnvVars("VALUE", "test"), "user", "cmd.exe");
            Assert.fail("Expected interruption");
        } catch (InterruptedException expected) {
            Assert.assertFalse(Files.exists(envFile.get()));
            Assert.assertFalse(Files.exists(envFile.get().getParent()));
        }
    }

    @Issue("JENKINS-65404")
    @Test
    public void oversizedWindowsDockerEnvironment() throws Exception {
        DockerTestUtil.assumeWindows();
        DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);
        String image = "mcr.microsoft.com/windows/nanoserver:" + DockerTestUtil.getWindowsImageTag();
        EnvVars launchEnv = DockerTestUtil.newDockerLaunchEnv();
        ByteArrayOutputStream trace = new ByteArrayOutputStream();
        TaskListener listener = new StreamTaskListener(trace, StandardCharsets.UTF_8);
        Launcher launcher = new Launcher.LocalLauncher(listener);
        DockerClient client = new WindowsDockerClient(launcher, null, null);

        String value = "synthetic-env-marker" + "\"x".repeat(300);
        EnvVars environment = new EnvVars("MODE", "plugin", "MULTI", "one\ntwo");
        for (int i = 0; i < 48; i++) {
            environment.put("LARGE_" + i, value);
        }
        int inlineLength = environment.entrySet().stream()
                .mapToInt(entry -> " -e ".length()
                        + WindowsUtil.quoteArgument(entry.getKey() + "=" + entry.getValue()).length())
                .sum();
        Assert.assertTrue("Inline arguments must exceed the Windows command-line limit", inlineLength >= 32_767);

        // Hyper-V isolation can reject this environment even when the Docker CLI reads it from a file.
        String container = client.run(launchEnv, image, "--isolation=process -e MODE=user", null, Map.of(),
                List.of(), environment, client.whoAmI(), "cmd.exe");
        try {
            String startupEnv = client.inspectRequiredField(launchEnv, container, "json .Config.Env");
            Assert.assertTrue(startupEnv.contains("\"MODE=user\""));
            Assert.assertTrue(startupEnv.contains("\"MULTI=one\\ntwo\""));
            Assert.assertTrue(startupEnv.contains("\"LARGE_47=" + value.replace("\"", "\\\"") + "\""));

            environment.put("MODE", "inside");
            String execValue = "exec-" + value;
            environment.put("LARGE_47", execValue);
            List<String> execEnv = environment.entrySet().stream()
                    .map(entry -> entry.getKey() + "=" + entry.getValue())
                    .toList();
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            Proc proc = client.exec(launcher.launch().envs(launchEnv).stdout(stdout).stderr(stderr)
                    .cmds("cmd.exe", "/d", "/c", "set"), "docker", container, null, true, true, execEnv);
            Assert.assertEquals(stderr.toString(StandardCharsets.UTF_8), 0,
                    proc.joinWithTimeout(DockerClient.CLIENT_TIMEOUT, TimeUnit.SECONDS, listener));
            List<String> output = stdout.toString(StandardCharsets.UTF_8).lines().toList();
            Assert.assertTrue(output.contains("MODE=inside"));
            Assert.assertTrue(output.contains("LARGE_47=" + execValue));
            Assert.assertFalse(trace.toString(StandardCharsets.UTF_8).contains("synthetic-env-marker"));
            Assert.assertFalse(trace.toString(StandardCharsets.UTF_8).contains("jenkins-docker-env-"));
        } finally {
            client.stop(launchEnv, container);
        }
    }

    @Test
    public void test_run() throws Exception {
        DockerTestUtil.assumeDocker();
        EnvVars launchEnv = DockerTestUtil.newDockerLaunchEnv();
        String containerId = dockerClient.run(
            launchEnv,
            "busybox",
            null,
            null,
            Collections.emptyMap(),
            Collections.emptyList(),
            new EnvVars(),
            dockerClient.whoAmI(),
            "cat");

        Assert.assertEquals(64, containerId.length());
        ContainerRecord containerRecord = dockerClient.getContainerRecord(launchEnv, containerId);
        Assert.assertEquals(dockerClient.inspect(launchEnv, "busybox", ".Id"), containerRecord.getImageId());
        Assert.assertTrue(containerRecord.getContainerName().length() > 0);
        Assert.assertTrue(containerRecord.getHost().length() > 0);
        Assert.assertTrue(containerRecord.getCreated() > 1000000000000L);
        Assert.assertEquals(Collections.<String>emptyList(), dockerClient.getVolumes(launchEnv, containerId));

        // Also test that the stop works and cleans up after itself
        Assert.assertNotNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
        dockerClient.stop(launchEnv, containerId);
        Assert.assertNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
    }

    @Test
    public void test_run_user_args_last() throws Exception {
        List<String> launched = new ArrayList<>();
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                launched.addAll(starter.cmds());
                starter.stdout().write("c1".getBytes(StandardCharsets.UTF_8));
                return new Proc() {
                    @Override public boolean isAlive() { return false; }
                    @Override public void kill() {}
                    @Override public int join() { return 0; }
                    @Override public InputStream getStdout() { return null; }
                    @Override public InputStream getStderr() { return null; }
                    @Override public OutputStream getStdin() { return null; }
                };
            }
        };
        new WindowsDockerClient(launcher, null, null).run(new EnvVars(), "img", "-w C:/other", "C:/ws",
                Collections.singletonMap("C:/ws", "C:/ws"), Collections.<String>emptyList(), new EnvVars(), "", "cmd.exe");
        // user args come right before the image, after the step's own -w/-v, so they win
        int image = launched.indexOf("img");
        Assert.assertEquals(Arrays.asList("-w", "C:/other", "img", "cmd.exe"), launched.subList(image - 2, launched.size()));
        Assert.assertTrue(launched.indexOf("C:/ws") < image - 2);
    }
}
