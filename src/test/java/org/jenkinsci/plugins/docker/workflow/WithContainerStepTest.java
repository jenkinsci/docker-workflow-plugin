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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.google.common.collect.ImmutableSet;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.FileParameterValue;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.slaves.DumbSlave;
import hudson.util.ArgumentListBuilder;
import hudson.util.Secret;
import hudson.util.StreamTaskListener;
import hudson.util.VersionNumber;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.apache.commons.fileupload.FileItem;
import org.apache.commons.io.FileUtils;
import org.hamcrest.Matchers;
import org.jenkinsci.lib.configprovider.ConfigProvider;
import org.jenkinsci.lib.configprovider.model.Config;
import org.jenkinsci.plugins.configfiles.custom.CustomConfig;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.client.DockerClient;
import org.jenkinsci.plugins.durabletask.BourneShellScript;
import org.jenkinsci.plugins.plaincredentials.impl.FileCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.SimpleCommandLauncher;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;
import org.kohsuke.stapler.DataBoundConstructor;


class WithContainerStepTest {

    @RegisterExtension
    private static final BuildWatcherExtension buildWatcher = new BuildWatcherExtension();
    @RegisterExtension
    private final JenkinsSessionExtension story = new JenkinsSessionExtension();
    @TempDir
    private File tmp;
    @AutoClose
    private final LogRecorder logging = new LogRecorder();

    @Test
    void configRoundTrip() throws Throwable {
        story.then(j -> {
                WithContainerStep s1 = new WithContainerStep("java");
                s1.setArgs("--link db:db");
            j.assertEqualDataBoundBeans(s1, new StepConfigTester(j).configRoundTrip(s1));
            j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(
                new DockerTool("docker15", "/usr/local/docker15", Collections.emptyList()));
                s1.setToolName("docker15");
            j.assertEqualDataBoundBeans(s1, new StepConfigTester(j).configRoundTrip(s1));
        });
    }

