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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import hudson.EnvVars;
import hudson.model.Node;
import hudson.model.TaskListener;
import java.io.IOException;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

class ContainerClientExecutableTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void nullOrBlankToolNameWithDockerDelegatesToDockerTool(String toolName) throws Exception {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars("CUSTOM", "1");

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(null, node, listener, env))
                    .thenReturn("custom-docker-override");

            assertEquals(
                    "custom-docker-override",
                    ContainerClientExecutable.resolve(ContainerClient.DOCKER, toolName, node, listener, env));
            dockerTool.verify(() -> DockerTool.getExecutable(null, node, listener, env));
        }
    }

    @Test
    void nullClientDelegatesToDockerTool() throws Exception {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars();

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(null, node, listener, env))
                    .thenReturn("docker");

            assertEquals("docker", ContainerClientExecutable.resolve(null, null, node, listener, env));
            dockerTool.verify(() -> DockerTool.getExecutable(null, node, listener, env));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "PODMAN, podman",
            "NERDCTL, nerdctl"
    })
    void alternativeClientWithoutToolNameReturnsExecutableWithoutCallingDockerTool(
            ContainerClient client, String expected) throws Exception {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars();

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            assertEquals(expected, ContainerClientExecutable.resolve(client, null, node, listener, env));
            assertEquals(expected, ContainerClientExecutable.resolve(client, "", node, listener, env));
            assertEquals(expected, ContainerClientExecutable.resolve(client, "   ", node, listener, env));
            dockerTool.verifyNoInteractions();
        }
    }

    @ParameterizedTest
    @EnumSource(ContainerClient.class)
    void explicitToolNameTakesPrecedenceAndPreservesPathsWithSpaces(ContainerClient client) throws Exception {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars("PATH", "/custom/bin");
        String toolPath = "C:\\Program Files\\Docker Tool\\bin\\docker.exe";

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable("my-docker", node, listener, env))
                    .thenReturn(toolPath);

            assertEquals(toolPath, ContainerClientExecutable.resolve(client, "my-docker", node, listener, env));
            dockerTool.verify(() -> DockerTool.getExecutable("my-docker", node, listener, env));
        }
    }

    @Test
    void propagatesExceptionsFromDockerTool() {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars();
        IOException ioFailure = new IOException("tool lookup failed");
        InterruptedException interrupted = new InterruptedException("interrupted");

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable("broken", node, listener, env))
                    .thenThrow(ioFailure);
            dockerTool.when(() -> DockerTool.getExecutable(null, node, listener, env))
                    .thenThrow(interrupted);

            IOException thrownIo = assertThrows(
                    IOException.class,
                    () -> ContainerClientExecutable.resolve(ContainerClient.PODMAN, "broken", node, listener, env));
            assertSame(ioFailure, thrownIo);

            InterruptedException thrownInterrupted = assertThrows(
                    InterruptedException.class,
                    () -> ContainerClientExecutable.resolve(ContainerClient.DOCKER, null, node, listener, env));
            assertSame(interrupted, thrownInterrupted);
        }
    }

    @Test
    void blankToolNameWithDockerDelegatesNullAndRepeatedCallsDoNotLeak() throws Exception {
        Node node = mock(Node.class);
        TaskListener listener = mock(TaskListener.class);
        EnvVars env = new EnvVars();

        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable(null, node, listener, env))
                    .thenReturn("docker");
            dockerTool.when(() -> DockerTool.getExecutable("named", node, listener, env))
                    .thenReturn("/opt/my docker/docker");

            assertEquals("podman", ContainerClientExecutable.resolve(ContainerClient.PODMAN, null, node, listener, env));
            assertEquals("nerdctl", ContainerClientExecutable.resolve(ContainerClient.NERDCTL, "  ", node, listener, env));
            assertEquals("docker", ContainerClientExecutable.resolve(ContainerClient.DOCKER, "   ", node, listener, env));
            assertEquals("docker", ContainerClientExecutable.resolve(null, "", node, listener, env));
            assertEquals("/opt/my docker/docker", ContainerClientExecutable.resolve(ContainerClient.PODMAN, "named", node, listener, env));
            assertEquals("podman", ContainerClientExecutable.resolve(ContainerClient.PODMAN, null, node, listener, env));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/opt/my docker/bin/docker", "C:\\Program Files\\Docker\\docker.exe"})
    void preservesDockerToolPathWithSpacesForNullClient(String toolPath) throws Exception {
        try (MockedStatic<DockerTool> dockerTool = mockStatic(DockerTool.class)) {
            dockerTool.when(() -> DockerTool.getExecutable("spaced", null, null, null))
                    .thenReturn(toolPath);

            assertEquals(toolPath, ContainerClientExecutable.resolve(null, "spaced", null, null, null));
        }
    }
}
