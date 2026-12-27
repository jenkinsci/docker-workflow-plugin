package org.jenkinsci.plugins.docker.workflow.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.jenkinsci.plugins.docker.commons.fingerprint.ContainerRecord;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.DockerTestUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

class WindowsDockerClientTest {

    private DockerClient dockerClient;

    @BeforeEach
    void setup() {
        TaskListener taskListener = StreamTaskListener.fromStderr();
        Launcher.LocalLauncher launcher = new Launcher.LocalLauncher(taskListener);

        dockerClient = new WindowsDockerClient(launcher, null, null);
    }

    @Test
    void test_run() throws Exception {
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

        assertEquals(64, containerId.length());
        ContainerRecord containerRecord = dockerClient.getContainerRecord(launchEnv, containerId);
        assertEquals(dockerClient.inspect(launchEnv, "busybox", ".Id"), containerRecord.getImageId());
        assertFalse(containerRecord.getContainerName().isEmpty());
        assertFalse(containerRecord.getHost().isEmpty());
        assertTrue(containerRecord.getCreated() > 1000000000000L);
        assertEquals(Collections.<String>emptyList(), dockerClient.getVolumes(launchEnv, containerId));

        // Also test that the stop works and cleans up after itself
        assertNotNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
        dockerClient.stop(launchEnv, containerId);
        assertNull(dockerClient.inspect(launchEnv, containerId, ".Name"));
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
        new WindowsDockerClient(launcher, null, null).run(new EnvVars(), "img", "-w C:/other", "C:/ws",
            Collections.singletonMap("C:/ws", "C:/ws"), Collections.emptyList(), new EnvVars(), "",
            "cmd.exe");
        // user args come right before the image, after the step's own -w/-v, so they win
        int image = launched.indexOf("img");
        assertEquals(Arrays.asList("-w", "C:/other", "img", "cmd.exe"),
            launched.subList(image - 2, launched.size()));
        assertTrue(launched.indexOf("C:/ws") < image - 2);
        assertEquals("docker", launched.get(0));
    }

    @ParameterizedTest
    @CsvSource({
            "DOCKER, docker",
            "PODMAN, podman",
            "NERDCTL, nerdctl"
    })
    void test_client_selection_for_windows_commands_without_double_prefix(
            ContainerClient client, String expected) throws Exception {
        List<List<String>> cmds = new ArrayList<>();
        List<List<String>> envs = new ArrayList<>();
        Launcher launcher = recordingWindowsLauncher(cmds, envs);
        Node node = mock(Node.class);
        EnvVars launchEnv = new EnvVars("DOCKER_HOST", "npipe:////./pipe/docker_engine");

        WindowsDockerClient windowsClient = new WindowsDockerClient(launcher, node, null, client);
        windowsClient.run(launchEnv, "img", null, "C:/ws",
                Collections.singletonMap("C:/ws", "C:/ws"), Collections.emptyList(), new EnvVars(), "", "cmd.exe");
        windowsClient.listProcess(launchEnv, "c1");
        windowsClient.getContainerIdIfContainerized();
        windowsClient.stop(launchEnv, "c1");

        // run
        assertEquals(expected, cmds.get(0).get(0));
        assertEquals("run", cmds.get(0).get(1));
        assertTrue(envs.get(0).contains("DOCKER_HOST=npipe:////./pipe/docker_engine"));
        // top
        assertEquals(List.of(expected, "top", "c1"), cmds.get(1));
        // containerized check keeps OS commands unchanged and resolves container inspect
        assertEquals(List.of("sc.exe", "query", "cexecsvc"), cmds.get(2));
        assertEquals(List.of("hostname"), cmds.get(3));
        assertEquals(expected, cmds.get(4).get(0));
        assertEquals("inspect", cmds.get(4).get(1));
        // inherited stop/rm also use the selected client
        assertEquals(List.of(expected, "stop", "-t", "1", "c1"), cmds.get(5));
        assertEquals(List.of(expected, "rm", "-f", "--volumes", "c1"), cmds.get(6));
    }

    @Test
    void test_named_tool_overrides_client_and_preserves_windows_spaces() throws Exception {
        List<List<String>> cmds = new ArrayList<>();
        Launcher launcher = recordingWindowsLauncher(cmds, new ArrayList<>());
        Node node = mock(Node.class);
        String toolPath = "C:\\Program Files\\Docker\\docker.exe";

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(eq("win-docker"), eq(node), any(), any()))
                    .thenReturn(toolPath);

            WindowsDockerClient windowsClient = new WindowsDockerClient(launcher, node, "win-docker", ContainerClient.PODMAN);
            windowsClient.run(new EnvVars(), "img", null, null,
                    Collections.emptyMap(), Collections.emptyList(), new EnvVars(), "", "cmd.exe");
            windowsClient.listProcess(new EnvVars(), "c1");

            assertEquals(toolPath, cmds.get(0).get(0));
            assertEquals("run", cmds.get(0).get(1));
            assertEquals(List.of(toolPath, "top", "c1"), cmds.get(1));
        }
    }

    @Test
    void test_missing_executable_exception_propagates() {
        IOException failure = new IOException("Cannot run program \"podman\"");
        Launcher failingLauncher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override
            public Proc launch(ProcStarter starter) throws IOException {
                throw failure;
            }
        };
        WindowsDockerClient client = new WindowsDockerClient(failingLauncher, null, null, ContainerClient.PODMAN);
        IOException thrown = assertThrows(IOException.class, () -> client.listProcess(new EnvVars(), "c1"));
        assertSame(failure, thrown);
    }

    private static Launcher recordingWindowsLauncher(List<List<String>> cmds, List<List<String>> envs) {
        return new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override
            public Proc launch(ProcStarter starter) throws IOException {
                cmds.add(new ArrayList<>(starter.cmds()));
                envs.add(Arrays.asList(starter.envs()));
                String out = starter.cmds().contains("top") ? "Name\ncmd.exe\n" : "c1\n";
                if (starter.stdout() != null) {
                    starter.stdout().write(out.getBytes(StandardCharsets.UTF_8));
                }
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
    }
}
