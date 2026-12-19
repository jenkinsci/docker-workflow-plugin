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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import hudson.util.VersionNumber;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jenkinsci.plugins.docker.commons.fingerprint.ContainerRecord;
import org.jenkinsci.plugins.docker.workflow.DockerTestUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;

/**
 * @author <a href="mailto:tom.fennelly@gmail.com">tom.fennelly@gmail.com</a>
 */
class DockerClientTest {

    private DockerClient dockerClient;

    @BeforeEach
    void setup() throws Exception {
        DockerTestUtil.assumeDocker();

        // Set stuff up for the test
        TaskListener taskListener = StreamTaskListener.fromStderr();
        Launcher.LocalLauncher launcher = new Launcher.LocalLauncher(taskListener);

        dockerClient = new DockerClient(launcher, null, null);
    }

    @Test
    void test_run() throws Exception {
        // Pin to a specific sha256 hash of the image to avoid any potential issues with the image changing in the future.
        // Original image tag: docker:20.10.9-dind
        String image = "docker.io/library/docker@sha256:d842418d21545fde57c2512681d9bdc4ce0e54f2e0305a293ee20a9b6166932b";
        EnvVars launchEnv = DockerTestUtil.newDockerLaunchEnv();
        long before = System.currentTimeMillis();
        String containerId =
                dockerClient.run(launchEnv, image, null, null, Collections.emptyMap(), Collections.emptyList(), new EnvVars(),
                        dockerClient.whoAmI(), "cat");
        long after = System.currentTimeMillis();
        assertEquals(64, containerId.length());
        ContainerRecord containerRecord = dockerClient.getContainerRecord(launchEnv, containerId);
        assertEquals(dockerClient.inspect(launchEnv, image, ".Id"), containerRecord.getImageId());
        assertFalse(containerRecord.getContainerName().isEmpty());
        assertFalse(containerRecord.getHost().isEmpty());
        // allow some clock skew between this machine and the daemon, but not a time zone offset
        long skew = TimeUnit.MINUTES.toMillis(5);
        assertTrue(containerRecord.getCreated() >= before - skew, "created " + containerRecord.getCreated() + " before " + before);
        assertTrue(containerRecord.getCreated() <= after + skew, "created " + containerRecord.getCreated() + " after " + after);

        // Check that an anonymous volume was created mounted at /var/lib/docker
        assertEquals(Collections.singletonList("/var/lib/docker"), dockerClient.getVolumes(launchEnv, containerId));
        String anonymousVolumeName = dockerClient.inspect(launchEnv, containerId, "range .Mounts }}{{ .Name }}{{ end");
        assertEquals(64, anonymousVolumeName.length());

        // Also test that the stop works and cleans up after itself
        assertNotNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
        dockerClient.stop(launchEnv, containerId);
        assertNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
        // Check that the anonymous volume was removed
        assertNull(dockerClient.inspect(launchEnv, anonymousVolumeName, ".Name"));
    }

    @Test
    void test_valid_version() {
        VersionNumber dockerVersion = DockerClient.parseVersionNumber("Docker version 1.5.0, build a8a31ef");
        assertFalse(dockerVersion.isOlderThan(new VersionNumber("1.1")));
        assertFalse(dockerVersion.isOlderThan(new VersionNumber("1.5")));
        assertTrue(dockerVersion.isOlderThan(new VersionNumber("1.10")));
    }

    @Test
    void test_invalid_version() {
        assertNull(DockerClient.parseVersionNumber("xxx"));
    }

    @Test
    void test_unix_command() {
        assertArrayEquals(new String[] {"cat"}, DockerClient.getUnixCommand(new EnvVars(), "cat"));
        assertArrayEquals(new String[] {"cat"}, DockerClient.getUnixCommand(new EnvVars("DEFAULT_DOCKER_COMMAND", "  "), "cat"));
        assertArrayEquals(new String[] {"sleep", "infinity"},
            DockerClient.getUnixCommand(new EnvVars("DEFAULT_DOCKER_COMMAND", " sleep  infinity "), "cat"));
    }

    @Test
    void test_process_name() {
        assertEquals("cat", DockerClient.processName("cat"));
        assertEquals("sleep", DockerClient.processName("/bin/sleep"));
        assertEquals("cmd.exe", DockerClient.processName("cmd.exe"));
        assertEquals("a-very-long-com", DockerClient.processName("/usr/local/bin/a-very-long-command"));
    }

    @Test
    void test_is_podman() throws Exception {
        assertTrue(clientPrinting("podman version 4.9.3\n").isPodman());
        assertTrue(clientPrinting("podman version 5.8.9\n").isPodman());
        assertFalse(clientPrinting("Docker version 27.5.1, build 9f9e405\n").isPodman());
        // podman's own number, which Docker's feature gates must not be applied to
        assertEquals(new VersionNumber("4.9.3"),
            DockerClient.parseVersionNumber("podman version 4.9.3"));
    }

    @Test
    void test_stop_container_already_gone() throws Exception {
        List<List<String>> launched = new ArrayList<>();
        DockerClient client = clientFailing("Error response from daemon: No such container: abc\n", launched);
        client.stop(new EnvVars(), "abc");
        // nothing left to remove
        assertEquals(1, launched.size());
        assertEquals("stop", launched.get(0).get(1));
        launched.clear();
        client.rm(new EnvVars(), "abc");
        assertEquals(1, launched.size());
    }

