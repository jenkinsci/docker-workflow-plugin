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
import static org.hamcrest.core.AnyOf.anyOf;
import static org.hamcrest.core.IsNot.not;
import static org.hamcrest.core.StringContains.containsString;
import static org.hamcrest.core.StringRegularExpression.matchesRegex;
import static org.jenkinsci.plugins.docker.workflow.DockerTestUtil.assumeDocker;
import static org.jenkinsci.plugins.docker.workflow.DockerTestUtil.assumeNotWindows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.model.Result;
import hudson.util.StreamTaskListener;
import hudson.util.VersionNumber;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import org.apache.commons.io.FileUtils;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.client.DockerClient;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class DockerDSLTest {

    @RegisterExtension
    private static final BuildWatcherExtension buildWatcher = new BuildWatcherExtension();
    @RegisterExtension
    private final JenkinsSessionExtension story = new JenkinsSessionExtension();

    @Test
    void firstDoNoHarm() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition("semaphore 'wait'", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
        });
        story.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
                assertEquals(Collections.<String>emptySet(), grep(b.getRootDir(), "org.jenkinsci.plugins.docker.workflow.Docker"));
                SemaphoreStep.success("wait/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
        });
    }
    // TODO copied from BindingStepTest, should be made into a utility in Jenkins test harness perhaps (or JenkinsRuleExt as a first step)
    private static Set<String> grep(File dir, String text) throws IOException {
        Set<String> matches = new TreeSet<>();
        grep(dir, text, "", matches);
        return matches;
    }
    private static void grep(File dir, String text, String prefix, Set<String> matches) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return;
        }
        for (File kid : kids) {
            String qualifiedName = prefix + kid.getName();
            if (kid.isDirectory()) {
                grep(kid, text, qualifiedName + "/", matches);
            } else {
                try {
                    if (FileUtils.readFileToString(kid, StandardCharsets.UTF_8).contains(text)) {
                        matches.add(qualifiedName);
                    }
                } catch (FileNotFoundException | NoSuchFileException x) {
                    // ignore, e.g. tmp file
                }
            }
        }
    }

    @Test
    void inside() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        def r = docker.image('httpd:2.4.62').inside {
                          semaphore 'wait'
                          sh 'cat /usr/local/apache2/conf/extra/httpd-userdir.conf'
                          42
                        }; echo "the answer is ${r}\"""", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
        });
        story.then(j -> {
                SemaphoreStep.success("wait/1", null);
            WorkflowJob p = j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
            j.assertLogContains("Require method GET POST OPTIONS",
                j.assertBuildStatusSuccess(j.waitForCompletion(b)));
            j.assertLogContains("the answer is 42", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/488")
    @Test
    void insideIgnoresVolumeWithImageName() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          sh 'docker rmi bash || true; docker volume rm bash || true; docker volume create bash'
                          try {
                            docker.image('bash').inside {
                              sh 'echo inside the container'
                            }
                          } finally {
                            sh 'docker volume rm bash; docker rmi bash || true'
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("docker pull bash", b);
        });
    }

    @Issue("JENKINS-37987")
    @Test
    void entrypoint() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.image('maven:3.9.9-eclipse-temurin-17').inside {
                          sh 'mvn -version'
                        }""", true));

            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
        });
    }

    @Test
    void endpoints() throws Throwable {
        story.then(j -> {
                assumeNotWindows();

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.withServer('tcp://host:1234') {
                          docker.withRegistry('https://docker.my.com/') {
                            semaphore 'wait'
                            sh 'echo would be connecting to $DOCKER_HOST'
                            echo "image name is ${docker.image('whatever').imageName()}"
                          }
                        }""", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
        });
        story.then(j -> {
                SemaphoreStep.success("wait/1", null);
            WorkflowJob p = j.jenkins.getItemByFullName("prj", WorkflowJob.class);
            WorkflowRun b = j.assertBuildStatusSuccess(j.waitForCompletion(p.getLastBuild()));
            j.assertLogContains("would be connecting to tcp://host:1234", b);
            j.assertLogContains("image name is docker.my.com/whatever", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/390")
    @Test
    void nullRegistryUrl() throws Throwable {
        story.then(j -> {
                assumeNotWindows();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.withRegistry(null) {
                          echo "image name is ${docker.image('whatever').imageName()}"
                        }
                        docker.withRegistry('https://docker.my.com/') {
                          docker.withRegistry('') {
                            echo "nested image name is ${docker.image('whatever').imageName()}"
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("image name is whatever", b);
            j.assertLogContains("nested image name is whatever", b);
            j.assertLogNotContains("null/whatever", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/729")
    @Test
    void dockerHubDoesNotPrefixOtherRegistries() throws Throwable {
        story.then(j -> {
                assumeNotWindows();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.withRegistry('https://index.docker.io/v1/') {
                          echo "ecr is ${docker.image('public.ecr.aws/docker/library/ruby:3').imageName()}"
                          echo "local is ${docker.image('localhost:5000/foo').imageName()}"
                          echo "hub is ${docker.image('library/ruby:3').imageName()}"
                        }
                        docker.withRegistry('https://mirror.my.com/') {
                          echo "mirrored is ${docker.image('quay.io/foo/bar').imageName()}"
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("ecr is public.ecr.aws/docker/library/ruby:3", b);
            j.assertLogContains("local is localhost:5000/foo", b);
            j.assertLogContains("hub is index.docker.io/library/ruby:3", b);
            j.assertLogContains("mirrored is mirror.my.com/quay.io/foo/bar", b);
        });
    }

    @Test
    void runArgs() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          def img = docker.image('httpd:2.4.62')
                          img.run().stop()
                          img.run('--memory-swap=-1').stop()
                          img.withRun {}
                          img.withRun('--memory-swap=-1') {}
                          img.inside {}
                          img.inside('--memory-swap=-1') {}
                        }""", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
        });
    }

    @Test
    void withRun() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        def r = docker.image('httpd:2.4.62').withRun {c ->
                          semaphore 'wait'
                          sh "docker exec ${c.id} cat /usr/local/apache2/conf/extra/httpd-userdir.conf"
                          42
                        }; echo "the answer is ${r}\"""", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
        });
        story.then(j -> {
                SemaphoreStep.success("wait/1", null);
            WorkflowJob p = j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
            j.assertLogContains("Require method GET POST OPTIONS",
                j.assertBuildStatusSuccess(j.waitForCompletion(b)));
            j.assertLogContains("the answer is 42", b);
        });
    }

    @Test
    void withRunCommand() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                        " docker.image('maven:3.9.9-eclipse-temurin-17').withRun(\"--entrypoint mvn\", \"-version\") {c ->\n" +
                                "  sh \"docker logs ${c.id}\"" +
                                "}", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
        });
    }

    @Test
    void build() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          writeFile file: 'stuff1', text: 'hello'
                          writeFile file: 'stuff2', text: 'world'
                          writeFile file: 'stuff3', text: env.BUILD_NUMBER
                          writeFile file: 'Dockerfile', text: '# This is a test.\\n\\nFROM hello-world\\nCOPY stuff1 /\\nCOPY stuff2 /\\nCOPY stuff3 /\\n'
                          def built = docker.build 'hello-world-stuff'
                          echo "built ${built.id}"
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);

                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff", ".Id");
            j.assertLogContains("built hello-world-stuff", b);
            j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12),
                b);

            b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                String descendantImageId2 = client.inspect(new EnvVars(), "hello-world-stuff", ".Id");
            j.assertLogContains("built hello-world-stuff", b);
            j.assertLogContains(descendantImageId2.replaceFirst("^sha256:", "").substring(0, 12),
                b);
        });
    }

    @Test
    void buildWithMultiStage() throws Throwable {
        story.then(j -> {
                assumeDocker(DockerTestUtil.DockerOsMode.LINUX, new VersionNumber("17.05"));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          sh 'mkdir -p child'
                          writeFile file: 'child/stuff1', text: 'hello'
                          writeFile file: 'child/stuff2', text: 'world'
                          writeFile file: 'child/stuff3', text: env.BUILD_NUMBER
                          writeFile file: 'child/Dockerfile.other', \
                        text: '# This is a test.\\n\\nFROM hello-world AS one\\nARG stuff4=4\\nARG stuff5=5\\nCOPY stuff1 /\\nFROM scratch\\nCOPY --from=one /stuff1 /\\nCOPY stuff2 /\\nCOPY stuff3 /\\n'
                          def built = docker.build 'hello-world-stuff-arguments', '-f child/Dockerfile.other --build-arg stuff4=build4 --build-arg stuff5=build5 child'
                          echo "built ${built.id}"
                        }""", true));

// Note the absence '--pull' in the above docker build ags as compared to other tests.
// This is due to a Docker bug: https://github.com/docker/for-mac/issues/1751
// It can be re-added when that is fixed

            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);
                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff-arguments", ".Id");
            j.assertLogContains("built hello-world-stuff-arguments", b);
            j.assertLogNotContains(" --no-cache ", b);
            j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12),
                b);
            j.assertLogContains(" --build-arg stuff4=build4 ", b);
            j.assertLogContains(" --build-arg stuff5=build5 ", b);
        });
    }

    @Test
    void buildArguments() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          sh 'mkdir -p child'
                          writeFile file: 'child/stuff1', text: 'hello'
                          writeFile file: 'child/stuff2', text: 'world'
                          writeFile file: 'child/stuff3', text: env.BUILD_NUMBER
                          writeFile file: 'child/Dockerfile.other', text: '# This is a test.\\n\\nFROM hello-world\\nARG stuff4=4\\nARG stuff5=5\\nCOPY stuff1 /\\nCOPY stuff2 /\\nCOPY stuff3 /\\n'
                          def built = docker.build 'hello-world-stuff-arguments', '-f child/Dockerfile.other --pull --build-arg stuff4=build4 --build-arg stuff5=build5 child'
                          echo "built ${built.id}"
                        }""", true));

            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);
                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff-arguments", ".Id");
            j.assertLogContains("built hello-world-stuff-arguments", b);
            j.assertLogContains(" --pull ", b);
            j.assertLogNotContains(" --no-cache ", b);
            j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12),
                b);
            j.assertLogContains(" --build-arg stuff4=build4 ", b);
            j.assertLogContains(" --build-arg stuff5=build5 ", b);
        });
    }

    @Test
    void withTool() throws Throwable {
        story.then(j -> {
                assumeDocker();
                assumeTrue(new File("/usr/bin/docker").canExecute()); // TODO generalize to find docker in $PATH
            j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(
                new DockerTool("default", "/usr", Collections.emptyList()));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.withTool('default') {
                          docker.image('httpd:2.4.62').withRun {}
                          sh 'echo PATH=$PATH'
                        }""", true));
            j.assertLogContains("PATH=/usr/bin:", j.assertBuildStatusSuccess(p.scheduleBuild2(0)));
        });
    }

    @Issue("JENKINS-65728")
    @Test
    void withToolAddsHomeToPath() throws Throwable {
        story.then(j -> {
                assumeNotWindows();
            j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(
                new DockerTool("static", "/opt/docker-static",
                    Collections.emptyList()));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        docker.withTool('static') {
                          sh 'echo PATH=$PATH'
                        }""", true));
            j.assertLogContains("PATH=/opt/docker-static/bin:/opt/docker-static:",
                j.assertBuildStatusSuccess(p.scheduleBuild2(0)));
        });
    }

    @Test
    void tag() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                             try { sh 'docker rmi busybox:test my.registry.com/busybox:test' } catch (Exception e) {}
                             def busybox = docker.image('busybox');
                             busybox.pull();
                             // tag it
                             busybox.tag('test', /* ignored but to test that the argument is accepted */false);
                             // assert that the tag exists
                             sh 'docker inspect busybox:test'
                             // retag it
                             busybox.tag('test');
                             // retag it with new image name
                             busybox.tag('test', /* ignored but to test that the argument is accepted */ false, 'my.registry.com/busybox');
                             // assert that the tag exists
                             sh 'docker inspect my.registry.com/busybox:test'
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
        });
    }

    @Issue("JENKINS-44234")
    @Test
    void tagAfterRegistryPull() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          // what a pull inside withRegistry leaves behind: only the registry-qualified name
                          sh 'docker pull busybox && docker tag busybox docker.example.com/jenkins-44234:1 && (docker rmi jenkins-44234:1 || true)'
                          try {
                            docker.withRegistry('https://docker.example.com/') {
                              docker.image('jenkins-44234:1').tag('2')
                            }
                            sh 'docker image inspect -f . docker.example.com/jenkins-44234:2'
                          } finally {
                            sh 'docker rmi docker.example.com/jenkins-44234:1 docker.example.com/jenkins-44234:2 || true'
                          }
                        }""", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
        });
    }

    @Test
    @Issue("JENKINS-53866")
    void tagImageNameInjection() throws Throwable {
        story.then(j -> {
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                             docker.image('busybox').tag('test', false, "other/busybox\\necho haxored")
                        }""", true));
            WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
            String log = JenkinsRule.getLog(b);
            assertThat(log, not(matchesRegex("^haxored")));
            assertThat(log, anyOf(containsString("Name must follow the pattern"), containsString("Bad imageName format")));
        });
    }

    @Test
    @Issue("SECURITY-1878")
    void tagInjection() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                             try { sh 'docker rmi busybox:test' } catch (Exception e) {}
                             def busybox = docker.image('busybox');
                             busybox.pull();
                             // tag it
                             busybox.tag("test\\necho haxored", false);
                        }""", true));
            WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
                final String log = JenkinsRule.getLog(b);
                assertThat(log, not(matchesRegex("^haxored")));
                assertThat(log, containsString("ERROR: Tag must follow the pattern"));
        });
    }

    @Test
    @Issue("JENKINS-57366")
    void imageInjectionOr() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                             try { sh 'docker rmi busybox:test' } catch (Exception e) {}
                             def busybox = docker.image('busybox|echo haxored');
                             busybox.pull();
                        }""", true));
            WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
                final String log = JenkinsRule.getLog(b);
                assertThat(log, not(matchesRegex("^haxored")));
                assertThat(log, containsString("ERROR: Name must follow the pattern"));
        });
    }

    @Test
    void run() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                             def busybox = docker.image('busybox');
                             busybox.run('--tty', 'echo "Hello"').stop();
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("Hello", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/650")
    @Test
    void runOnWindows() throws Throwable {
        story.then(j -> {
                DockerTestUtil.assumeWindows();
                DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);
                String releaseTag = DockerTestUtil.getWindowsImageTag();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  def c = docker.image('mcr.microsoft.com/windows/nanoserver:" + releaseTag + "').run('', 'ping -t 127.0.0.1')\n" +
                        "  echo \"container id is [${c.id}]\"\n" +
                        "  c.stop()\n" +
                    "}", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                assertThat(JenkinsRule.getLog(b), matchesRegex("(?s).*container id is \\[[0-9a-f]{64}\\].*"));
        });
    }

    @Test
    void port() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          def img = docker.image('httpd:2.4.62')
                          def port = img.withRun('-p 12345:80') { c -> c.port(80) }
                          echo "container running on ${port}"\
                        }""", true));
            WorkflowRun r = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("container running on 0.0.0.0:12345", r);
        });
    }

    @Test
    void containerInspect() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          docker.image('busybox').withRun('', 'sleep 60') { c ->
                            echo "status: ${c.inspect('{{.State.Status}} {{.Config.Image}}')}"
                            echo "id matches: ${c.inspect().contains(c.id)}"
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("status: running busybox", b);
            j.assertLogContains("id matches: true", b);
        });
    }

    @Issue("JENKINS-39746")
    @Test
    void containerExec() throws Throwable {
        story.then(j -> {
                assumeDocker();
                assumeNotWindows();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          docker.image('busybox').withRun('', 'sleep 60') { c ->
                            echo "the answer is ${c.exec('echo 42')}"
                            echo "piped: ${c.exec('echo one two | wc -w')}"
                            def quoted = c.exec('echo "a  b" \\'$HOME\\'')
                            echo "quoted: ${quoted}"
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("the answer is 42", b);
            j.assertLogContains("piped: 2", b);
            j.assertLogContains("quoted: a  b $HOME", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/494")
    @Test
    void runWithRegistry() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          sh 'docker pull busybox && docker tag busybox docker.example.com/jenkins-494 && (docker rmi jenkins-494 || true)'
                          try {
                            docker.withRegistry('https://docker.example.com/') {
                              docker.image('jenkins-494').withRun('', 'echo hello') {}
                            }
                          } finally {
                            sh 'docker rmi docker.example.com/jenkins-494'
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("docker run -d docker.example.com/jenkins-494 echo hello", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/551")
    @Test
    void logs() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          docker.image('busybox').withRun('', 'printf %s%s logs- 551') { c ->
                            sh "docker wait ${c.id}"
                            c.logs()
                            c.logs('--tail 1')
                          }
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("logs-551", b);
            j.assertLogContains("docker logs --tail 1", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/506")
    @Test
    void exists() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          docker.image('busybox').pull()
                          echo "busybox exists: ${docker.image('busybox').exists()}"
                          echo "missing image exists: ${docker.image('jenkins-506-missing').exists()}"
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("busybox exists: true", b);
            j.assertLogContains("missing image exists: false", b);
        });
    }

    @Test
    void quietPull() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          docker.image('busybox').pull(true)
                          docker.image('busybox').pull()
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("docker pull -q busybox", b);
            j.assertLogContains("docker pull busybox", b);
        });
    }

    @Test
    void remove() throws Throwable {
        story.then(j -> {
                assumeDocker();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    """
                        node {
                          sh 'docker pull busybox && docker tag busybox jenkins-142-remove && docker tag busybox jenkins-142-local'
                          docker.image('jenkins-142-remove').remove()
                          echo "removed exists: ${docker.image('jenkins-142-remove').exists()}"
                          docker.withRegistry('https://docker.example.com/') {
                            docker.image('jenkins-142-local').remove()
                          }
                          echo "local exists: ${docker.image('jenkins-142-local').exists()}"
                          echo "busybox exists: ${docker.image('busybox').exists()}"
                        }""", true));
            WorkflowRun b = j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            j.assertLogContains("removed exists: false", b);
            j.assertLogContains("local exists: false", b);
            j.assertLogContains("busybox exists: true", b);
        });
    }
}
