/*
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins contributors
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mockStatic;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.Proc;
import hudson.util.StreamTaskListener;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

class DockerClientSelectionTest {

    @Test
    void legacyConstructorAndNullClientDefaultToDocker() throws Exception {
        RecordingLauncher launcher = new RecordingLauncher("c1\n");
        EnvVars env = new EnvVars("DOCKER_HOST", "tcp://remote:2376");

        new DockerClient(launcher, null, null).stop(env, "c1");
        new DockerClient(launcher, null, null, null).rmi(env, "my/img:1");

        assertEquals(List.of("docker", "stop", "-t", "1", "c1"), launcher.cmds.get(0));
        assertEquals(List.of("docker", "rm", "-f", "--volumes", "c1"), launcher.cmds.get(1));
        assertEquals(List.of("docker", "rmi", "-f", "my/img:1"), launcher.cmds.get(2));
        assertTrue(launcher.envs.get(0).contains("DOCKER_HOST=tcp://remote:2376"));
    }

    @ParameterizedTest
    @CsvSource({
            "DOCKER, docker",
            "PODMAN, podman",
            "NERDCTL, nerdctl"
    })
    void selectedClientControlsAllCoreCommandsWithoutDuplicatePrefix(
            ContainerClient client, String expected) throws Exception {
        RecordingLauncher launcher = new RecordingLauncher("PID COMM\n1 cat\n");
        DockerClient dockerClient = new DockerClient(launcher, null, null, client);
        EnvVars env = new EnvVars("DOCKER_HOST", "tcp://remote:2376");

        dockerClient.run(env, "ubuntu", "-w /other", "/ws",
                Collections.singletonMap("/ws", "/ws"), Collections.emptyList(), new EnvVars(), "1000:1000", "cat");
        dockerClient.listProcess(env, "c1");
        dockerClient.logs(env, "c1");
        dockerClient.stop(env, "c1");
        dockerClient.rmi(env, "ubuntu");
        dockerClient.inspect(env, "c1", ".Id");
        dockerClient.version(env);
        dockerClient.isPodman(env);
        dockerClient.isRootless(env);

        for (List<String> cmd : launcher.cmds) {
            assertEquals(expected, cmd.get(0), cmd.toString());
            assertTrue(cmd.size() < 2 || !expected.equals(cmd.get(1)), "duplicate prefix in " + cmd);
        }
        for (List<String> cmdEnv : launcher.envs) {
            assertTrue(cmdEnv.contains("DOCKER_HOST=tcp://remote:2376"), cmdEnv.toString());
        }
        List<String> runCmd = launcher.cmds.get(0);
        int imgIdx = runCmd.indexOf("ubuntu");
        assertEquals(List.of("-w", "/other", "ubuntu", "cat"), runCmd.subList(imgIdx - 2, runCmd.size()));
    }

    @Test
    void namedToolOverridesSelectedClientAndPreservesSpaces() throws Exception {
        RecordingLauncher launcher = new RecordingLauncher("c1\n");
        String toolPath = "/opt/my docker/bin/docker";

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(eq("custom"), isNull(), any(), any()))
                    .thenReturn(toolPath);

            DockerClient client = new DockerClient(launcher, null, "custom", ContainerClient.PODMAN);
            client.stop(new EnvVars(), "c1");

            assertEquals(List.of(toolPath, "stop", "-t", "1", "c1"), launcher.cmds.get(0));
            assertEquals(List.of(toolPath, "rm", "-f", "--volumes", "c1"), launcher.cmds.get(1));
        }
    }

    @Test
    void missingExecutableAndToolExceptionsPropagate() {
        IOException launchFailure = new IOException("Cannot run program \"nerdctl\"");
        Launcher failingLauncher = new Launcher.DummyLauncher(StreamTaskListener.fromStderr()) {
            @Override
            public Proc launch(ProcStarter starter) throws IOException {
                throw launchFailure;
            }

            @Override
            public boolean isUnix() {
                return true;
            }
        };
        DockerClient nerdctlClient = new DockerClient(failingLauncher, null, null, ContainerClient.NERDCTL);
        IOException thrownLaunch = assertThrows(IOException.class, () -> nerdctlClient.version(new EnvVars()));
        assertSame(launchFailure, thrownLaunch);

        IOException toolFailure = new IOException("tool lookup failed");
        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(eq("broken"), isNull(), any(), any()))
                    .thenThrow(toolFailure);
            DockerClient toolClient = new DockerClient(new RecordingLauncher(""), null, "broken", ContainerClient.PODMAN);
            IOException thrownTool = assertThrows(IOException.class, () -> toolClient.version(new EnvVars()));
            assertSame(toolFailure, thrownTool);
        }
    }

    @Test
    void capturedClientRemainsUnchangedAcrossMultipleInstances() throws Exception {
        RecordingLauncher launcher = new RecordingLauncher("c1\n");
        DockerClient podman = new DockerClient(launcher, null, null, ContainerClient.PODMAN);
        DockerClient docker = new DockerClient(launcher, null, null, ContainerClient.DOCKER);

        podman.inspect(new EnvVars(), "c1", ".Id");
        docker.inspect(new EnvVars(), "c1", ".Id");
        podman.stop(new EnvVars(), "c1");

        assertEquals("podman", launcher.cmds.get(0).get(0));
        assertEquals("docker", launcher.cmds.get(1).get(0));
        assertEquals("podman", launcher.cmds.get(2).get(0));
        assertEquals("podman", launcher.cmds.get(3).get(0));
    }

    @ParameterizedTest
    @CsvSource({
            "true, true",
            "false, false"
    })
    void detectsPodmanAndRootlessUsingCommandSpecificResponses(String infoOut, boolean expectedRootless) throws Exception {
        CommandRoutingLauncher launcher = new CommandRoutingLauncher("podman version 5.4.0\n", infoOut + "\n");
        DockerClient client = new DockerClient(launcher, null, null, ContainerClient.PODMAN);
        EnvVars env = new EnvVars();

        assertTrue(client.isPodman(env));
        assertTrue(client.isPodmanExecutable(env));
        assertEquals(expectedRootless, client.isRootless(env));

        assertEquals(List.of("podman", "--version"), launcher.cmds.get(0));
        assertEquals(List.of("podman", "--version"), launcher.cmds.get(1));
        assertEquals(List.of("podman", "--version"), launcher.cmds.get(2));
        assertEquals(List.of("podman", "info", "-f", "{{.Host.Security.Rootless}}"), launcher.cmds.get(3));
    }

    @ParameterizedTest
    @CsvSource({
            "'[\"name=seccomp\",\"name=rootless\"]', true",
            "'[\"name=seccomp\",\"name=apparmor\"]', false"
    })
    void dockerRootlessDetectionRemainsUnchanged(String infoOut, boolean expectedRootless) throws Exception {
        CommandRoutingLauncher launcher = new CommandRoutingLauncher("Docker version 27.5.1, build 9f9e405\n", infoOut + "\n");
        DockerClient client = new DockerClient(launcher, null, null, ContainerClient.DOCKER);
        EnvVars env = new EnvVars();

        assertFalse(client.isPodman(env));
        assertFalse(client.isPodmanExecutable(env));
        assertEquals(expectedRootless, client.isRootless(env));

        assertEquals(List.of("docker", "--version"), launcher.cmds.get(0));
        assertEquals(List.of("docker", "--version"), launcher.cmds.get(1));
        assertEquals(List.of("docker", "--version"), launcher.cmds.get(2));
        assertEquals(List.of("docker", "info", "-f", "{{json .SecurityOptions}}"), launcher.cmds.get(3));
    }

    private static final class CommandRoutingLauncher extends Launcher.DummyLauncher {
        private final List<List<String>> cmds = new ArrayList<>();
        private final String versionOutput;
        private final String infoOutput;

        private CommandRoutingLauncher(String versionOutput, String infoOutput) {
            super(StreamTaskListener.fromStderr());
            this.versionOutput = versionOutput;
            this.infoOutput = infoOutput;
        }

        @Override
        public Proc launch(ProcStarter starter) throws IOException {
            List<String> cmd = new ArrayList<>(starter.cmds());
            cmds.add(cmd);
            String out = cmd.contains("--version") ? versionOutput : cmd.contains("info") ? infoOutput : "";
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

        @Override
        public boolean isUnix() {
            return true;
        }
    }

    private static final class RecordingLauncher extends Launcher.DummyLauncher {
        private final List<List<String>> cmds = new ArrayList<>();
        private final List<List<String>> envs = new ArrayList<>();
        private final byte[] stdout;

        private RecordingLauncher(String stdout) {
            super(StreamTaskListener.fromStderr());
            this.stdout = stdout.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Proc launch(ProcStarter starter) throws IOException {
            cmds.add(new ArrayList<>(starter.cmds()));
            envs.add(Arrays.asList(starter.envs()));
            if (starter.stdout() != null) {
                starter.stdout().write(stdout);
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

        @Override
        public boolean isUnix() {
            return true;
        }
    }
}
