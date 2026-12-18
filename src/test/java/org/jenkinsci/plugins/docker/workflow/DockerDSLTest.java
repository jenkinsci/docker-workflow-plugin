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

import hudson.EnvVars;
import hudson.Launcher;
import hudson.model.Result;
import hudson.tools.ToolProperty;
import hudson.util.StreamTaskListener;
import hudson.util.VersionNumber;
import org.apache.commons.io.FileUtils;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.docker.workflow.client.DockerClient;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runners.model.Statement;
import org.jvnet.hudson.test.BuildWatcher;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.RestartableJenkinsRule;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.IsNot.not;
import static org.hamcrest.core.StringContains.containsString;
import static org.hamcrest.core.StringRegularExpression.matchesRegex;
import static org.jenkinsci.plugins.docker.workflow.DockerTestUtil.assumeDocker;
import static org.jenkinsci.plugins.docker.workflow.DockerTestUtil.assumeNotWindows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

public class DockerDSLTest {

    @ClassRule public static BuildWatcher buildWatcher = new BuildWatcher();
    @Rule public RestartableJenkinsRule story = new RestartableJenkinsRule();

    @Test public void firstDoNoHarm() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition("semaphore 'wait'", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
            }
        });
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                WorkflowJob p = story.j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
                assertEquals(Collections.<String>emptySet(), grep(b.getRootDir(), "org.jenkinsci.plugins.docker.workflow.Docker"));
                SemaphoreStep.success("wait/1", null);
                story.j.assertBuildStatusSuccess(story.j.waitForCompletion(b));
            }
        });
    }
    // TODO copied from BindingStepTest, should be made into a utility in Jenkins test harness perhaps (or JenkinsRuleExt as a first step)
    private static Set<String> grep(File dir, String text) throws IOException {
        Set<String> matches = new TreeSet<String>();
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


    @Test public void inside() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "def r = docker.image('httpd:2.4.62').inside {\n" +
                    "  semaphore 'wait'\n" +
                    "  sh 'cat /usr/local/apache2/conf/extra/httpd-userdir.conf'\n" +
                    "  42\n" +
                    "}; echo \"the answer is ${r}\"", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
            }
        });
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                SemaphoreStep.success("wait/1", null);
                WorkflowJob p = story.j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
                story.j.assertLogContains("Require method GET POST OPTIONS", story.j.assertBuildStatusSuccess(story.j.waitForCompletion(b)));
                story.j.assertLogContains("the answer is 42", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/488")
    @Test public void insideIgnoresVolumeWithImageName() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  sh 'docker rmi bash || true; docker volume rm bash || true; docker volume create bash'\n" +
                        "  try {\n" +
                        "    docker.image('bash').inside {\n" +
                        "      sh 'echo inside the container'\n" +
                        "    }\n" +
                        "  } finally {\n" +
                        "    sh 'docker volume rm bash; docker rmi bash || true'\n" +
                        "  }\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("docker pull bash", b);
            }
        });
    }

    @Issue("JENKINS-37987")
    @Test public void entrypoint() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "p");
                p.setDefinition(new CpsFlowDefinition(
                        "docker.image('maven:3.9.9-eclipse-temurin-17').inside {\n" +
                        "  sh 'mvn -version'\n" +
                        "}", true));

                story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            }
        });
    }

    @Test public void endpoints() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeNotWindows();

                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "docker.withServer('tcp://host:1234') {\n" +
                    "  docker.withRegistry('https://docker.my.com/') {\n" +
                    "    semaphore 'wait'\n" +
                    "    sh 'echo would be connecting to $DOCKER_HOST'\n" +
                    "    echo \"image name is ${docker.image('whatever').imageName()}\"\n" +
                    "  }\n" +
                    "}", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
            }
        });
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                SemaphoreStep.success("wait/1", null);
                WorkflowJob p = story.j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = story.j.assertBuildStatusSuccess(story.j.waitForCompletion(p.getLastBuild()));
                story.j.assertLogContains("would be connecting to tcp://host:1234", b);
                story.j.assertLogContains("image name is docker.my.com/whatever", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/390")
    @Test public void nullRegistryUrl() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeNotWindows();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "docker.withRegistry(null) {\n" +
                    "  echo \"image name is ${docker.image('whatever').imageName()}\"\n" +
                    "}\n" +
                    "docker.withRegistry('https://docker.my.com/') {\n" +
                    "  docker.withRegistry('') {\n" +
                    "    echo \"nested image name is ${docker.image('whatever').imageName()}\"\n" +
                    "  }\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("image name is whatever", b);
                story.j.assertLogContains("nested image name is whatever", b);
                story.j.assertLogNotContains("null/whatever", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/729")
    @Test public void dockerHubDoesNotPrefixOtherRegistries() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeNotWindows();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "docker.withRegistry('https://index.docker.io/v1/') {\n" +
                    "  echo \"ecr is ${docker.image('public.ecr.aws/docker/library/ruby:3').imageName()}\"\n" +
                    "  echo \"local is ${docker.image('localhost:5000/foo').imageName()}\"\n" +
                    "  echo \"hub is ${docker.image('library/ruby:3').imageName()}\"\n" +
                    "}\n" +
                    "docker.withRegistry('https://mirror.my.com/') {\n" +
                    "  echo \"mirrored is ${docker.image('quay.io/foo/bar').imageName()}\"\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("ecr is public.ecr.aws/docker/library/ruby:3", b);
                story.j.assertLogContains("local is localhost:5000/foo", b);
                story.j.assertLogContains("hub is index.docker.io/library/ruby:3", b);
                story.j.assertLogContains("mirrored is mirror.my.com/quay.io/foo/bar", b);
            }
        });
    }

    @Test public void runArgs() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                    "  def img = docker.image('httpd:2.4.62')\n" +
                    "  img.run().stop()\n" +
                    "  img.run('--memory-swap=-1').stop()\n" +
                    "  img.withRun {}\n" +
                    "  img.withRun('--memory-swap=-1') {}\n" +
                    "  img.inside {}\n" +
                    "  img.inside('--memory-swap=-1') {}\n" +
                "}", true));
                story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            }
        });
    }

    @Test public void withRun() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "def r = docker.image('httpd:2.4.62').withRun {c ->\n" +
                    "  semaphore 'wait'\n" +
                    "  sh \"docker exec ${c.id} cat /usr/local/apache2/conf/extra/httpd-userdir.conf\"\n" +
                    "  42\n" +
                    "}; echo \"the answer is ${r}\"", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
            }
        });
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                SemaphoreStep.success("wait/1", null);
                WorkflowJob p = story.j.jenkins.getItemByFullName("prj", WorkflowJob.class);
                WorkflowRun b = p.getLastBuild();
                story.j.assertLogContains("Require method GET POST OPTIONS", story.j.assertBuildStatusSuccess(story.j.waitForCompletion(b)));
                story.j.assertLogContains("the answer is 42", b);
            }
        });
    }

    @Test public void withRunCommand() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                        " docker.image('maven:3.9.9-eclipse-temurin-17').withRun(\"--entrypoint mvn\", \"-version\") {c ->\n" +
                                "  sh \"docker logs ${c.id}\"" +
                                "}", true));
                story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            }
        });
    }

    @Test public void build() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                    "  writeFile file: 'stuff1', text: 'hello'\n" +
                    "  writeFile file: 'stuff2', text: 'world'\n" +
                    "  writeFile file: 'stuff3', text: env.BUILD_NUMBER\n" +
                    "  writeFile file: 'Dockerfile', text: '# This is a test.\\n\\nFROM hello-world\\nCOPY stuff1 /\\nCOPY stuff2 /\\nCOPY stuff3 /\\n'\n" +
                    "  def built = docker.build 'hello-world-stuff'\n" +
                    "  echo \"built ${built.id}\"\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);

                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff", ".Id");
                story.j.assertLogContains("built hello-world-stuff", b);
                story.j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12), b);

                b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                String descendantImageId2 = client.inspect(new EnvVars(), "hello-world-stuff", ".Id");
                story.j.assertLogContains("built hello-world-stuff", b);
                story.j.assertLogContains(descendantImageId2.replaceFirst("^sha256:", "").substring(0, 12), b);
            }
        });
    }

    @Test public void buildWithMultiStage() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker(DockerTestUtil.DockerOsMode.LINUX, new VersionNumber("17.05"));
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                        "node {\n" +
                                "  sh 'mkdir -p child'\n" +
                                "  writeFile file: 'child/stuff1', text: 'hello'\n" +
                                "  writeFile file: 'child/stuff2', text: 'world'\n" +
                                "  writeFile file: 'child/stuff3', text: env.BUILD_NUMBER\n" +
                                "  writeFile file: 'child/Dockerfile.other', " +
                                     "text: '# This is a test.\\n" +
                                            "\\n" +
                                            "FROM hello-world AS one\\n" +
                                            "ARG stuff4=4\\n" +
                                            "ARG stuff5=5\\n" +
                                            "COPY stuff1 /\\n" +
                                            "FROM scratch\\n" +
                                            "COPY --from=one /stuff1 /\\n" +
                                            "COPY stuff2 /\\nCOPY stuff3 /\\n'\n" +
                                "  def built = docker.build 'hello-world-stuff-arguments', '-f child/Dockerfile.other --build-arg stuff4=build4 --build-arg stuff5=build5 child'\n" +
                                "  echo \"built ${built.id}\"\n" +
                                "}", true));

