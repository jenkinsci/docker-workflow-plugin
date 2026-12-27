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
package org.jenkinsci.plugins.docker.workflow;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.Functions;
import hudson.model.Result;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.jenkinsci.plugins.docker.workflow.declarative.DeclarativeDockerUtils;
import org.jenkinsci.plugins.docker.workflow.declarative.GlobalConfig;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class DockerGroovyClientSelectionTest {

    @RegisterExtension
    private final JenkinsSessionExtension story = new JenkinsSessionExtension();

    @TempDir
    private Path tempDir;

    @Test
    void whitelistedHelperEnforcesAllowlistAndToolPrecedence() throws Throwable {
        story.then(r -> {
            Set<String> allowed = Set.of("docker", "podman", "nerdctl");
            for (ContainerClient client : ContainerClient.values()) {
                GlobalConfig.get().setContainerClient(client);
                String resolved = DeclarativeDockerUtils.getClientExecutable(null);
                assertEquals(client.getExecutable(), resolved);
                assertTrue(allowed.contains(resolved));
                assertEquals(client.getExecutable(), DeclarativeDockerUtils.getClientExecutable(""));
                assertEquals(client.getExecutable(), DeclarativeDockerUtils.getClientExecutable("   "));
                assertEquals("docker", DeclarativeDockerUtils.getClientExecutable("named-docker"));
            }
        });
    }

    @ParameterizedTest
    @CsvSource({
            "DOCKER, docker",
            "PODMAN, podman",
            "NERDCTL, nerdctl"
    })
    void scriptedPipelineUsesSelectedClientForAllOperations(ContainerClient client, String expected) throws Throwable {
        Path fakeBin = Files.createDirectory(tempDir.resolve("bin-" + expected));
        Path logFile = tempDir.resolve("calls-" + expected + ".log");
        createFakeClients(fakeBin, logFile);

        story.then(r -> {
            GlobalConfig.get().setContainerClient(client);
            GlobalConfig.get().save();

            WorkflowJob job = r.createProject(WorkflowJob.class, "scripted-" + expected);
            job.setDefinition(new CpsFlowDefinition(
                    "node {\n"
                            + "  withEnv(['PATH+FAKE=" + escapeGroovy(fakeBin.toString()) + "']) {\n"
                            + "    def img = docker.build('myorg/app:1')\n"
                            + "    img.pull()\n"
                            + "    img.pull(true)\n"
                            + "    echo 'exists=' + img.exists()\n"
                            + "    img.tag('v2')\n"
                            + "    img.push('v2')\n"
                            + "    img.remove()\n"
                            + "    img.remove(true)\n"
                            + "    def c = img.run('-p 8080:80', 'sleep 1')\n"
                            + "    c.logs('--tail 1')\n"
                            + "    echo 'port=' + c.port(80)\n"
                            + "    echo 'exec=' + c.exec('echo hi')\n"
                            + "    echo 'inspect=' + c.inspect('{{.State.Status}}')\n"
                            + "    c.stop()\n"
                            + "  }\n"
                            + "}",
                    true));
            WorkflowRun run = r.buildAndAssertSuccess(job);
            r.assertLogContains("exists=true", run);
            r.assertLogContains("port=0.0.0.0:8080", run);
            r.assertLogContains("exec=" + expected + "-ok", run);
            r.assertLogContains("inspect=" + expected + "-ok", run);
        });

        List<String> calls = readCalls(logFile);
        assertThat(calls, everyItem(startsWith(expected + " ")));
        assertThat(calls, hasItem(containsString(" build -t " + shellArg("myorg/app:1") + " .")));
        assertThat(calls, hasItem(containsString(" pull " + shellArg("myorg/app:1"))));
        assertThat(calls, hasItem(containsString(" pull -q " + shellArg("myorg/app:1"))));
        assertThat(calls, hasItem(containsString(" image inspect -f . " + shellArg("myorg/app:1"))));
        assertThat(calls, hasItem(containsString(" tag " + shellArg("myorg/app:1") + " " + shellArg("myorg/app:v2"))));
        assertThat(calls, hasItem(containsString(" push " + shellArg("myorg/app:v2"))));
        assertThat(calls, hasItem(containsString(" rmi " + shellArg("myorg/app:1"))));
        assertThat(calls, hasItem(containsString(" rmi -f " + shellArg("myorg/app:1"))));
        assertThat(calls, hasItem(containsString(" run -d -p 8080:80 myorg/app:1 sleep 1")));
        assertThat(calls, hasItem(containsString(" logs --tail 1 " + shellArg("cid-" + expected + "-123"))));
        assertThat(calls, hasItem(containsString(" port " + shellArg("cid-" + expected + "-123") + " " + shellArg("80"))));
        assertThat(calls, hasItem(containsString(" exec " + shellArg("cid-" + expected + "-123"))));
        assertThat(calls, hasItem(containsString(" inspect --format " + shellArg("{{.State.Status}}") + " " + shellArg("cid-" + expected + "-123"))));
        // Both halves of the chained stop && rm command must use the selected client.
        assertThat(calls, hasItem(containsString(" stop " + shellArg("cid-" + expected + "-123"))));
        assertThat(calls, hasItem(containsString(" rm -f --volumes " + shellArg("cid-" + expected + "-123"))));
    }

    @Test
    void containerKeepsCapturedClientAcrossConfigChangeExceptionAndRestart() throws Throwable {
        Path fakeBin = Files.createDirectory(tempDir.resolve("bin-lifecycle"));
        Path logFile = tempDir.resolve("calls-lifecycle.log");
        createFakeClients(fakeBin, logFile);

        story.then(r -> {
            GlobalConfig.get().setContainerClient(ContainerClient.PODMAN);
            GlobalConfig.get().save();

            WorkflowJob job = r.createProject(WorkflowJob.class, "lifecycle");
            job.setDefinition(new CpsFlowDefinition(
                    "node {\n"
                            + "  withEnv(['PATH+FAKE=" + escapeGroovy(fakeBin.toString()) + "']) {\n"
                            + "    try {\n"
                            + "      docker.image('busybox').withRun {\n"
                            + "        c ->\n"
                            + "        semaphore 'mid-run'\n"
                            + "        c.exec('echo still-podman')\n"
                            + "        c.logs()\n"
                            + "        c.port(80)\n"
                            + "        c.inspect()\n"
                            + "        error 'simulated failure'\n"
                            + "      }\n"
                            + "    } catch (e) {\n"
                            + "      echo 'caught=' + e.message\n"
                            + "    }\n"
                            + "    docker.image('busybox').pull()\n"
                            + "  }\n"
                            + "}",
                    true));
            WorkflowRun run = job.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("mid-run/1", run);
        });

        // Simulate administrator switching global client to Docker across a Jenkins restart.
        story.then(r -> {
            GlobalConfig.get().setContainerClient(ContainerClient.DOCKER);
            GlobalConfig.get().save();
            SemaphoreStep.success("mid-run/1", null);
            WorkflowJob job = r.jenkins.getItemByFullName("lifecycle", WorkflowJob.class);
            WorkflowRun run = r.assertBuildStatusSuccess(r.waitForCompletion(job.getLastBuild()));
            r.assertLogContains("caught=simulated failure", run);
        });

        List<String> calls = readCalls(logFile);
        // Every operation on the existing container (including finally stop && rm) must stay on podman.
        assertThat(calls, hasItem(startsWith("podman run -d busybox")));
        assertThat(calls, hasItem(startsWith("podman exec " + shellArg("cid-podman-123"))));
        assertThat(calls, hasItem(startsWith("podman logs " + shellArg("cid-podman-123"))));
        assertThat(calls, hasItem(startsWith("podman port " + shellArg("cid-podman-123") + " " + shellArg("80"))));
        assertThat(calls, hasItem(startsWith("podman inspect " + shellArg("cid-podman-123"))));
        assertThat(calls, hasItem(startsWith("podman stop " + shellArg("cid-podman-123"))));
        assertThat(calls, hasItem(startsWith("podman rm -f --volumes " + shellArg("cid-podman-123"))));
        assertThat(calls, not(hasItem(startsWith("docker stop "))));
        assertThat(calls, not(hasItem(startsWith("docker rm "))));
        // A new independent operation after withRun uses the newly configured docker client.
        assertThat(calls, hasItem(startsWith("docker pull " + shellArg("busybox"))));
    }

    @Test
    void withToolOverridesAlternativeClientsAndRestoresOnExit() throws Throwable {
        Path fakeBin = Files.createDirectory(tempDir.resolve("bin-withtool"));
        Path outerTool = Files.createDirectory(tempDir.resolve("outer-tool"));
        Path innerTool = Files.createDirectory(tempDir.resolve("inner-tool"));
        Path logFile = tempDir.resolve("calls-withtool.log");
        createFakeClients(fakeBin, logFile);

        story.then(r -> {
            GlobalConfig.get().setContainerClient(ContainerClient.NERDCTL);
            GlobalConfig.get().save();
            r.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(
                    new DockerTool("outer", outerTool.toString(), Collections.emptyList()),
                    new DockerTool("inner", innerTool.toString(), Collections.emptyList()));

            WorkflowJob job = r.createProject(WorkflowJob.class, "withtool");
            job.setDefinition(new CpsFlowDefinition(
                    "node {\n"
                            + "  def fake = '" + escapeGroovy(fakeBin.toString()) + "'\n"
                            + "  withEnv([\"PATH+FAKE=${fake}\"]) {\n"
                            + "    docker.image('before').pull()\n"
                            + "    docker.withTool('outer') {\n"
                            + "      echo 'tool=' + env.DOCKER_TOOL_NAME\n"
                            // Re-prepend fakeBin because pre-existing Docker.withTool joins PATH with ':' on Windows.
                            + "      withEnv([\"PATH+FAKE=${fake}\"]) {\n"
                            + "        docker.image('in-outer').pull()\n"
                            + "      }\n"
                            + "      docker.withTool('inner') {\n"
                            + "        echo 'tool=' + env.DOCKER_TOOL_NAME\n"
                            + "        withEnv([\"PATH+FAKE=${fake}\"]) {\n"
                            + "          docker.image('in-inner').pull()\n"
                            + "        }\n"
                            + "      }\n"
                            + "      echo 'tool=' + env.DOCKER_TOOL_NAME\n"
                            + "      withEnv([\"PATH+FAKE=${fake}\"]) {\n"
                            + "        docker.image('back-in-outer').pull()\n"
                            + "      }\n"
                            + "    }\n"
                            + "    echo 'tool=' + env.DOCKER_TOOL_NAME\n"
                            + "    docker.image('after').pull()\n"
                            + "  }\n"
                            + "}",
                    true));
            WorkflowRun run = r.buildAndAssertSuccess(job);
            r.assertLogContains("tool=outer", run);
            r.assertLogContains("tool=inner", run);
            r.assertLogContains("tool=null", run);
        });

        List<String> calls = readCalls(logFile);
        assertEquals(5, calls.size(), calls.toString());
        assertThat(calls.get(0), startsWith("nerdctl pull " + shellArg("before")));
        assertThat(calls.get(1), startsWith("docker pull " + shellArg("in-outer")));
        assertThat(calls.get(2), startsWith("docker pull " + shellArg("in-inner")));
        assertThat(calls.get(3), startsWith("docker pull " + shellArg("back-in-outer")));
        assertThat(calls.get(4), startsWith("nerdctl pull " + shellArg("after")));
    }

    @Test
    void declarativeDockerfileUsesSelectedClient() throws Throwable {
        Path fakeBin = Files.createDirectory(tempDir.resolve("bin-declarative"));
        Path logFile = tempDir.resolve("calls-declarative.log");
        createFakeClients(fakeBin, logFile);

        story.then(r -> {
            GlobalConfig.get().setContainerClient(ContainerClient.NERDCTL);
            GlobalConfig.get().save();
            r.jenkins.getGlobalNodeProperties().add(new EnvironmentVariablesNodeProperty(
                    new EnvironmentVariablesNodeProperty.Entry("PATH+FAKE", fakeBin.toString())));

            WorkflowJob job = r.createProject(WorkflowJob.class, "decl-dockerfile");
            // Create Dockerfile in the workspace, then run a real sandboxed Declarative pipeline.
            // withDockerContainer stops afterward because no real daemon is running; we verify the build command line.
            job.setDefinition(new CpsFlowDefinition(
                    "pipeline {\n"
                            + "  agent {\n"
                            + "    node { label 'built-in' }\n"
                            + "  }\n"
                            + "  stages {\n"
                            + "    stage('Prepare') {\n"
                            + "      steps { writeFile file: 'Dockerfile', text: 'FROM scratch\\n' }\n"
                            + "    }\n"
                            + "    stage('Build') {\n"
                            + "      agent { dockerfile { reuseNode true } }\n"
                            + "      steps { echo 'built' }\n"
                            + "    }\n"
                            + "  }\n"
                            + "}",
                    true));
            WorkflowRun run = job.scheduleBuild2(0).get();
            // Even if withDockerContainer fails without a real daemon, dockerfile build must have invoked nerdctl.
            assertTrue(run.getResult() == Result.SUCCESS || run.getResult() == Result.FAILURE);
            r.assertLogContains("nerdctl build -t ", run);
            r.assertLogNotContains("docker build -t ", run);
        });

        List<String> calls = readCalls(logFile);
        assertThat(calls, hasItem(startsWith("nerdctl build -t ")));
        assertThat(calls, not(hasItem(startsWith("docker build "))));
    }

    private static void createFakeClients(Path dir, Path logFile) throws IOException {
        for (String name : List.of("docker", "podman", "nerdctl")) {
            if (Functions.isWindows()) {
                Path script = dir.resolve(name + ".cmd");
                String content = "@echo off\r\n"
                        + ">> \"" + logFile.toString() + "\" echo " + name + " %*\r\n"
                        + "if \"%~1\"==\"run\" (\r\n"
                        + "  echo cid-" + name + "-123\r\n"
                        + ") else if \"%~1\"==\"port\" (\r\n"
                        + "  echo 0.0.0.0:8080\r\n"
                        + ") else (\r\n"
                        + "  echo " + name + "-ok\r\n"
                        + ")\r\n"
                        + "exit /b 0\r\n";
                Files.writeString(script, content, StandardCharsets.US_ASCII);
            } else {
                Path script = dir.resolve(name);
                String content = "#!/bin/sh\n"
                        + "printf '%s %s\\n' '" + name + "' \"$*\" >> '" + logFile.toString().replace("'", "'\"'\"'") + "'\n"
                        + "if [ \"$1\" = \"run\" ]; then\n"
                        + "  echo 'cid-" + name + "-123'\n"
                        + "elif [ \"$1\" = \"port\" ]; then\n"
                        + "  echo '0.0.0.0:8080'\n"
                        + "else\n"
                        + "  echo '" + name + "-ok'\n"
                        + "fi\n"
                        + "exit 0\n";
                Files.writeString(script, content, StandardCharsets.UTF_8);
                script.toFile().setExecutable(true);
            }
        }
    }

    private static List<String> readCalls(Path logFile) throws IOException {
        return Files.readAllLines(logFile, StandardCharsets.UTF_8).stream()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    /**
     * POSIX shells strip outer quotes before invoking an executable, whereas Windows {@code cmd.exe}
     * passes literal double quotes through {@code %*}.
     */
    private static String shellArg(String value) {
        return Functions.isWindows() ? "\"" + value + "\"" : value;
    }

    private static String escapeGroovy(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }
}