    @Test
    void basics() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('httpd:2.4.59') {
                            sh 'cp /usr/local/apache2/conf/extra/httpd-userdir.conf .; ls -la'
                          }
                          sh 'ls -la; cat *.conf'
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("Require method GET POST OPTIONS", b);
        });
    }

    @Test
    void execAsAgentUser() throws Throwable {
        story.then(j -> {
            DockerTestUtil.assumeDocker();
            DockerTestUtil.assumeNotWindows();
            WithContainerStep.EXEC_AS_AGENT_USER = true;
            try {
                WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          def agentUid = sh(script: 'id -u', returnStdout: true).trim()
                          docker.image('ubuntu:noble').inside {
                            def stepUid = sh(script: 'id -u', returnStdout: true).trim()
                            def mainUid = sh(script: 'stat -c %u /proc/1', returnStdout: true).trim()
                            echo "step uid matches agent: ${stepUid == agentUid}, container started as uid ${mainUid}"
                          }
                        }""", true));
                WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                j.assertLogContains("step uid matches agent: true, container started as uid 0", b);
            } finally {
                WithContainerStep.EXEC_AS_AGENT_USER = false;
            }
        });
    }

    @Issue("JENKINS-54389")
    @Test
    void slowEntrypoint() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          writeFile file: 'entrypoint.sh', text: '#!/bin/sh\\nsleep 2\\nexec "$@"\\n'
                          writeFile file: 'Dockerfile', text: 'FROM ubuntu:noble\\nCOPY entrypoint.sh /entrypoint.sh\\nRUN chmod +x /entrypoint.sh\\nENTRYPOINT ["/entrypoint.sh"]\\n'
                          docker.build('slow-entrypoint').inside {
                            sh 'echo ran inside'
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("ran inside", b);
            j.assertLogNotContains("didn't run the expected command", b);
        });
    }

    @Issue("JENKINS-37719")
    @Disabled //Not working locally for cert release
    @Test
    void hungDaemon() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
                int rc = sudo("pgrep", "dockerd");
            assumeTrue(rc == 0,
                "we are in an interactive environment and can pause dockerd");
                logging.record("org.jenkinsci.plugins.workflow.support.concurrent.Timeout", Level.FINE); // TODO use Timeout.class when workflow-support 2.13+
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          timeout(time: 20, unit: 'SECONDS') {
                            withDockerContainer('httpd:2.4.59') {
                              sh 'sleep infinity'
                            }
                          }
                        }""", true));
                int origTimeout = DockerClient.CLIENT_TIMEOUT;
                DockerClient.CLIENT_TIMEOUT = 10;
                try {
                    WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                    j.waitForMessage("+ sleep infinity", b);
                    rc = sudo("killall", "-STOP", "dockerd");
                    assumeTrue(rc == 0, "could suspend dockerd");
                    try {
                        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b));
                    } finally {
                        rc = sudo("killall", "-CONT", "dockerd");
                        assumeTrue(rc == 0, "could resume dockerd");
                    }
                } finally {
                    DockerClient.CLIENT_TIMEOUT = origTimeout;
                }
        });
    }

    /**
     * Runs a sudo command, giving up after 15s since a password prompt would otherwise hang the test.
     * @return the exit code
     */
    private static int sudo(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("sudo");
        cmd.add("-n"); // fail rather than prompt for a password
        cmd.addAll(Arrays.asList(args));
        Process proc = new ProcessBuilder(cmd).inheritIO().start();
        if (!proc.waitFor(15, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            assumeTrue(false, "timed out running " + cmd);
        }
        return proc.exitValue();
    }

    @Test
    void stop() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                    node {
                      withDockerContainer('ubuntu:kinetic-20220602') {
                        sh '''
                          trap 'echo got SIGTERM' TERM
                          trap 'echo running cleanup; exit 99' EXIT
                          echo sleeping now with JENKINS_SERVER_COOKIE=$JENKINS_SERVER_COOKIE
                          sleep 999
                        '''
                      }
                    }""", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("sleeping now", b);
                b.doStop();
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b));
            j.assertLogContains("got SIGTERM", b);
            j.assertLogContains("running cleanup", b);
        });
    }

    @Test
    void death() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
                logging.record(BourneShellScript.class, Level.FINE);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('httpd:2.4.54-alpine') {
                            sh "set -e; sleep 5; ps -e -o pid,args | egrep '${pwd tmp: true}/durable-.+/script.sh' | fgrep -v grep | sort -n | tr -s ' ' | cut -d ' ' -f2 | xargs kill -9"
                          }
                        }""", true));
                Field hci = BourneShellScript.class.getDeclaredField("HEARTBEAT_CHECK_INTERVAL");
                hci.setAccessible(true);
                int orig = (int) hci.get(null);
                hci.set(null, 5);
                try {
                    WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0).get());
                    j.assertLogContains("script returned exit code -1", b);
                } finally {
                    hci.set(null, orig);
                }
        });
    }

    @Test
    void restart() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('httpd:2.4.59') {
                            semaphore 'wait'
                            sh 'cat /usr/local/apache2/conf/extra/httpd-userdir.conf'
                          }
                        }""", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
        });
        story.then(j -> {
                SemaphoreStep.success("wait/1", null);
            WorkflowJob p = j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
            j.assertLogContains("Require method GET POST OPTIONS",
                j.assertBuildStatusSuccess(j.waitForCompletion(b)));
        });
    }

    @Issue("JENKINS-32943")
    @Test
    void fileCredentials() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            File f = newFile(tmp, "some-file");
                FileUtils.write(f, "some-content\n");
                FileItem fi = new FileParameterValue.FileItemImpl(f);
                FileCredentialsImpl fc = new FileCredentialsImpl(CredentialsScope.GLOBAL, "secretfile", "", fi, fi.getName(), (SecretBytes) null);
            CredentialsProvider.lookupStores(j.jenkins).iterator().next()
                .addCredentials(Domain.global(), fc);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('ubuntu') {
                            withCredentials([file(credentialsId: 'secretfile', variable: 'FILE')]) {
                              sh 'cat "$FILE"'
                            }
                          }
                          withCredentials([file(credentialsId: 'secretfile', variable: 'FILE')]) {
                            withDockerContainer('ubuntu') {
                              sh 'tr "a-z" "A-Z" < "$FILE"'
                            }
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("some-content", b);
            j.assertLogContains("SOME-CONTENT", b);
        });
    }

    @Issue("JENKINS-27152")
    @Test
    void configFile() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            ConfigProvider configProvider = j.jenkins.getExtensionList(ConfigProvider.class)
                .get(CustomConfig.CustomConfigProvider.class);
                String id = configProvider.getProviderId() + "myfile";
                Config config = new CustomConfig(id, "My File", "", "some-content");
                configProvider.save(config);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                    "  withDockerContainer('ubuntu') {\n" +
                        "  wrap([$class: 'ConfigFileBuildWrapper', managedFiles: [[fileId: '" + config.id + "', variable: 'FILE']]]) {\n" +
                        "    sh 'cat \"$FILE\"'\n" +
                        "  }\n" +
                    "  }\n" +
                    "  wrap([$class: 'ConfigFileBuildWrapper', managedFiles: [[fileId: '" + config.id + "', variable: 'FILE']]]) {\n" +
                    "    withDockerContainer('ubuntu') {\n" +
                    "      sh 'tr \"a-z\" \"A-Z\" < \"$FILE\"'\n" +
                    "    }\n" +
                    "  }\n" +
                    "}", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("some-content", b);
            j.assertLogContains("SOME-CONTENT", b);
        });
    }

    @Issue("JENKINS-33510")
    @Test
    void cd() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.LINUX, new VersionNumber("17.12"));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('ubuntu') {
                            sh 'mkdir subdir && echo somecontent > subdir/file'
                            dir('subdir') {
                              sh 'pwd; tr "a-z" "A-Z" < file'
                            }
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("SOMECONTENT", b);
        });
    }

    // A step that launches in its own working directory, as SCMs do, rather than through sh,
    // whose durable task creates that directory on the host first.
    @Test
    void cdIntoDirectoryOnlyInContainer() throws Throwable {
        story.then(j -> {
            DockerTestUtil.assumeDocker(); // older versions take the sh -c "cd …" path instead of --workdir
            String dir = "/tmp/only-in-container-" + UUID.randomUUID();
            assumeTrue(!new File(dir).exists());
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "  withDockerContainer('ubuntu') {\n" +
                "    sh 'mkdir -p " + dir + "'\n" +
                "    dir('" + dir + "') {\n" +
                "      pwdWithLauncher()\n" +
                "    }\n" +
                "  }\n" +
                "}", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("launched in " + dir, b);
            if (new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null).isPodman()) {
                j.assertLogContains("exec --workdir " + dir,
                    b); // podman's own --workdir (1.0.0+), not Docker's 17.12 gate
                j.assertLogNotContains("sh -c 'cd ", b);
            }
        });
    }
    public static final class PwdWithLauncher extends Step {

        @DataBoundConstructor
        public PwdWithLauncher() {
        }
        @Override public StepExecution start(StepContext context) throws Exception {
            return new Execution(context);
        }
        private static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
            Execution(StepContext context) {
                super(context);
            }
            @Override protected Void run() throws Exception {
                FilePath pwd = getContext().get(FilePath.class);
                Launcher.ProcStarter ps = getContext().get(Launcher.class).launch()
                    .pwd(pwd).cmds("sh", "-c", "echo launched in $(pwd)")
                    .stdout(getContext().get(TaskListener.class));
                if (ps.join() != 0) {
                    throw new IOException("failed to run pwd in " + pwd);
                }
                return null;
            }
        }
        @TestExtension("cdIntoDirectoryOnlyInContainer") public static final class DescriptorImpl extends StepDescriptor {
            @Override public String getFunctionName() {
                return "pwdWithLauncher";
            }
            @Override public Set<? extends Class<?>> getRequiredContext() {
                return ImmutableSet.of(FilePath.class, Launcher.class, TaskListener.class);
            }
        }
    }

    @Disabled("TODO reproducible")
    @Issue("JENKINS-40101")
    @Test
    void wheezy() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          withDockerContainer('debian:wheezy') {
                            sh 'sleep 30s && echo ran OK'
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("ran OK", b);
        });
    }

    @Issue("JENKINS-56674")
    @Test
    void envMasking() throws Throwable {
        story.then(j -> {
            DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                """
                    node {
                      withDockerContainer('ubuntu') {
                        stepWithLauncher false
                        stepWithLauncher true
                      }
                    }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("hello from some step", b);
            j.assertLogContains("goodbye from ******** step", b);
            j.assertLogContains("goodbye from mystery step", b);
            j.assertLogNotContains("s3cr3t", b);
        });
    }
    public static final class StepWithLauncher extends Step {
        public final boolean masking;
        @DataBoundConstructor public StepWithLauncher(boolean masking) {
            this.masking = masking;
        }
        @Override public StepExecution start(StepContext context) throws Exception {
            return new Execution(context, masking);
        }
        private static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
            private final boolean masking;
            Execution(StepContext context, boolean masking) {
                super(context);
                this.masking = masking;
            }
            @Override protected Void run() throws Exception {
                Launcher.ProcStarter ps = getContext().get(Launcher.class).launch();
                ps.envs("SENSITIVE=s3cr3t");
                if (masking) {
                    ps.cmds(new ArgumentListBuilder("echo", "goodbye", "from").addMasked(Secret.fromString("mystery")).add("step"));
                } else {
                    ps.cmds("echo", "hello", "from", "some", "step");
                }
                ps.stdout(getContext().get(TaskListener.class));
                if (ps.join() != 0) {
                    throw new IOException("failed to run echo");
                }
                return null;
            }
        }
        @TestExtension("envMasking") public static final class DescriptorImpl extends StepDescriptor {
            @Override public String getFunctionName() {
                return "stepWithLauncher";
            }
            @Override public Set<? extends Class<?>> getRequiredContext() {
                return ImmutableSet.of(Launcher.class, TaskListener.class);
            }
        }
    }

    @Issue("JENKINS-52264")
    @Test
    void removeInvalidEnvVars() throws Throwable {
        story.then(j -> {
            DockerTestUtil.assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                    "  withDockerContainer('ubuntu') {\n" +
                    "    removeInvalidEnvVarsStep([]) \n" + //without envVars to overwrite
                    "    removeInvalidEnvVarsStep([\"other=only_valid_value\"]) \n" + //only valid envVar
                    "    removeInvalidEnvVarsStep([\"=\", \"other=with_empty_var\"]) \n" + //with empty variable
                    "    removeInvalidEnvVarsStep([\"PATH=ignored_value\", \"other=with_path\"]) \n" + //with PATH variable
                    "    removeInvalidEnvVarsStep([\"=\", \"PATH=ignored_value\", \"other=with_path_and_empty\"]) \n" + //both invalid variables
                    "  }\n" +
                    "}", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("working with empty environment.", b);
            j.assertLogContains("only_valid_value", b);
            j.assertLogContains("with_empty_var", b);
            j.assertLogContains("with_path", b);
            j.assertLogContains("with_path_and_empty", b);
            j.assertLogNotContains("ignored_value", b);
        });
    }
    public static final class RemoveInvalidEnvVarsStep extends Step {
        public final Collection<String> envVars;
        @DataBoundConstructor public RemoveInvalidEnvVarsStep(Collection<String> envVars) {
            this.envVars = envVars;
        }
        @Override public StepExecution start(StepContext context) throws Exception {
            return new Execution(context, envVars);
        }
        private static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
            private final Collection<String> envVars;
            Execution(StepContext context, Collection<String> envVars) {
                super(context);
                this.envVars = envVars;
            }
            @Override protected Void run() throws Exception {
                Launcher.ProcStarter ps = getContext().get(Launcher.class).launch();
                ps.envs(envVars.toArray(new String[0]));
                ArgumentListBuilder args = new ArgumentListBuilder("sh", "-c");
                if(envVars.isEmpty()) {
                    args.add("echo working with empty environment.");
                } else {
                    args.add("printenv other && printenv PATH");
                }
                final int exitCode = ps
                    .cmds(args)
                    .stdout(getContext().get(TaskListener.class))
                    .join();
                if (exitCode != 0) {
                    throw new IOException("failed to run exec command with vars: "+envVars);
                }
                return null;
            }
        }
        @TestExtension("removeInvalidEnvVars") public static final class DescriptorImpl extends StepDescriptor {
            @Override public String getFunctionName() {
                return "removeInvalidEnvVarsStep";
            }
            @Override public Set<? extends Class<?>> getRequiredContext() {
                return ImmutableSet.of(Launcher.class, TaskListener.class);
            }
        }
    }

    @Issue("JENKINS-64608")
    @Test
    void runningInsideContainer() throws Throwable {
        story.then(j -> {
            DockerTestUtil.assumeDocker();
            assumeTrue(new File("/var/run/docker.sock").exists(), "have docker.sock");
            TaskListener taskListener = StreamTaskListener.fromStderr();
            Launcher.LocalLauncher launcher = new Launcher.LocalLauncher(taskListener);
            int status = launcher.launch().stdout(taskListener).
                pwd(new File(WithContainerStepTest.class.getResource("agent-with-docker/Dockerfile").toURI()).getParentFile()).
                cmds(DockerTool.getExecutable(null, null, null, null), "build", "-t", "agent-with-docker", ".").
                start().
                joinWithTimeout(DockerClient.CLIENT_TIMEOUT, TimeUnit.SECONDS, taskListener);
            assumeTrue(status == 0, "Built agent-with-docker image");
            DumbSlave s = new DumbSlave("dockerized", "/home/jenkins/agent",
                new SimpleCommandLauncher(
                    "docker run -i --rm --init -v /var/run/docker.sock:/var/run/docker.sock agent-with-docker java -jar /usr/share/jenkins/agent.jar"));
            j.jenkins.addNode(s);
            j.waitOnline(s);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                """
                    node('dockerized') {
                      sh 'which docker && docker version'
                      withDockerContainer('httpd:2.4.59') {
                        sh 'cp /usr/local/apache2/conf/extra/httpd-userdir.conf .; ls -la'
                      }
                      sh 'ls -la; cat *.conf'
                    }""", true));
            WorkflowRun b = j.buildAndAssertSuccess(p);
            j.assertLogContains("dockerized seems to be running inside container ", b);
        });
    }

    @Disabled("TODO currently broken in CI")
    @Issue("JENKINS-75102")
    @Test
    void windowsRunningWindowsContainerSpaceInPath() throws Throwable {
        // Launching batch scripts through cmd /c in docker exec gets tricky with special characters
        // By default, the path of the temporary Jenkins install and workspace have a space in a folder name and a prj@tmp folder
        story.then(j -> {
                DockerTestUtil.assumeWindows();
                DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);

                // Kernel must match when running Windows containers on docker on Windows
                String releaseTag = DockerTestUtil.getWindowsImageTag();

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  withDockerContainer('mcr.microsoft.com/windows/nanoserver:" + releaseTag
                        + "') { \n" +
                        "    bat 'echo ran OK' \n" +
                        "  }\n" +
                        "}", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("ran OK", b);
        });
    }

    @Issue("JENKINS-74912")
    @Test
    void windowsRunningWindowsContainerAlternateDriveWorkspace() throws Throwable {
        // Run with another drive ("D") if it is mounted
        story.then(j -> {
            DockerTestUtil.assumeWindows();
            DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);
            DockerTestUtil.assumeDrive('D');

            // Manually create instead of using a TempDir since not all executions will have the D drive mounted
            Path tempDir = Files.createTempDirectory(Path.of("D:/"), "j ws");
            tempDir.toFile().deleteOnExit();

            // Kernel must match when running Windows containers on docker on Windows
            String releaseTag = DockerTestUtil.getWindowsImageTag();

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                    "  ws('" + tempDir.toString().replace("\\", "\\\\") + "') {\n" +
                    "    withDockerContainer('mcr.microsoft.com/windows/nanoserver:" + releaseTag + "') { \n" +
                    "      bat 'echo bar > foo.txt' \n" +
                    "      bat 'echo ran OK' \n" +
                    "    }\n" +
                    "  }\n" +
                    "}", true));
            WithContainerStep.WINDOWS_MOUNT_WORKSPACE_DRIVE = true;
            try {
                WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                j.assertLogContains("ran OK", b);
                j.assertLogContains("mounting the whole drive", b);
                assertThat("Mounted workspace contains foo.txt", tempDir.resolve("foo.txt").toFile().exists(), is(true));
            } finally {
                WithContainerStep.WINDOWS_MOUNT_WORKSPACE_DRIVE = false;
            }
        });
    }

    /**
     * Windows image for the tests below, which need a Windows Docker host and an image with Windows PowerShell
     * (or PowerShell 7, with {@code -Ddocker.windows.powershell=pwsh}), so they only run when it is set, e.g.
     * {@code -Ddocker.windows.image=mcr.microsoft.com/windows/servercore:ltsc2022}.
     */
    private static String windowsImage() throws Exception {
        DockerTestUtil.assumeWindows();
        DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);
        String image = System.getProperty("docker.windows.image");
        assumeTrue(image != null, "-Ddocker.windows.image is set");
        return image;
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/764")
    @Test
    void windowsInterruptedStepKeepsContainerUsable() throws Throwable {
        story.then(j -> {
            String image = windowsImage();
            String powershell = System.getProperty("docker.windows.powershell", "powershell");
            logging.record(WithContainerStep.class, Level.FINE).capture(100);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                """
                node {
                  withDockerContainer('IMAGE') {
                    try {
                      timeout(time: 15, unit: 'SECONDS') {
                        bat 'echo sleeping now & ping -n 999 127.0.0.1 > nul'
                      }
                    } catch (e) {
                      echo 'timed out'
                    }
                    POWERSHELL 'if (Get-Process ping -ErrorAction SilentlyContinue) { throw "ping is still running" }; "no ping left"'
                  }
                }""".replace("IMAGE", image).replace("POWERSHELL", powershell), true));
            long start = System.nanoTime();
            WorkflowRun b = j.buildAndAssertSuccess(p);
            assertThat("timeout plus kill, not the 999s ping", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start), Matchers.lessThan(120L));
            j.assertLogContains("timed out", b);
            j.assertLogContains("no ping left", b);
            j.assertLogNotContains("failed to run ps", b);
            j.assertLogNotContains("Could not stop the processes", b);
            assertThat(logging.getMessages(), Matchers.hasItem(Matchers.containsString("killed processes in")));
            FilePath ws = j.jenkins.getWorkspaceFor(p);
            assertThat("nothing written inside the workspace", ws.child("@tmp").exists(), is(false));
            assertThat("script deleted after use", WithContainerStep.windowsKillDirectory(ws).list("kill-windows*.ps1").length, is(0));
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/764")
    @Test
    void windowsAbort() throws Throwable {
        story.then(j -> {
            String image = windowsImage();
            logging.record(WithContainerStep.class, Level.FINE).capture(100);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                """
                node {
                  withDockerContainer('IMAGE') {
                    bat 'echo sleeping now & ping -n 999 127.0.0.1 > nul'
                  }
                }""".replace("IMAGE", image), true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("sleeping now", b);
            long start = System.nanoTime();
            b.doStop();
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b));
            assertThat("aborted by the kill, not by workflow-job's escalation", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start), Matchers.lessThan(15L));
            j.assertLogNotContains("failed to run ps", b);
            j.assertLogNotContains("Could not stop the processes", b);
            assertThat(logging.getMessages(), Matchers.hasItem(Matchers.containsString("killed processes in")));
        });
    }

    private static File newFile(File parent, String child) throws IOException {
        File result = new File(parent, child);
        result.createNewFile();
        return result;
    }
}