// Note the absence '--pull' in the above docker build ags as compared to other tests.
// This is due to a Docker bug: https://github.com/docker/for-mac/issues/1751
// It can be re-added when that is fixed

                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);
                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff-arguments", ".Id");
                story.j.assertLogContains("built hello-world-stuff-arguments", b);
                story.j.assertLogNotContains(" --no-cache ", b);
                story.j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12), b);
                story.j.assertLogContains(" --build-arg stuff4=build4 ", b);
                story.j.assertLogContains(" --build-arg stuff5=build5 ", b);
            }
        });
    }

    @Test public void buildArguments() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                        "node {\n" +
                        "  sh 'mkdir -p child'\n" +
                        "  writeFile file: 'child/stuff1', text: 'hello'\n" +
                        "  writeFile file: 'child/stuff2', text: 'world'\n" +
                        "  writeFile file: 'child/stuff3', text: env.BUILD_NUMBER\n" +
                        "  writeFile file: 'child/Dockerfile.other', text: '# This is a test.\\n\\nFROM hello-world\\nARG stuff4=4\\nARG stuff5=5\\nCOPY stuff1 /\\nCOPY stuff2 /\\nCOPY stuff3 /\\n'\n" +
                        "  def built = docker.build 'hello-world-stuff-arguments', '-f child/Dockerfile.other --pull --build-arg stuff4=build4 --build-arg stuff5=build5 child'\n" +
                        "  echo \"built ${built.id}\"\n" +
                        "}", true));

                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                DockerClient client = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.NULL), null, null);
                String descendantImageId1 = client.inspect(new EnvVars(), "hello-world-stuff-arguments", ".Id");
                story.j.assertLogContains("built hello-world-stuff-arguments", b);
                story.j.assertLogContains(" --pull ", b);
                story.j.assertLogNotContains(" --no-cache ", b);
                story.j.assertLogContains(descendantImageId1.replaceFirst("^sha256:", "").substring(0, 12), b);
                story.j.assertLogContains(" --build-arg stuff4=build4 ", b);
                story.j.assertLogContains(" --build-arg stuff5=build5 ", b);
            }
        });
    }

    @Test public void withTool() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                assumeTrue(new File("/usr/bin/docker").canExecute()); // TODO generalize to find docker in $PATH
                story.j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(new DockerTool("default", "/usr", Collections.<ToolProperty<?>>emptyList()));
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                "docker.withTool('default') {\n" +
                "  docker.image('httpd:2.4.62').withRun {}\n" +
                "  sh 'echo PATH=$PATH'\n" +
                "}", true));
                story.j.assertLogContains("PATH=/usr/bin:", story.j.assertBuildStatusSuccess(p.scheduleBuild2(0)));
            }
        });
    }

    @Issue("JENKINS-65728")
    @Test public void withToolAddsHomeToPath() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeNotWindows();
                story.j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class).setInstallations(new DockerTool("static", "/opt/docker-static", Collections.<ToolProperty<?>>emptyList()));
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                "docker.withTool('static') {\n" +
                "  sh 'echo PATH=$PATH'\n" +
                "}", true));
                story.j.assertLogContains("PATH=/opt/docker-static/bin:/opt/docker-static:", story.j.assertBuildStatusSuccess(p.scheduleBuild2(0)));
            }
        });
    }

    @Test public void tag() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                    "     try { sh 'docker rmi busybox:test' } catch (Exception e) {}\n" +
                    "     def busybox = docker.image('busybox');\n" +
                    "     busybox.pull();\n" +
                    "     // tag it\n" +
                    "     busybox.tag('test', /* ignored but to test that the argument is accepted */false);\n" +
                    "     // retag it\n" +
                    "     busybox.tag('test');\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            }
        });
    }

    @Test @Issue("SECURITY-1878") public void tagInjection() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "     try { sh 'docker rmi busybox:test' } catch (Exception e) {}\n" +
                        "     def busybox = docker.image('busybox');\n" +
                        "     busybox.pull();\n" +
                        "     // tag it\n" +
                        "     busybox.tag(\"test\\necho haxored\", false);\n" +
                        "}", true));
                WorkflowRun b = story.j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
                final String log = JenkinsRule.getLog(b);
                assertThat(log, not(matchesRegex("^haxored")));
                assertThat(log, containsString("ERROR: Tag must follow the pattern"));
            }
        });
    }

    @Test @Issue("JENKINS-57366") public void imageInjectionOr() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "     try { sh 'docker rmi busybox:test' } catch (Exception e) {}\n" +
                        "     def busybox = docker.image('busybox|echo haxored');\n" +
                        "     busybox.pull();\n" +
                        "}", true));
                WorkflowRun b = story.j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
                final String log = JenkinsRule.getLog(b);
                assertThat(log, not(matchesRegex("^haxored")));
                assertThat(log, containsString("ERROR: Name must follow the pattern"));
            }
        });
    }

    @Test public void run() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                        "node {\n" +
                                "     def busybox = docker.image('busybox');\n" +
                                "     busybox.run('--tty', 'echo \"Hello\"').stop();\n" +
                                "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("Hello", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/650")
    @Test public void runOnWindows() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                DockerTestUtil.assumeWindows();
                DockerTestUtil.assumeDocker(DockerTestUtil.DockerOsMode.WINDOWS);
                String releaseTag = DockerTestUtil.getWindowsImageTag();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  def c = docker.image('mcr.microsoft.com/windows/nanoserver:" + releaseTag + "').run('', 'ping -t 127.0.0.1')\n" +
                        "  echo \"container id is [${c.id}]\"\n" +
                        "  c.stop()\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                assertThat(JenkinsRule.getLog(b), matchesRegex("(?s).*container id is \\[[0-9a-f]{64}\\].*"));
            }
        });
    }

    @Test public void port(){
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  def img = docker.image('httpd:2.4.62')\n" +
                        "  def port = img.withRun('-p 12345:80') { c -> c.port(80) }\n" +
                        "  echo \"container running on ${port}\"" +
                    "}", true));
                WorkflowRun r = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("container running on 0.0.0.0:12345", r);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/494")
    @Test public void runWithRegistry() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  sh 'docker pull busybox && docker tag busybox docker.example.com/jenkins-494 && (docker rmi jenkins-494 || true)'\n" +
                        "  try {\n" +
                        "    docker.withRegistry('https://docker.example.com/') {\n" +
                        "      docker.image('jenkins-494').withRun('', 'echo hello') {}\n" +
                        "    }\n" +
                        "  } finally {\n" +
                        "    sh 'docker rmi docker.example.com/jenkins-494'\n" +
                        "  }\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("docker run -d docker.example.com/jenkins-494 echo hello", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/551")
    @Test public void logs() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  docker.image('busybox').withRun('', 'printf %s%s logs- 551') { c ->\n" +
                        "    sh \"docker wait ${c.id}\"\n" +
                        "    c.logs()\n" +
                        "    c.logs('--tail 1')\n" +
                        "  }\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("logs-551", b);
                story.j.assertLogContains("docker logs --tail 1", b);
            }
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/506")
    @Test public void exists() {
        story.addStep(new Statement() {
            @Override public void evaluate() throws Throwable {
                assumeDocker();
                WorkflowJob p = story.j.jenkins.createProject(WorkflowJob.class, "prj");
                p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                        "  docker.image('busybox').pull()\n" +
                        "  echo \"busybox exists: ${docker.image('busybox').exists()}\"\n" +
                        "  echo \"missing image exists: ${docker.image('jenkins-506-missing').exists()}\"\n" +
                    "}", true));
                WorkflowRun b = story.j.assertBuildStatusSuccess(p.scheduleBuild2(0));
                story.j.assertLogContains("busybox exists: true", b);
                story.j.assertLogContains("missing image exists: false", b);
            }
        });
    }
}