    @Test
    void test_stop_failure_includes_error() {
        DockerClient client = clientFailing("Cannot connect to the Docker daemon\n", new ArrayList<>());
        IOException x = assertThrows(IOException.class, () -> client.stop(new EnvVars(), "abc"));
        assertTrue(x.getMessage().contains("Cannot connect to the Docker daemon"), x.getMessage());
        x = assertThrows(IOException.class, () -> client.rm(new EnvVars(), "abc"));
        assertTrue(x.getMessage().contains("Cannot connect to the Docker daemon"), x.getMessage());
    }

    // A DockerClient whose docker command prints stderr and exits 1, recording each command line.
    private static DockerClient clientFailing(String stderr, List<List<String>> launched) {
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                launched.add(new ArrayList<>(starter.cmds()));
                starter.stderr().write(stderr.getBytes(StandardCharsets.UTF_8));
                return new Proc() {
                    @Override public boolean isAlive() { return false; }
                    @Override public void kill() {}
                    @Override public int join() { return 1; }
                    @Override public InputStream getStdout() { return null; }
                    @Override public InputStream getStderr() { return null; }
                    @Override public OutputStream getStdin() { return null; }
                };
            }
        };
        return new DockerClient(launcher, null, null);
    }

    // A DockerClient whose docker command prints versionOutput and exits 0.
    private static DockerClient clientPrinting(String versionOutput) {
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                starter.stdout().write(versionOutput.getBytes(StandardCharsets.UTF_8));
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
        return new DockerClient(launcher, null, null);
    }

    @Issue("JENKINS-47415")
    @Test
    void test_version_uses_launch_env() throws Exception {
        List<String> envs = new ArrayList<>();
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                envs.addAll(Arrays.asList(starter.envs()));
                starter.stdout().write("Docker version 27.5.1, build 9f9e405\n".getBytes(StandardCharsets.UTF_8));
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
        EnvVars env = new EnvVars("DOCKER_HOST", "tcp://remote:2376");
        DockerClient client = new DockerClient(launcher, null, null);
        assertEquals(new VersionNumber("27.5.1"), client.version(env));
        assertTrue(envs.contains("DOCKER_HOST=tcp://remote:2376"), envs.toString());
        envs.clear();
        assertFalse(client.isPodman(env));
        assertTrue(envs.contains("DOCKER_HOST=tcp://remote:2376"), envs.toString());
    }

    @Test
    void test_rmi() throws Exception {
        List<String> launched = new ArrayList<>();
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                launched.addAll(starter.cmds());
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
        new DockerClient(launcher, null, null).rmi(new EnvVars(), "my/image:1.0");
        assertEquals(Arrays.asList("rmi", "-f", "my/image:1.0"), launched.subList(launched.size() - 3, launched.size()));
    }

    @Issue("JENKINS-74995")
    @Test
    void test_is_rootless() throws Exception {
        EnvVars env = new EnvVars();
        assertTrue(clientAnswering("Docker version 27.5.1, build 9f9e405", "[\"name=seccomp,profile=builtin\",\"name=rootless\",\"name=cgroupns\"]").isRootless(env));
        assertFalse(clientAnswering("Docker version 27.5.1, build 9f9e405", "[\"name=apparmor\",\"name=seccomp,profile=builtin\"]").isRootless(env));
        assertTrue(clientAnswering("podman version 5.4.0", "true").isRootless(env));
        assertFalse(clientAnswering("podman version 5.4.0", "false").isRootless(env));
        assertTrue(clientAnswering("podman version 5.4.0", "true").isPodmanExecutable(env));
        assertFalse(clientAnswering("Docker version 27.5.1, build 9f9e405", "").isPodmanExecutable(env));
    }

    /** A client whose docker answers {@code --version} and {@code info} with the given output. */
    private static DockerClient clientAnswering(String versionOutput, String infoOutput) {
        Launcher launcher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override public Proc launch(ProcStarter starter) throws IOException {
                List<String> cmds = starter.cmds();
                String out = cmds.contains("--version") ? versionOutput : cmds.contains("info") ? infoOutput : "";
                starter.stdout().write((out + "\n").getBytes(StandardCharsets.UTF_8));
                return new Proc() {
                    @Override public boolean isAlive() { return false; }
                    @Override public void kill() {}
                    @Override public int join() { return 0; }
                    @Override public InputStream getStdout() { return null; }
                    @Override public InputStream getStderr() { return null; }
                    @Override public OutputStream getStdin() { return null; }
                };
            }
            @Override public boolean isUnix() { return true; }
        };
        return new DockerClient(launcher, null, null);
    }

    @Test
    void test_run_user_args_last() throws Exception {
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
        EnvVars containerEnv = new EnvVars("MY_VAR", "value1");
        new DockerClient(launcher, null, null).run(new EnvVars(), "img", "-e MY_VAR=value2 -w /other", "/ws",
            Collections.singletonMap("/ws", "/ws"), Collections.emptyList(), containerEnv,
            "1000:1000", "cat");
        // user args come right before the image, after the step's own -w/-v/-e, so they win
        int image = launched.indexOf("img");
        assertEquals(Arrays.asList("-e", "MY_VAR=value2", "-w", "/other", "img", "cat"),
            launched.subList(image - 4, launched.size()));
        assertTrue(launched.indexOf("MY_VAR=value1") < image - 4);
        assertTrue(launched.indexOf("/ws") < image - 4);
    }

    @Test
    void test_logs() throws Exception {
        assertEquals("exec /entrypoint.sh: no such file or directory",
            clientPrinting("exec /entrypoint.sh: no such file or directory\n").logs(new EnvVars(),
                "c1"));
    }
}
