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

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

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
        Assert.assertSame(cwd, starter.pwd());
        Assert.assertSame(stdout, starter.stdout());
        Assert.assertTrue(starter.quiet());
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
